package org.ardaproject.eru.http.h2

import munit.FunSuite

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}
import java.time.Duration
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}

import org.ardaproject.eru.*
import org.ardaproject.eru.http.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** Probes and regression tests for the HTTP/2 connection writer path.
  *
  * Covers frame-write serialization, connection and stream window wakeups when the window is
  * already positive or has multiple waiters, and removal of completed streams from connection
  * state.
  */
class H2ServerConnectionWriterSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  private final class RecorderChannel extends WritableByteChannel with ReadableByteChannel {
    private val written = scala.collection.mutable.ArrayBuffer.empty[Byte]
    private var readData = Array.emptyByteArray
    private var readOffset = 0
    @volatile private var open = true

    def writtenBytes: Array[Byte] = written.synchronized(written.toArray)
    def setReadData(data: Array[Byte]): Unit = {
      readData = data
      readOffset = 0
    }

    override def read(dst: ByteBuffer): Int =
      if readOffset >= readData.length then -1
      else {
        val count = math.min(dst.remaining, readData.length - readOffset)
        dst.put(readData, readOffset, count)
        readOffset += count
        count
      }

    override def write(src: ByteBuffer): Int = written.synchronized {
      val bytes = new Array[Byte](src.remaining)
      src.get(bytes)
      written ++= bytes
      bytes.length
    }

    override def isOpen: Boolean = open

    override def close(): Unit = { open = false }
  }

  private def encodeFrames(frames: List[H2ParsedFrame]): Array[Byte] = {
    val encoded = frames.map(H2FrameCodec.encode)
    val buffer = ByteBuffer.allocate(encoded.map(_.remaining).sum)
    encoded.foreach(buffer.put)
    buffer.flip()
    val bytes = new Array[Byte](buffer.remaining)
    buffer.get(bytes)
    bytes
  }

  private def requestHeaderBlock(): Array[Byte] = {
    val buffer = ByteBuffer.allocate(1024)
    val _ = new HpackEncoder()
      .encode(
        List(
          (":method", "GET"),
          (":scheme", "https"),
          (":path", "/"),
          (":authority", "localhost")
        ),
        buffer
      )
      .assertSuccess
    buffer.flip()
    val block = new Array[Byte](buffer.remaining)
    buffer.get(block)
    block
  }

  /** A channel that accepts at most `maxPerWrite` bytes per write call and yields after each call;
    * without serialization two fibers' frames interleave at write-call boundaries.
    */
  private final class InterleavingChannel(maxPerWrite: Int, delayMillis: Long)
      extends WritableByteChannel
      with ReadableByteChannel {
    private val written = scala.collection.mutable.ArrayBuffer.empty[Byte]
    @volatile private var open = true

    def writtenBytes: Array[Byte] = written.synchronized(written.toArray)

    override def read(dst: ByteBuffer): Int = -1

    override def write(src: ByteBuffer): Int = {
      val count = math.min(maxPerWrite, src.remaining)
      val bytes = new Array[Byte](count)
      src.get(bytes)
      written.synchronized { written ++= bytes }
      Thread.sleep(delayMillis)
      count
    }

    override def isOpen: Boolean = open

    override def close(): Unit = { open = false }
  }

  private def waitUntil(timeoutMillis: Long, condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
    while !condition && System.nanoTime() < deadline do Thread.sleep(2L)
    assert(condition, s"condition not reached within ${timeoutMillis}ms")
  }

  private def parseStrict(bytes: Array[Byte]): List[H2ParsedFrame] = {
    val buffer = ByteBuffer.wrap(bytes)
    val frames = List.newBuilder[H2ParsedFrame]
    while buffer.hasRemaining do {
      if buffer.remaining < H2Frame.HeaderSize then {
        fail(s"trailing ${buffer.remaining} bytes are shorter than a frame header")
      }
      H2FrameCodec.parseFrame(buffer).attempt.unsafeRunSync() match {
        case Result.Success(frame) => frames += frame
        case Result.Failure(error) => fail(s"corrupt frame stream: $error")
      }
    }
    frames.result()
  }

  private def startWaiter(conn: H2Connection, started: CountDownLatch): Fiber[Nothing, Unit] =
    runtime
      .fork(
        Eru.effect { started.countDown(); () }.attempt
          .map(_ => ())
          .flatMap(_ => conn.waitForConnectionWindowAvailable.eru)
      )
      .unsafeRunSync()

  private def startWaiter(stream: H2Stream, started: CountDownLatch): Fiber[Nothing, Unit] =
    runtime
      .fork(
        Eru.effect { started.countDown(); () }.attempt.map(_ => ()).flatMap(_ => stream.waitForWindowAvailable.eru)
      )
      .unsafeRunSync()

  private def awaitWoken(fibers: List[Fiber[Nothing, Unit]]): Int = {
    val exits = fibers.map { fiber =>
      fiber.await.timeout(Duration.ofMillis(500)).attempt.unsafeRunSync().isSuccess
    }
    fibers.foreach(fiber =>
      fiber.interrupt(InterruptCause.Cancelled(Some("test cleanup"))).attempt.unsafeRunSync(): Unit
    )
    exits.count(identity)
  }

  test("concurrent writeFrame calls keep frames intact on a short-write channel") {
    val channel = new InterleavingChannel(maxPerWrite = 4, delayMillis = 1)
    val conn = H2ServerConnection(channel).assertSuccess
    val payloadA = Array.fill[Byte](256)('A'.toByte)
    val payloadB = Array.fill[Byte](256)('B'.toByte)
    val framesA = (0 until 6).map(i => H2FrameCodec.dataFrame(1, payloadA, endStream = i == 5)).toList
    val framesB = (0 until 6).map(i => H2FrameCodec.dataFrame(3, payloadB, endStream = i == 5)).toList

    val program = for {
      fiberA <- runtime.fork(Eru.foreach(framesA)(conn.writeFrame).map(_ => ()))
      fiberB <- runtime.fork(Eru.foreach(framesB)(conn.writeFrame).map(_ => ()))
      exitA <- fiberA.await
      exitB <- fiberB.await
    } yield (exitA, exitB)

    program.timeout(Duration.ofSeconds(10)).unsafeRunSync() match {
      case (Exit.Success(()), Exit.Success(())) => ()
      case other => fail(s"concurrent writers did not complete cleanly: $other")
    }

    val parsed = parseStrict(channel.writtenBytes)
    assertEquals(parsed.length, framesA.length + framesB.length)
    val stream1 = parsed.collect { case frame: DataFrame if frame.streamId == 1 => frame }
    val stream3 = parsed.collect { case frame: DataFrame if frame.streamId == 3 => frame }
    assertEquals(stream1.length, framesA.length)
    assertEquals(stream3.length, framesB.length)
    assert(stream1.forall(_.data.forall(_ == 'A'.toByte)), "stream 1 DATA payload was corrupted")
    assert(stream3.forall(_.data.forall(_ == 'B'.toByte)), "stream 3 DATA payload was corrupted")
  }

  test("waitForConnectionWindowAvailable returns immediately when the window is positive") {
    val conn = H2Connection.server().assertSuccess
    assertEquals(conn.connectionSendWindow.assertSuccess, 65535)

    conn.waitForConnectionWindowAvailable.eru.timeout(Duration.ofMillis(500)).attempt.unsafeRunSync() match {
      case Result.Success(()) => ()
      case other => fail(s"expected immediate completion with a positive window, got $other")
    }
  }

  test("waitForWindowAvailable returns immediately when the stream window is positive") {
    val stream = H2Stream(1).assertSuccess
    assertEquals(stream.sendWindow.assertSuccess, 65535)

    stream.waitForWindowAvailable.eru.timeout(Duration.ofMillis(500)).attempt.unsafeRunSync() match {
      case Result.Success(()) => ()
      case other => fail(s"expected immediate completion with a positive window, got $other")
    }
  }

  test("replenishing the connection window wakes all parked waiters") {
    val conn = H2Connection.server().assertSuccess
    conn.consumeConnectionSendWindow(65535).assertSuccess
    assertEquals(conn.connectionSendWindow.assertSuccess, 0)

    val started = new CountDownLatch(3)
    val fibers = (1 to 3).map(_ => startWaiter(conn, started)).toList
    assert(started.await(2, TimeUnit.SECONDS), "waiters did not start")
    Eru.effect { Thread.sleep(100); () }.attempt.unsafeRunSync()

    conn.replenishConnectionSendWindow(1024).assertSuccess
    val woken = awaitWoken(fibers)
    assertEquals(woken, 3, s"expected all 3 connection-window waiters to wake, woke $woken")
  }

  test("replenishing the stream window wakes all parked waiters") {
    val stream = H2Stream(1).assertSuccess
    stream.consumeSendWindow(65535).assertSuccess
    assertEquals(stream.sendWindow.assertSuccess, 0)

    val started = new CountDownLatch(3)
    val fibers = (1 to 3).map(_ => startWaiter(stream, started)).toList
    assert(started.await(2, TimeUnit.SECONDS), "waiters did not start")
    Eru.effect { Thread.sleep(100); () }.attempt.unsafeRunSync()

    stream.replenishSendWindow(1024).assertSuccess
    val woken = awaitWoken(fibers)
    assertEquals(woken, 3, s"expected all 3 stream-window waiters to wake, woke $woken")
  }

  test("sendResponse removes the completed stream from connection state") {
    val channel = new RecorderChannel
    val conn = H2ServerConnection(channel).assertSuccess
    val stream = conn.connection.registerPeerStream(1).assertSuccess
    stream.receiveHeaders(endStream = true).assertSuccess

    conn.sendResponse(1, 200, List(("content-type", "text/plain"))).assertSuccess
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("100 sequential completed streams leave no retained stream state") {
    val channel = new RecorderChannel
    val conn = H2ServerConnection(channel).assertSuccess

    val counts = (1 to 100).map { index =>
      val streamId = 2 * index - 1
      val stream = conn.connection.registerPeerStream(streamId).assertSuccess
      stream.receiveHeaders(endStream = true).assertSuccess
      conn
        .sendResponse(streamId, 200, List(("content-type", "text/plain")), Some("ok".getBytes("UTF-8")))
        .assertSuccess
      conn.connection.streamCount.assertSuccess
    }

    assertEquals(counts.max, 0, s"retained stream state grew to ${counts.max} after completed responses")
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("late WINDOW_UPDATE and RST_STREAM for a completed stream are ignored without GOAWAY") {
    val channel = new RecorderChannel
    val conn = H2ServerConnection(channel).assertSuccess
    val stream = conn.connection.registerPeerStream(1).assertSuccess
    stream.receiveHeaders(endStream = true).assertSuccess
    conn.sendResponse(1, 200, Nil).assertSuccess
    assertEquals(conn.connection.streamCount.assertSuccess, 0)

    val frames = List(
      H2FrameCodec.windowUpdateFrame(1, 1024),
      H2FrameCodec.rstStreamFrame(1, H2ErrorCode.Cancel),
      H2FrameCodec.headersFrame(3, requestHeaderBlock(), endStream = true, endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (streamId, _, _) = conn.receiveRequest().assertSuccess
    assertEquals(streamId, 3)
    val written = parseStrict(channel.writtenBytes)
    assert(!written.exists { case _: GoAwayFrame => true; case _ => false }, s"unexpected GOAWAY: $written")
    assert(!written.exists { case _: RstStreamFrame => true; case _ => false }, s"unexpected RST_STREAM: $written")
  }

  test("sendResponse parked on a zero stream window fails with StreamError(Cancel) after reset and GOAWAY") {
    val channel = new RecorderChannel
    val conn = H2ServerConnection(channel).assertSuccess
    val stream = conn.connection.registerPeerStream(1).assertSuccess
    stream.receiveHeaders(endStream = true).assertSuccess
    stream.consumeSendWindow(65535).assertSuccess

    val fiber = runtime
      .fork(conn.sendResponse(1, 200, Nil, Some("payload".getBytes("UTF-8"))))
      .assertSuccess
    waitUntil(
      3000,
      stream.windowWaiterCount.assertSuccess == 1 &&
        conn.connection.connectionWindowWaiterCount.assertSuccess == 1
    )

    stream.reset().assertSuccess
    conn.connection.removeStream(1).assertSuccess
    conn.connection.receiveGoaway(1, H2ErrorCode.EnhanceYourCalm).assertSuccess

    fiber.await.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(Exit.Failure(H2Error.StreamError(1, H2ErrorCode.Cancel, Some("stream reset by peer")))) => ()
      case Result.Success(other) => fail(s"expected StreamError(Cancel) after peer reset, got $other")
      case Result.Failure(error) =>
        fail(s"sendResponse did not terminate within 2s after reset and GOAWAY: $error")
    }
  }

  test("sendResponse parked on a zero stream window fails with ConnectionError on GOAWAY") {
    val channel = new RecorderChannel
    val conn = H2ServerConnection(channel).assertSuccess
    val stream = conn.connection.registerPeerStream(1).assertSuccess
    stream.receiveHeaders(endStream = true).assertSuccess
    stream.consumeSendWindow(65535).assertSuccess

    val fiber = runtime
      .fork(conn.sendResponse(1, 200, Nil, Some("payload".getBytes("UTF-8"))))
      .assertSuccess
    waitUntil(
      3000,
      stream.windowWaiterCount.assertSuccess == 1 &&
        conn.connection.connectionWindowWaiterCount.assertSuccess == 1
    )

    conn.connection.receiveGoaway(1, H2ErrorCode.EnhanceYourCalm).assertSuccess

    fiber.await.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(
            Exit.Failure(
              H2Error.ConnectionError(H2ErrorCode.EnhanceYourCalm, Some("connection going away"))
            )
          ) =>
        ()
      case Result.Success(other) => fail(s"expected ConnectionError(EnhanceYourCalm) after GOAWAY, got $other")
      case Result.Failure(error) => fail(s"sendResponse did not terminate within 2s after GOAWAY: $error")
    }
  }

  test("interrupted writer releases the connection write lock for the next writer") {
    val channel = new BlockingWriteChannel
    val conn = H2ServerConnection(channel).assertSuccess

    val writer1 = runtime
      .fork(conn.writeFrame(H2FrameCodec.dataFrame(1, Array[Byte](1, 2, 3, 4))))
      .assertSuccess
    assert(channel.entered.await(2, TimeUnit.SECONDS), "first writer did not enter channel write")

    writer1.interrupt(InterruptCause.Cancelled(Some("test interrupt"))).attempt.unsafeRunSync(): Unit
    channel.release.countDown()

    val writer2 = runtime
      .fork(conn.writeFrame(H2FrameCodec.dataFrame(3, Array[Byte](5, 6, 7, 8))))
      .assertSuccess
    writer2.await.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(Exit.Success(())) => ()
      case Result.Success(other) => fail(s"second writer did not complete cleanly: $other")
      case Result.Failure(error) =>
        writer2.interrupt(InterruptCause.Cancelled(Some("test cleanup"))).attempt.unsafeRunSync(): Unit
        fail(s"second writer could not acquire write lock within 2s after interruption: $error")
    }

    writer1.await.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(Exit.Interrupt(_, _)) => ()
      case Result.Success(other) => fail(s"expected first writer to be interrupted, got $other")
      case Result.Failure(error) => fail(s"first writer did not terminate after unblocking: $error")
    }
  }

  test("interrupted direct connection-window waiters leave no stale waiter entries") {
    val conn = H2Connection.server().assertSuccess
    conn.consumeConnectionSendWindow(65535).assertSuccess
    val cycles = 100
    var i = 0
    while i < cycles do {
      val fiber = runtime.fork(conn.waitForConnectionWindowAvailable.eru).assertSuccess
      waitUntil(2000, conn.connectionWindowWaiterCount.assertSuccess == 1)
      fiber.interrupt(InterruptCause.Cancelled(Some("test interrupt"))).attempt.unsafeRunSync(): Unit
      fiber.await.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
        case Result.Success(Exit.Interrupt(_, _)) => ()
        case Result.Success(other) => fail(s"cycle $i: expected interrupted waiter, got: $other")
        case Result.Failure(error) => fail(s"cycle $i: waiter did not terminate within 2s of interruption: $error")
      }
      assertEquals(
        conn.connectionWindowWaiterCount.assertSuccess,
        0,
        s"cycle $i: interrupted connection waiter must be removed"
      )
      i += 1
    }
  }

  test("interrupted direct stream-window waiters leave no stale waiter entries") {
    val stream = H2Stream(1).assertSuccess
    stream.consumeSendWindow(65535).assertSuccess
    val cycles = 100
    var i = 0
    while i < cycles do {
      val fiber = runtime.fork(stream.waitForWindowAvailable.eru).assertSuccess
      waitUntil(2000, stream.windowWaiterCount.assertSuccess == 1)
      fiber.interrupt(InterruptCause.Cancelled(Some("test interrupt"))).attempt.unsafeRunSync(): Unit
      fiber.await.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
        case Result.Success(Exit.Interrupt(_, _)) => ()
        case Result.Success(other) => fail(s"cycle $i: expected interrupted waiter, got: $other")
        case Result.Failure(error) => fail(s"cycle $i: waiter did not terminate within 2s of interruption: $error")
      }
      assertEquals(
        stream.windowWaiterCount.assertSuccess,
        0,
        s"cycle $i: interrupted stream waiter must be removed"
      )
      i += 1
    }
  }

  test("50k parked connection-window waits retain no per-wait finalizers") {
    val cycles = 50000
    val conn = H2Connection.server().assertSuccess
    conn.consumeConnectionSendWindow(65535).assertSuccess
    val phase = new AtomicInteger(-1)
    val subjectThread = new AtomicReference[Option[Thread]](None)

    val replenisher = runtime.fork {
      def loop(i: Int): Eru[Nothing, Unit] =
        if i >= cycles then Eru.unit
        else
          Eru.effect {
            var ready = false
            while !ready do {
              val thread = subjectThread.get()
              if phase.get() >= i && thread.exists(_.getState == Thread.State.WAITING) then ready = true
              else Thread.onSpinWait()
            }
          }.attempt
            .map(_ => ())
            .flatMap(_ => conn.replenishConnectionSendWindow(1).map(_ => ()).attempt.map(_ => ()))
            .flatMap(_ => loop(i + 1))
      loop(0)
    }.assertSuccess

    val subject: Eru[Nothing, Unit] =
      Eru.effect { subjectThread.set(Some(Thread.currentThread())); () }.attempt
        .map(_ => ())
        .flatMap { _ =>
          def loop(i: Int): Eru[Nothing, Unit] =
            if i >= cycles then Eru.unit
            else
              Eru.effectTotal { phase.set(i); () }.flatMap { _ =>
                conn.waitForConnectionWindowAvailable.eru.flatMap { _ =>
                  conn.consumeConnectionSendWindow(1).map(_ => ()).attempt.map(_ => ()).flatMap(_ => loop(i + 1))
                }
              }
          loop(0)
        }

    val (exit, finalizers) = Eru.executeWithFinalizers(subject)
    replenisher.await.timeout(Duration.ofSeconds(5)).attempt.unsafeRunSync() match {
      case Result.Success(Exit.Success(())) => ()
      case other => fail(s"replenisher did not complete cleanly: $other")
    }
    assertEquals(exit, Exit.Success(()))
    assertEquals(finalizers.size, 0, s"50k parked waits retained ${finalizers.size} per-wait finalizers")
  }

  test("WINDOW_UPDATE and RST_STREAM for truly idle streams still send GOAWAY(PROTOCOL_ERROR)") {
    val windowChannel = new RecorderChannel
    val windowConn = H2ServerConnection(windowChannel).assertSuccess
    windowChannel.setReadData(encodeFrames(List(H2FrameCodec.windowUpdateFrame(3, 1024))))
    windowConn.receiveRequest().assertFailure match {
      case H2Error.ConnectionError(H2ErrorCode.ProtocolError, Some(message)) =>
        assert(message.contains("idle stream 3"), message)
      case other => fail(s"expected GOAWAY(PROTOCOL_ERROR) for idle stream WINDOW_UPDATE, got $other")
    }
    val windowWritten = parseStrict(windowChannel.writtenBytes)
    assert(
      windowWritten.exists {
        case goaway: GoAwayFrame => goaway.errorCode == H2ErrorCode.ProtocolError.value
        case _ => false
      },
      s"expected GOAWAY(PROTOCOL_ERROR), got $windowWritten"
    )

    val resetChannel = new RecorderChannel
    val resetConn = H2ServerConnection(resetChannel).assertSuccess
    resetChannel.setReadData(encodeFrames(List(H2FrameCodec.rstStreamFrame(3, H2ErrorCode.Cancel))))
    resetConn.receiveRequest().assertFailure match {
      case H2Error.ConnectionError(H2ErrorCode.ProtocolError, Some(message)) =>
        assert(message.contains("idle stream 3"), message)
      case other => fail(s"expected GOAWAY(PROTOCOL_ERROR) for idle stream RST_STREAM, got $other")
    }
    val resetWritten = parseStrict(resetChannel.writtenBytes)
    assert(
      resetWritten.exists {
        case goaway: GoAwayFrame => goaway.errorCode == H2ErrorCode.ProtocolError.value
        case _ => false
      },
      s"expected GOAWAY(PROTOCOL_ERROR), got $resetWritten"
    )
  }

  test("response write timeout fails a stalled frame write, closes the channel, and removes the stream") {
    val channel = new StallWriteChannel
    val timeout = scala.concurrent.duration.FiniteDuration(150, java.util.concurrent.TimeUnit.MILLISECONDS)
    val conn = H2ServerConnection(channel, H2Settings.default, 10L * 1024 * 1024, Some(timeout)).assertSuccess
    val stream = conn.connection.registerPeerStream(1).assertSuccess
    stream.receiveHeaders(endStream = true).assertSuccess

    val fiber = runtime
      .fork(conn.sendResponse(1, 200, Nil, Some("payload".getBytes("UTF-8"))))
      .assertSuccess
    assert(channel.entered.await(2, TimeUnit.SECONDS), "writer did not enter the stalled channel write")
    fiber.await.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(Exit.Failure(H2Error.NetworkError(message, _))) =>
        assert(message.contains("timed out"), s"expected write timeout error, got: $message")
      case Result.Success(other) => fail(s"expected typed write timeout failure, got: $other")
      case Result.Failure(error) => fail(s"writer did not terminate within 2s of the write timeout: $error")
    }
    assert(channel.closed, "channel must be closed on write timeout")
    assertEquals(conn.connection.streamCount.assertSuccess, 0, "timed-out stream must be removed")
  }

  test("send-window wait timeout emits GOAWAY(NoError), clears waiters, and removes the stream") {
    val channel = new RecorderChannel
    val timeout = scala.concurrent.duration.FiniteDuration(150, java.util.concurrent.TimeUnit.MILLISECONDS)
    val conn = H2ServerConnection(channel, H2Settings.default, 10L * 1024 * 1024, Some(timeout)).assertSuccess
    val stream = conn.connection.registerPeerStream(1).assertSuccess
    stream.receiveHeaders(endStream = true).assertSuccess
    stream.consumeSendWindow(65535).assertSuccess

    val fiber = runtime
      .fork(conn.sendResponse(1, 200, Nil, Some("payload".getBytes("UTF-8"))))
      .assertSuccess
    fiber.await.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(Exit.Failure(H2Error.NetworkError(message, _))) =>
        assert(message.contains("send-window wait timed out"), s"expected wait timeout error, got: $message")
      case Result.Success(other) => fail(s"expected typed wait timeout failure, got: $other")
      case Result.Failure(error) => fail(s"writer did not terminate within 2s of the wait timeout: $error")
    }
    val written = parseStrict(channel.writtenBytes)
    assert(
      written.exists {
        case goaway: GoAwayFrame => goaway.errorCode == H2ErrorCode.NoError.value
        case _ => false
      },
      s"expected GOAWAY(NoError), got $written"
    )
    assert(!channel.isOpen, "channel must close after the timeout GOAWAY")
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
    assertEquals(stream.windowWaiterCount.assertSuccess, 0, "stream window waiter must be removed")
    assertEquals(
      conn.connection.connectionWindowWaiterCount.assertSuccess,
      0,
      "connection window waiter must be removed"
    )
  }

  test("interrupted send-window wait clears stream and connection waiters and removes the stream") {
    val channel = new RecorderChannel
    val timeout = scala.concurrent.duration.FiniteDuration(30, java.util.concurrent.TimeUnit.SECONDS)
    val conn = H2ServerConnection(channel, H2Settings.default, 10L * 1024 * 1024, Some(timeout)).assertSuccess
    val stream = conn.connection.registerPeerStream(1).assertSuccess
    stream.receiveHeaders(endStream = true).assertSuccess
    stream.consumeSendWindow(65535).assertSuccess

    val fiber = runtime
      .fork(conn.sendResponse(1, 200, Nil, Some("payload".getBytes("UTF-8"))))
      .assertSuccess
    waitUntil(
      2000,
      stream.windowWaiterCount.assertSuccess == 1 &&
        conn.connection.connectionWindowWaiterCount.assertSuccess == 1
    )
    fiber.interrupt(InterruptCause.Cancelled(Some("test interrupt"))).attempt.unsafeRunSync(): Unit
    fiber.await.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(Exit.Interrupt(_, _)) => ()
      case Result.Success(other) => fail(s"expected interrupted writer, got: $other")
      case Result.Failure(error) => fail(s"writer did not terminate within 2s of interruption: $error")
    }
    assertEquals(stream.windowWaiterCount.assertSuccess, 0, "stream waiter must be removed on interruption")
    assertEquals(
      conn.connection.connectionWindowWaiterCount.assertSuccess,
      0,
      "connection waiter must be removed on interruption"
    )
    assertEquals(conn.connection.streamCount.assertSuccess, 0, "interrupted stream must be removed")
  }

  /** Channel whose first write blocks after signalling entry and only fails after being released
    * and interrupted, matching a blocked socket write that observes cancellation only when it
    * unwinds.
    */
  /** Channel that blocks in write until interrupted or closed. */
  private final class StallWriteChannel extends WritableByteChannel with ReadableByteChannel {
    val entered = new CountDownLatch(1)
    @volatile var closed = false

    override def read(dst: ByteBuffer): Int = -1

    override def write(src: ByteBuffer): Int = {
      entered.countDown()
      while !closed do {
        try Thread.sleep(25)
        catch {
          case _: InterruptedException =>
            throw new java.nio.channels.ClosedByInterruptException()
        }
      }
      throw new java.nio.channels.ClosedChannelException()
    }

    override def isOpen: Boolean = !closed

    override def close(): Unit = { closed = true }
  }

  private final class BlockingWriteChannel extends WritableByteChannel with ReadableByteChannel {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    private val firstWrite = new AtomicBoolean(true)
    @volatile private var open = true

    override def read(dst: ByteBuffer): Int = -1

    override def write(src: ByteBuffer): Int = {
      if firstWrite.compareAndSet(true, false) then {
        entered.countDown()
        var interrupted = false
        while release.getCount > 0L do {
          try release.await()
          catch { case _: InterruptedException => interrupted = true }
        }
        if interrupted then throw new InterruptedException("blocked channel write interrupted")
      }
      val count = src.remaining
      src.position(src.limit())
      count
    }

    override def isOpen: Boolean = open

    override def close(): Unit = { open = false }
  }
}
