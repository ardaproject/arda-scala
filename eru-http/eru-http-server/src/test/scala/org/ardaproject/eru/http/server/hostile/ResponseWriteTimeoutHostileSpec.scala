package org.ardaproject.eru.http.server.hostile

import java.io.{ByteArrayOutputStream, EOFException}
import java.net.{InetSocketAddress, Socket, SocketTimeoutException}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.H2ErrorCode
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.eru.http.server.*
import org.ardaproject.eru.http.server.H2StreamingTestSupport.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** Hostile coverage for the server response-write deadline (`responseWriteTimeout`).
  *
  * Repeated slow consumers on HTTP/1.1 and HTTP/2 zero-window streams must be cut by the short
  * configured timeout, release their handler pulls and connection resources, leave the server able
  * to serve a fresh request, and keep heap, thread, and FD deltas bounded.
  */
class ResponseWriteTimeoutHostileSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private def endlessChunks(pulls: AtomicInteger, chunk: Chunk): ChunkStream = {
    def loop(): ChunkStream =
      ChunkStream.eval(
        Eru.effect { pulls.incrementAndGet(): Unit }.attempt.map(_ => ChunkStream.single(chunk) ++ loop())
      )
    loop()
  }

  private def readAllUntilEof(socket: Socket): Array[Byte] = {
    val collected = new ByteArrayOutputStream()
    val buffer = new Array[Byte](8192)
    var done = false
    while !done do {
      val n =
        try socket.getInputStream.read(buffer)
        catch {
          case e: SocketTimeoutException => throw e
          case _: java.io.IOException => -1
        }
      if n < 0 then done = true
      else collected.write(buffer, 0, n)
    }
    collected.toByteArray
  }

  private def assertBoundedDelta(
    label: String,
    delta: ResourceSnapshot,
    baseline: ResourceSnapshot,
    after: ResourceSnapshot
  ): Unit = {
    println(s"ResponseWriteTimeoutHostileSpec $label delta=$delta baseline=$baseline after=$after")
    assert(
      delta.heapUsedBytes < 24L * 1024 * 1024,
      s"$label heap delta ${delta.heapUsedBytes / 1024 / 1024}MB; baseline=$baseline after=$after"
    )
    assert(
      delta.threadCount < 40,
      s"$label thread delta ${delta.threadCount}; baseline=$baseline after=$after"
    )
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors < 12L,
        s"$label FD delta ${delta.openFileDescriptors}; baseline=$baseline after=$after"
      )
    }
  }

  test("repeated HTTP/1.1 stalled slow consumers close, stop pulls, free resources, and server survives") {
    requireHostileMode()

    val pulls = new AtomicInteger(0)
    val chunk = Chunk.fromString("h" * (32 * 1024))
    val handler: RequestHandler = req =>
      if req.uri.path == "/ok" then Eru.succeed(Response.ok(Body.text("ok")))
      else Eru.succeed(Response.ok(Body.Stream(Eru.succeed(endlessChunks(pulls, chunk)), None)))
    val cfg = HttpServerConfig.localhost
      .withPort(0)
      .withResponseWriteTimeout(200.millis)
      .copy(acceptorThreads = 1, maxConnections = 16)

    val server = HttpServer.create(cfg, handler).assertSuccess
    val address = server.start.assertSuccess
    try {
      // Warm up one slow consumer before the baseline snapshot.
      val warm = new Socket()
      warm.setReceiveBufferSize(4096)
      warm.connect(new InetSocketAddress(address.host, address.port))
      warm.setSoTimeout(3000)
      try {
        warm.getOutputStream.write("GET /warm HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"))
        warm.getOutputStream.flush()
        Thread.sleep(600)
        readAllUntilEof(warm)
      } finally Try(warm.close()): Unit

      Thread.sleep(300)
      val baseline = ResourceSnapshot.capture()

      (1 to 5).foreach { i =>
        val socket = new Socket()
        socket.setReceiveBufferSize(4096)
        socket.connect(new InetSocketAddress(address.host, address.port))
        socket.setSoTimeout(3000)
        try {
          socket.getOutputStream.write(
            "GET /slow HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("US-ASCII")
          )
          socket.getOutputStream.flush()
          Thread.sleep(600)
          val started = System.nanoTime()
          val bytes = readAllUntilEof(socket)
          val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
          val text = new String(bytes, "ISO-8859-1")
          assert(text.startsWith("HTTP/1.1 200"), s"iteration $i missing headers: ${text.take(80)}")
          assert(!text.endsWith("0\r\n\r\n"), s"iteration $i delivered a terminal chunk")
          assert(elapsedMillis < 2500L, s"iteration $i close took ${elapsedMillis}ms")
        } finally Try(socket.close()): Unit
      }

      val pullsAfter = pulls.get()
      Thread.sleep(300)
      assertEquals(pulls.get(), pullsAfter, "no pulls may continue after all slow consumers closed")

      val fresh = SimpleHttpClient.get(s"http://${address.host}:${address.port}/ok")
      assertEquals(fresh.status, 200)
      assertEquals(fresh.body, "ok")

      Thread.sleep(400)
      val after = ResourceSnapshot.capture()
      assertBoundedDelta("HTTP/1.1 slow consumers", after.minus(baseline), baseline, after)
    } finally {
      Try(server.shutdown.assertSuccess): Unit
    }
  }

  test("repeated HTTP/2 zero-window consumers time out with GOAWAY, stop pulls, free resources, and server survives") {
    requireHostileMode()

    val pulls = new AtomicInteger(0)
    val chunk = Chunk.fromString("2" * 1024)
    val handler: RequestHandler = req =>
      if req.uri.path == "/ok" then Eru.succeed(Response.ok(Body.text("ok")))
      else Eru.succeed(Response.ok(Body.Stream(Eru.succeed(endlessChunks(pulls, chunk)), None)))

    val handle =
      startTlsH2Server(handler, _.withResponseWriteTimeout(200.millis).withGracefulShutdownTimeout(2.seconds))
    try {
      // Warm up one timed-out connection before the baseline snapshot.
      withRawH2(handle.address, clientSettings = List((4, 0))) { (_, out, in) =>
        sendRequest(out, 1, handle.address, path = "/warm")
        out.flush()
        readFramesUntil(in, maxFrames = 32)(_.frameType == FrameGoAway)
      }
      Thread.sleep(300)
      val baseline = ResourceSnapshot.capture()

      (1 to 5).foreach { i =>
        val (tls, out, in) = openRawH2(handle.address, clientSettings = List((4, 0)))
        try {
          sendRequest(out, 1, handle.address, path = "/slow")
          out.flush()
          val frames = readFramesUntil(in, maxFrames = 32)(_.frameType == FrameGoAway)
          val goaway = frames.find(_.frameType == FrameGoAway)
          assert(goaway.isDefined, s"iteration $i missing GOAWAY; frames: ${describe(frames)}")
          assertEquals(goaway.flatMap(_.goAwayErrorCode), Some(H2ErrorCode.NoError.value), s"iteration $i GOAWAY code")
          assert(
            !frames.exists(f => f.streamId == 1 && f.frameType == FrameData && f.isEndStream),
            s"iteration $i delivered successful END_STREAM"
          )
          val eof =
            try {
              readFrame(in)
              false
            } catch {
              case _: EOFException | _: java.io.IOException => true
            }
          assert(eof, s"iteration $i connection did not close after timeout GOAWAY")
        } finally Try(tls.close()): Unit
      }

      val pullsAfter = pulls.get()
      Thread.sleep(300)
      assertEquals(pulls.get(), pullsAfter, "no pulls may continue after all H2 timeouts")

      val freshOk = withRawH2(handle.address) { (_, out, in) =>
        sendRequest(out, 1, handle.address, path = "/ok")
        out.flush()
        val frames = readFramesForStreams(in, out, Set(1), maxFrames = 64)
        val status = frames
          .find(f => f.streamId == 1 && f.frameType == FrameHeaders)
          .flatMap(f => decodeHeaders(f).collectFirst { case (":status", v) => v })
        val body = dataText(frames, 1)
        (status, body)
      }
      assertEquals(freshOk._1, Some("200"), "fresh HTTP/2 request must succeed after timeout storm")
      assertEquals(freshOk._2, "ok")

      Thread.sleep(400)
      val after = ResourceSnapshot.capture()
      assertBoundedDelta("HTTP/2 zero-window consumers", after.minus(baseline), baseline, after)
    } finally {
      handle.shutdown()
    }
  }
}
