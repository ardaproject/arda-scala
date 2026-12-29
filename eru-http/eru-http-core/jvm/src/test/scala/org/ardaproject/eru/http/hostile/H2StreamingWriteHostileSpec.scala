package org.ardaproject.eru.http.hostile

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

import org.ardaproject.eru.*
import org.ardaproject.eru.http.ChunkStream
import org.ardaproject.eru.http.TestHelpers.*
import org.ardaproject.eru.http.h2.*
import org.ardaproject.eru.prelude.*

/** Hostile tests for the HTTP/2 streaming write path: a zero-window parked writer and 500
  * sequential completed streams, with heap/thread/FD deltas from [[ResourceSnapshot]].
  */
class H2StreamingWriteHostileSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  private final class RecordingChannel extends WritableByteChannel with ReadableByteChannel {
    private val written = scala.collection.mutable.ArrayBuffer.empty[Byte]
    @volatile private var open = true

    def writtenBytes: Array[Byte] = written.synchronized(written.toArray)

    override def read(dst: ByteBuffer): Int = -1

    override def write(src: ByteBuffer): Int = written.synchronized {
      val bytes = new Array[Byte](src.remaining)
      src.get(bytes)
      written ++= bytes
      bytes.length
    }

    override def isOpen: Boolean = open

    override def close(): Unit = { open = false }
  }

  private final class DiscardingChannel extends WritableByteChannel with ReadableByteChannel {
    @volatile private var open = true

    override def read(dst: ByteBuffer): Int = -1

    override def write(src: ByteBuffer): Int = synchronized {
      val count = src.remaining
      src.position(src.limit())
      count
    }

    override def isOpen: Boolean = open

    override def close(): Unit = { open = false }
  }

  private def parseFrames(bytes: Array[Byte]): List[H2ParsedFrame] = {
    val buffer = ByteBuffer.wrap(bytes)
    val out = List.newBuilder[H2ParsedFrame]
    def loop(): List[H2ParsedFrame] =
      if buffer.remaining < H2Frame.HeaderSize then out.result()
      else {
        H2FrameCodec.parseFrame(buffer).attempt.unsafeRunSync() match {
          case Result.Success(frame) =>
            out += frame
            loop()
          case Result.Failure(_) => out.result()
        }
      }
    loop()
  }

  private def waitUntil(timeoutMillis: Long, condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
    while !condition && System.nanoTime() < deadline do Thread.sleep(2L)
    assert(condition, s"condition not reached within ${timeoutMillis}ms")
  }

  test("zero-window parked streaming writer stays bounded and cancels cleanly") {
    requireHostileMode()

    val channel = new RecordingChannel
    val conn = H2ServerConnection(channel).assertSuccess
    val stream = conn.connection.registerPeerStream(1).assertSuccess
    stream.receiveHeaders(endStream = true).assertSuccess
    conn.connection.consumeConnectionSendWindow(65535).assertSuccess

    val pulls = new AtomicInteger(0)
    val chunks = ChunkStream.fromString("blocked").map { chunk =>
      pulls.incrementAndGet(): Unit
      chunk
    }

    val before = ResourceSnapshot.capture()
    val fiber = runtime.fork(conn.sendStreamingResponse(1, 200, Nil, chunks)).assertSuccess
    waitUntil(3000, pulls.get() >= 1)
    Thread.sleep(200L)
    val after = ResourceSnapshot.capture()
    val delta = after.minus(before)
    println(s"hostile zero-window parked writer delta: $delta")

    assertEquals(pulls.get(), 1, "parked writer must not pull ahead or busy-loop")
    val parkedFrames = parseFrames(channel.writtenBytes)
    assert(
      !parkedFrames.exists { case _: DataFrame => true; case _ => false },
      s"zero-window writer emitted DATA: $parkedFrames"
    )
    assert(delta.heapUsedBytes < 32L * 1024 * 1024, s"parked writer heap delta ${delta.heapUsedBytes} bytes")
    assert(delta.threadCount <= 8, s"parked writer thread delta ${delta.threadCount}")
    if ResourceSnapshot.fdCountSupported then {
      assert(delta.openFileDescriptors <= 4, s"parked writer FD delta ${delta.openFileDescriptors}")
    }

    fiber
      .interrupt(InterruptCause.Cancelled(Some("hostile parked writer cleanup")))
      .attempt
      .unsafeRunSync(): Unit
    val exit = fiber.await.timeout(Duration.ofSeconds(5)).attempt.unsafeRunSync() match {
      case Result.Success(value) => value
      case Result.Failure(error) => fail(s"parked writer did not terminate after interrupt: $error")
    }
    exit match {
      case Exit.Interrupt(_, _) => ()
      case other => fail(s"expected interrupted parked writer, got $other")
    }
    val finalFrames = parseFrames(channel.writtenBytes)
    assert(
      !finalFrames.exists { case _: RstStreamFrame => true; case _ => false },
      s"caller interruption must not send RST_STREAM: $finalFrames"
    )
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("500 sequential completed streams retain no stream state or large resource deltas") {
    requireHostileMode()

    val channel = new DiscardingChannel
    val conn = H2ServerConnection(channel).assertSuccess

    def completeStream(streamId: Int): Unit = {
      val stream = conn.connection.registerPeerStream(streamId).assertSuccess
      stream.receiveHeaders(endStream = true).assertSuccess
      conn
        .sendResponse(streamId, 200, List(("content-type", "text/plain")), Some("ok".getBytes("UTF-8")))
        .assertSuccess
    }

    (1 to 20).foreach(index => completeStream(2 * index - 1))

    val before = ResourceSnapshot.capture()
    val startId = 41
    (0 until 500).foreach { index =>
      completeStream(startId + 2 * index)
      if index % 50 == 0 then {
        assertEquals(conn.connection.streamCount.assertSuccess, 0)
      }
    }
    val after = ResourceSnapshot.capture()
    val delta = after.minus(before)
    println(s"hostile 500 sequential streams delta: $delta")

    assertEquals(conn.connection.streamCount.assertSuccess, 0)
    assert(delta.heapUsedBytes < 32L * 1024 * 1024, s"sequential stream heap delta ${delta.heapUsedBytes} bytes")
    assert(delta.threadCount <= 8, s"sequential stream thread delta ${delta.threadCount}")
    if ResourceSnapshot.fdCountSupported then {
      assert(delta.openFileDescriptors <= 4, s"sequential stream FD delta ${delta.openFileDescriptors}")
    }
  }

  test("500 sequential streaming trailer responses retain no stream state or large resource deltas") {
    requireHostileMode()

    val channel = new DiscardingChannel
    val conn = H2ServerConnection(channel).assertSuccess

    def writeTrailerStream(streamId: Int, fields: List[(String, String)]): Result[H2Error, Unit] = {
      val stream = conn.connection.registerPeerStream(streamId).assertSuccess
      stream.receiveHeaders(endStream = true).assertSuccess
      conn
        .sendStreamingResponse(
          streamId,
          200,
          Nil,
          ChunkStream.fromString("ok"),
          contentLength = None,
          trailers = Some(Eru.succeed(fields))
        )
        .attempt
        .unsafeRunSync()
    }

    def assertTrailerStreamOk(streamId: Int): Unit =
      writeTrailerStream(streamId, List("x-trailer" -> "v")) match {
        case Result.Success(_) => ()
        case Result.Failure(error) => fail(s"stream $streamId: unexpected trailer write failure: $error")
      }

    (1 to 20).foreach(index => assertTrailerStreamOk(2 * index - 1))

    val before = ResourceSnapshot.capture()
    val startId = 41
    (0 until 500).foreach { index =>
      val streamId = startId + 2 * index
      if index % 2 == 0 then assertTrailerStreamOk(streamId)
      else
        writeTrailerStream(streamId, List("Content-Length" -> "5")) match {
          case Result.Failure(H2Error.StreamError(id, H2ErrorCode.ProtocolError, _)) if id == streamId => ()
          case other => fail(s"stream $streamId: expected malformed trailer rejection, got $other")
        }
      if index % 50 == 0 then assertEquals(conn.connection.streamCount.assertSuccess, 0)
    }
    val after = ResourceSnapshot.capture()
    val delta = after.minus(before)
    println(s"hostile 500 sequential streaming trailer streams delta: $delta")

    assertEquals(conn.connection.streamCount.assertSuccess, 0)
    assert(
      delta.heapUsedBytes < 32L * 1024 * 1024,
      s"sequential trailer stream heap delta ${delta.heapUsedBytes} bytes"
    )
    assert(delta.threadCount <= 8, s"sequential trailer stream thread delta ${delta.threadCount}")
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors <= 4,
        s"sequential trailer stream FD delta ${delta.openFileDescriptors}"
      )
    }
  }
}
