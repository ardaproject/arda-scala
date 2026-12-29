package org.ardaproject.eru.http.h2

import munit.FunSuite

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}
import java.time.Duration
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
}
