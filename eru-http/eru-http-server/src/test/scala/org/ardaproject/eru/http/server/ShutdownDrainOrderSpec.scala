package org.ardaproject.eru.http.server

import munit.FunSuite

import java.time.Duration
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong}
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.server.H2StreamingTestSupport.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** Shutdown drain ordering and late-handler bounds.
  *
  * Covers that `NativeHttpServer.shutdown` interrupts every handler fiber in a tracker snapshot
  * before awaiting any of them, and that handlers forked during the drain are interrupted and
  * awaited within `gracefulShutdownTimeout`.
  */
class ShutdownDrainOrderSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private def signal(promise: Promise[Nothing, Unit]): Eru[Nothing, Unit] =
    promise.succeed(()).eru.map(_ => ())

  private def await(eru: Eru[Nothing, Unit], timeout: Duration = Duration.ofSeconds(5)): Unit =
    eru.timeout(timeout).assertSuccess

  private def sleepMillis(millis: Long): Unit = {
    val _ = Eru.effect { Thread.sleep(millis); () }.attempt.unsafeRunSync()
  }

  private def waitUntil(timeoutMillis: Long, condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
    while !condition && System.nanoTime() < deadline do Thread.sleep(2L)
    assert(condition, s"condition not reached within ${timeoutMillis}ms")
  }

  private def awaitServerSettingsAck(in: java.io.DataInputStream): Unit = {
    var acked = false
    var frames = 0
    while !acked && frames < 16 do {
      val frame = readFrame(in)
      frames += 1
      if frame.frameType == FrameSettings && (frame.flags & FlagAck) != 0 then acked = true
    }
    assert(acked, "server SETTINGS ACK expected")
  }

  test("shutdown interrupts every snapshot handler fiber before awaiting the first one") {
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val aStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val bStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val bFinalized = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val aObservedB = new AtomicBoolean(false)
    val aFinalized = new AtomicBoolean(false)
    val bFinalizedFlag = new AtomicBoolean(false)

    val handler: RequestHandler = req =>
      (if req.uri.path == "/a" then signal(aStarted) else signal(bStarted))
        .flatMap(_ => gate.await.eru)
        .map(_ => Response.ok(Body.Empty))
        .ensure {
          if req.uri.path == "/a" then {
            bFinalized.await.eru
              .timeout(Duration.ofMillis(900))
              .attempt
              .map { result =>
                result match {
                  case Result.Success(_) => aObservedB.set(true): Unit
                  case Result.Failure(_) => ()
                }
                aFinalized.set(true): Unit
              }
          } else {
            Eru.effect { bFinalizedFlag.set(true); () }
              .flatMap(_ => bFinalized.succeed(()).eru.map(_ => ()))
              .attempt
              .map(_ => ())
          }
        }

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(1.second))
    val clients = scala.collection.mutable.ListBuffer
      .empty[(javax.net.ssl.SSLSocket, java.io.OutputStream, java.io.DataInputStream)]
    try {
      val client = openRawH2(handle.address)
      clients += client
      assertEquals(readFrame(client._3).frameType, FrameSettings, "server preface SETTINGS expected")
      sendRequest(client._2, 1, handle.address, path = "/a")
      client._2.flush()
      await(aStarted.await.eru)
      sendRequest(client._2, 3, handle.address, path = "/b")
      client._2.flush()
      await(bStarted.await.eru)

      val started = System.nanoTime()
      handle.server.shutdown.assertSuccess
      val elapsedMillis = (System.nanoTime() - started) / 1_000_000L

      assert(
        aObservedB.get(),
        s"first handler finalizer must observe second handler interruption before timeout (aFinalized=${aFinalized.get()}, bFinalizedFlag=${bFinalizedFlag.get()}, elapsed=${elapsedMillis}ms)"
      )
      assert(bFinalizedFlag.get(), "second handler finalizer must have run when shutdown returns")
      assert(aFinalized.get(), "first handler finalizer must have run when shutdown returns")
      assert(elapsedMillis < 2000L, s"shutdown took ${elapsedMillis}ms, expected within 1s timeout plus slack")
    } finally {
      clients.foreach(c => Try(c._1.close()): Unit)
      handle.shutdown()
    }
  }

  test("shutdown interrupts and awaits a handler forked during the drain within the timeout") {
    val started = new AtomicInteger(0)
    val finished = new AtomicInteger(0)
    val streamStarted = new AtomicInteger(0)
    val gateDeadline = new AtomicLong(0L)

    def delayedFinalizer(delayNanos: Long): Eru[Nothing, Unit] =
      Eru.effect {
        val deadline = System.nanoTime() + delayNanos
        while System.nanoTime() < deadline do
          try Thread.sleep(1L)
          catch { case _: InterruptedException => () }
        finished.incrementAndGet(): Unit
      }.attempt.map(_ => ())

    val slowFinalizer: Eru[Nothing, Unit] = delayedFinalizer(200_000_000L)
    val fastFinalizer: Eru[Nothing, Unit] = delayedFinalizer(0L)
    val lateFinalizer: Eru[Nothing, Unit] =
      Eru.effect {
        val deadline = gateDeadline.get()
        while System.nanoTime() < deadline do
          try Thread.sleep(1L)
          catch { case _: InterruptedException => () }
        finished.incrementAndGet(): Unit
      }.attempt.map(_ => ())

    def blockedStreaming(finalizer: Eru[Nothing, Unit]): Eru[HttpError, Response[Body]] = {
      val response = Eru.succeed(Response.ok(Body.Stream(Eru.succeed(ChunkStream.empty), None)))
      runtime
        .sleep(Duration.ofSeconds(60))
        .flatMap(_ => response)
        .ensure(finalizer)
    }

    val handler: RequestHandler = req =>
      Eru.effect {
        started.incrementAndGet(): Unit
        if req.uri.path == "/stream" then streamStarted.incrementAndGet(): Unit
      }
        .mapError(e => HttpError.NetworkError(s"handler start failed: ${e.getMessage}", Some(e)))
        .flatMap { _ =>
          req.uri.path match {
            case "/slow" => blockedStreaming(slowFinalizer)
            case "/late" => blockedStreaming(lateFinalizer)
            case _ => blockedStreaming(fastFinalizer)
          }
        }

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(3.seconds))
    val clients = scala.collection.mutable.ListBuffer
      .empty[(javax.net.ssl.SSLSocket, java.io.OutputStream, java.io.DataInputStream)]
    try {
      val slow = openRawH2(handle.address)
      clients += slow
      assertEquals(readFrame(slow._3).frameType, FrameSettings, "server preface SETTINGS expected")
      sendRequest(slow._2, 1, handle.address, path = "/slow")
      slow._2.flush()
      waitUntil(3000, started.get() >= 1)

      val late = openRawH2(handle.address)
      clients += late
      assertEquals(readFrame(late._3).frameType, FrameSettings, "server preface SETTINGS expected")
      awaitServerSettingsAck(late._3)
      val lateHeaders = (0 until 1300).map(i => s"x-l-$i" -> "v").toList
      sendRequest(late._2, 1, handle.address, path = "/stream")
      sendRequest(late._2, 3, handle.address, path = "/late", extra = lateHeaders)
      late._2.flush()
      val spinDeadline = System.nanoTime() + 3_000_000_000L
      while streamStarted.get() < 1 && System.nanoTime() < spinDeadline do Thread.onSpinWait()
      assertEquals(streamStarted.get(), 1, "the /stream handler must start before shutdown")

      gateDeadline.set(System.nanoTime() + 400_000_000L)
      val t0 = System.nanoTime()
      handle.server.shutdown.assertSuccess
      val elapsedMillis = (System.nanoTime() - t0) / 1_000_000L
      val startedAtReturn = started.get()
      val finishedAtReturn = finished.get()
      sleepMillis(200)
      val startedAfter = started.get()
      val finishedAfter = finished.get()

      assert(
        elapsedMillis < 4000L,
        s"shutdown with active streaming handlers took ${elapsedMillis}ms; configured timeout 3000ms"
      )
      assertEquals(startedAtReturn, 3, "the late streaming handler must have started before shutdown returned")
      assertEquals(
        finishedAtReturn,
        startedAtReturn,
        s"${startedAtReturn - finishedAtReturn} started handler finalizers had not run when shutdown returned"
      )
      assertEquals(startedAfter, startedAtReturn, "no handler may start after shutdown returns")
      assertEquals(finishedAfter, finishedAtReturn, "no finalizer may run after shutdown returns")
    } finally {
      clients.foreach(c => Try(c._1.close()): Unit)
      handle.shutdown()
    }
  }
}
