package org.ardaproject.eru.http.h2

import munit.FunSuite

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

import org.ardaproject.eru.*
import org.ardaproject.eru.http.TestHelpers.*
import org.ardaproject.eru.http.{Bytes, Chunk, ChunkStream, HttpError}
import org.ardaproject.eru.prelude.*

/** Tests for pull-driven HTTP/2 server response streaming. */
class H2ServerStreamingResponseSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  private final class TestChannel extends WritableByteChannel with ReadableByteChannel {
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

  private def registerRequest(conn: H2ServerConnection, streamId: Int): H2Stream = {
    val stream = conn.connection.registerPeerStream(streamId).assertSuccess
    stream.receiveHeaders(endStream = true).assertSuccess
    stream
  }

  private def parseFrames(bytes: Array[Byte]): List[H2ParsedFrame] = {
    val buffer = ByteBuffer.wrap(bytes)
    val out = List.newBuilder[H2ParsedFrame]
    while buffer.hasRemaining do {
      if buffer.remaining < H2Frame.HeaderSize then fail(s"truncated frame header: ${buffer.remaining} bytes")
      H2FrameCodec.parseFrame(buffer).attempt.unsafeRunSync() match {
        case Result.Success(frame) => out += frame
        case Result.Failure(error) => fail(s"invalid written frame stream: $error")
      }
    }
    out.result()
  }

  private def decodeHeaders(frame: HeadersFrame): List[(String, String)] = {
    new HpackDecoder()
      .decode(ByteBuffer.wrap(frame.headerBlock))
      .assertSuccess
      .map { case (name, value, _) => (name, value) }
  }

  private def awaitExit(
    fiber: Fiber[H2Error, Unit],
    timeout: Duration = Duration.ofSeconds(5)
  ): Exit[H2Error, Unit] =
    fiber.await.timeout(timeout).attempt.unsafeRunSync() match {
      case Result.Success(exit) => exit
      case Result.Failure(error) => fail(s"streaming fiber did not complete within $timeout: $error")
    }

  private def waitUntil(timeoutMillis: Long, condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
    while !condition && System.nanoTime() < deadline do Thread.sleep(2L)
    assert(condition, s"condition not reached within ${timeoutMillis}ms")
  }

  private def dataBytesWritten(channel: TestChannel): Int =
    parseFrames(channel.writtenBytes).collect { case data: DataFrame => data.data.length }.sum

  test("streaming response sends HEADERS without END_STREAM, chunks immediately, trailing empty END_STREAM") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    registerRequest(conn, 1)

    val chunks = ChunkStream.fromChunks(Chunk.fromString("one"), Chunk.fromString("two"))
    conn
      .sendStreamingResponse(
        1,
        200,
        List(("connection", "keep-alive"), ("x-ok", "yes")),
        chunks
      )
      .assertSuccess

    val frames = parseFrames(channel.writtenBytes)
    assertEquals(frames.length, 4)
    frames.head match {
      case headers: HeadersFrame =>
        assert(!headers.isEndStream, "streaming HEADERS must not carry END_STREAM")
        val decoded = decodeHeaders(headers)
        assertEquals(decoded.head, (":status", "200"))
        assertEquals(decoded.tail, List(("x-ok", "yes")))
      case other => fail(s"expected HEADERS first, got $other")
    }
    frames(1) match {
      case data: DataFrame =>
        assertEquals(new String(data.data, "UTF-8"), "one")
        assert(!data.isEndStream, "non-final chunk must not carry END_STREAM")
      case other => fail(s"expected first DATA, got $other")
    }
    frames(2) match {
      case data: DataFrame =>
        assertEquals(new String(data.data, "UTF-8"), "two")
        assert(!data.isEndStream, "unknown-length streaming chunks must not carry END_STREAM")
      case other => fail(s"expected second DATA, got $other")
    }
    frames(3) match {
      case data: DataFrame =>
        assert(data.data.isEmpty, "unknown-length terminal frame must be empty DATA")
        assert(data.isEndStream, "terminal empty DATA must carry END_STREAM")
      case other => fail(s"expected trailing empty DATA, got $other")
    }
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("streaming response pulls one chunk at a time without one-chunk lookahead") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    registerRequest(conn, 1)

    val dataFramesAtPull = scala.collection.mutable.ArrayBuffer.empty[Int]
    def step(index: Int): ChunkStream =
      ChunkStream.eval(
        Eru.effect {
          val dataCount = parseFrames(channel.writtenBytes).count { case _: DataFrame => true; case _ => false }
          dataFramesAtPull.synchronized { dataFramesAtPull += dataCount }
          if index < 3 then ChunkStream.fromString(s"chunk-$index") ++ step(index + 1)
          else ChunkStream.empty
        }.attempt.map {
          case Result.Success(stream) => stream
          case Result.Failure(_) => ChunkStream.empty
        }
      )

    conn.sendStreamingResponse(1, 200, Nil, step(0)).assertSuccess

    assertEquals(
      dataFramesAtPull.toList,
      List(0, 1, 2, 3),
      "each chunk pull must follow the DATA frame for the previous chunk"
    )
    val payloads = parseFrames(channel.writtenBytes).collect { case data: DataFrame => data.data }
    assertEquals(payloads.map(bytes => new String(bytes, "UTF-8")), List("chunk-0", "chunk-1", "chunk-2", ""))
  }

  test("streaming response caps DATA payloads at LocalDataFrameCap with a large peer maxFrameSize") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    conn.connection
      .applyPeerSettings(List(SettingsEntry(H2Frame.SettingsParam.MaxFrameSize, 64 * 1024)))
      .assertSuccess
    registerRequest(conn, 1)

    val payload = Array.fill[Byte](H2ServerConnection.LocalDataFrameCap * 2 + 1000)('x'.toByte)
    conn
      .sendStreamingResponse(1, 200, Nil, ChunkStream.fromBytes(Bytes.fromArray(payload)))
      .assertSuccess

    val dataFrames = parseFrames(channel.writtenBytes).collect { case data: DataFrame => data }
    assertEquals(
      dataFrames.map(_.data.length),
      List(H2ServerConnection.LocalDataFrameCap, H2ServerConnection.LocalDataFrameCap, 1000, 0)
    )
    assert(dataFrames.take(3).forall(frame => !frame.isEndStream))
    assert(dataFrames.last.isEndStream && dataFrames.last.data.isEmpty)
    assertEquals(dataFrames.take(3).map(_.data.length).sum, payload.length)
  }

  test("sendResponse also caps DATA payloads at LocalDataFrameCap") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    conn.connection
      .applyPeerSettings(List(SettingsEntry(H2Frame.SettingsParam.MaxFrameSize, 64 * 1024)))
      .assertSuccess
    registerRequest(conn, 1)

    val body = Array.fill[Byte](H2ServerConnection.LocalDataFrameCap + 1000)('y'.toByte)
    conn.sendResponse(1, 200, Nil, Some(body)).assertSuccess

    val dataFrames = parseFrames(channel.writtenBytes).collect { case data: DataFrame => data }
    assertEquals(dataFrames.map(_.data.length), List(H2ServerConnection.LocalDataFrameCap, 1000))
    assert(!dataFrames.head.isEndStream)
    assert(dataFrames.last.isEndStream)
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("empty streaming response sends empty DATA with END_STREAM for None and Some(0)") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    registerRequest(conn, 1)
    conn.sendStreamingResponse(1, 200, Nil, ChunkStream.empty).assertSuccess

    val firstFrames = parseFrames(channel.writtenBytes)
    assertEquals(firstFrames.length, 2)
    firstFrames.head match {
      case headers: HeadersFrame => assert(!headers.isEndStream)
      case other => fail(s"expected HEADERS, got $other")
    }
    firstFrames(1) match {
      case data: DataFrame =>
        assert(data.data.isEmpty)
        assert(data.isEndStream)
      case other => fail(s"expected empty terminal DATA, got $other")
    }

    val channel2 = new TestChannel
    val conn2 = H2ServerConnection(channel2).assertSuccess
    registerRequest(conn2, 1)
    conn2.sendStreamingResponse(1, 200, Nil, ChunkStream.empty, Some(0L)).assertSuccess
    val secondFrames = parseFrames(channel2.writtenBytes)
    assertEquals(secondFrames.length, 2)
    secondFrames(1) match {
      case data: DataFrame =>
        assert(data.data.isEmpty)
        assert(data.isEndStream)
      case other => fail(s"expected empty terminal DATA, got $other")
    }
    assertEquals(conn2.connection.streamCount.assertSuccess, 0)
  }

  test("content-length exact ends on the final chunk frame without pulling past it") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    registerRequest(conn, 1)
    val pulls = new AtomicInteger(0)
    val chunks = ChunkStream
      .fromChunks(Chunk.fromString("abc"), Chunk.fromString("def"), Chunk.fromString("ignored"))
      .map { chunk =>
        pulls.incrementAndGet(): Unit
        chunk
      }

    conn.sendStreamingResponse(1, 200, Nil, chunks, Some(6L)).assertSuccess

    val frames = parseFrames(channel.writtenBytes)
    assertEquals(frames.length, 3)
    frames(1) match {
      case data: DataFrame =>
        assertEquals(new String(data.data, "UTF-8"), "abc")
        assert(!data.isEndStream)
      case other => fail(s"expected first DATA, got $other")
    }
    frames(2) match {
      case data: DataFrame =>
        assertEquals(new String(data.data, "UTF-8"), "def")
        assert(data.isEndStream, "exact content-length must set END_STREAM on the final DATA frame")
      case other => fail(s"expected final DATA, got $other")
    }
    assertEquals(pulls.get(), 2, "must stop pulling once content-length is satisfied")
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("content-length overrun sends RST_STREAM(PROTOCOL_ERROR) and stops pulling") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    registerRequest(conn, 1)
    val pulls = new AtomicInteger(0)
    val chunks = ChunkStream
      .fromChunks(Chunk.fromString("abc"), Chunk.fromString("def"), Chunk.fromString("ghi"))
      .map { chunk =>
        pulls.incrementAndGet(): Unit
        chunk
      }

    conn.sendStreamingResponse(1, 200, Nil, chunks, Some(5L)).attempt.unsafeRunSync() match {
      case Result.Failure(
            H2Error.StreamError(1, H2ErrorCode.ProtocolError, Some("Content-Length mismatch: expected 5, got 6"))
          ) =>
        ()
      case other => fail(s"expected counts-only content-length StreamError, got $other")
    }

    val frames = parseFrames(channel.writtenBytes)
    val dataFrames = frames.collect { case data: DataFrame => data }
    assertEquals(dataFrames.map(frame => new String(frame.data, "UTF-8")), List("abc"))
    assert(dataFrames.forall(!_.isEndStream))
    val rsts = frames.collect { case rst: RstStreamFrame => rst }
    assertEquals(rsts.length, 1)
    assertEquals(rsts.head.errorCode, H2ErrorCode.ProtocolError.value)
    assertEquals(pulls.get(), 2)
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("content-length zero rejects a non-empty chunk without writing DATA") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    registerRequest(conn, 1)

    conn
      .sendStreamingResponse(1, 200, Nil, ChunkStream.fromString("x"), Some(0L))
      .attempt
      .unsafeRunSync() match {
      case Result.Failure(
            H2Error.StreamError(1, H2ErrorCode.ProtocolError, Some("Content-Length mismatch: expected 0, got 1"))
          ) =>
        ()
      case other => fail(s"expected counts-only content-length StreamError, got $other")
    }
    val frames = parseFrames(channel.writtenBytes)
    assert(!frames.exists { case _: DataFrame => true; case _ => false }, s"unexpected DATA: $frames")
    val rsts = frames.collect { case rst: RstStreamFrame => rst }
    assertEquals(rsts.length, 1)
    assertEquals(rsts.head.errorCode, H2ErrorCode.ProtocolError.value)
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("content-length premature end sends RST_STREAM(PROTOCOL_ERROR)") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    registerRequest(conn, 1)

    conn
      .sendStreamingResponse(1, 200, Nil, ChunkStream.fromString("abc"), Some(5L))
      .attempt
      .unsafeRunSync() match {
      case Result.Failure(
            H2Error.StreamError(1, H2ErrorCode.ProtocolError, Some("Content-Length mismatch: expected 5, got 3"))
          ) =>
        ()
      case other => fail(s"expected counts-only content-length StreamError, got $other")
    }

    val frames = parseFrames(channel.writtenBytes)
    val dataFrames = frames.collect { case data: DataFrame => data }
    assertEquals(dataFrames.length, 1)
    assertEquals(new String(dataFrames.head.data, "UTF-8"), "abc")
    assert(!dataFrames.head.isEndStream)
    val rsts = frames.collect { case rst: RstStreamFrame => rst }
    assertEquals(rsts.length, 1)
    assertEquals(rsts.head.errorCode, H2ErrorCode.ProtocolError.value)
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("chunk pull failure after HEADERS sends one RST_STREAM(INTERNAL_ERROR) with no leaked text") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    registerRequest(conn, 1)
    val secret = "TOP-SECRET-EXCEPTION-TEXT"
    val chunks = ChunkStream.fromString("ok") ++ ChunkStream.fail(HttpError.NetworkError(secret, None))

    conn.sendStreamingResponse(1, 200, Nil, chunks).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.StreamError(1, H2ErrorCode.InternalError, None)) => ()
      case other => fail(s"expected StreamError(InternalError, None), got $other")
    }

    val frames = parseFrames(channel.writtenBytes)
    val rsts = frames.collect { case rst: RstStreamFrame => rst }
    assertEquals(rsts.length, 1, s"expected exactly one RST_STREAM, got $rsts")
    assertEquals(rsts.head.errorCode, H2ErrorCode.InternalError.value)
    assertEquals(rsts.head.header.length, 4, "RST_STREAM must carry only the error code")
    val wireText = new String(channel.writtenBytes, "ISO-8859-1")
    assert(!wireText.contains(secret), "exception text leaked into frames")
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("peer reset mid-stream stops pulls and sends no RST_STREAM back") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    val stream = registerRequest(conn, 1)
    stream.consumeSendWindow(65535 - 4).assertSuccess
    val pulls = new AtomicInteger(0)
    val chunks = ChunkStream
      .fromChunks(Chunk.fromString("AAAA"), Chunk.fromString("BBBB"), Chunk.fromString("CCCC"))
      .map { chunk =>
        pulls.incrementAndGet(): Unit
        chunk
      }
    val fiber = runtime.fork(conn.sendStreamingResponse(1, 200, Nil, chunks)).assertSuccess
    waitUntil(3000, pulls.get() >= 2)

    stream.reset().assertSuccess
    conn.connection.removeStream(1).assertSuccess

    awaitExit(fiber) match {
      case Exit.Failure(H2Error.StreamError(1, H2ErrorCode.Cancel, Some("stream reset by peer"))) => ()
      case other => fail(s"expected peer-reset StreamError(Cancel), got $other")
    }
    val frames = parseFrames(channel.writtenBytes)
    assert(!frames.exists { case _: RstStreamFrame => true; case _ => false }, s"unexpected RST back: $frames")
    val dataFrames = frames.collect { case data: DataFrame => data }
    assertEquals(dataFrames.map(frame => new String(frame.data, "UTF-8")), List("AAAA"))
    assertEquals(pulls.get(), 2, "no pull after reset")
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("received GOAWAY mid-stream stops pulls and sends no RST_STREAM back") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    val stream = registerRequest(conn, 1)
    stream.consumeSendWindow(65535 - 4).assertSuccess
    val pulls = new AtomicInteger(0)
    val chunks = ChunkStream
      .fromChunks(Chunk.fromString("AAAA"), Chunk.fromString("BBBB"), Chunk.fromString("CCCC"))
      .map { chunk =>
        pulls.incrementAndGet(): Unit
        chunk
      }
    val fiber = runtime.fork(conn.sendStreamingResponse(1, 200, Nil, chunks)).assertSuccess
    waitUntil(3000, pulls.get() >= 2)

    conn.connection.receiveGoaway(1, H2ErrorCode.EnhanceYourCalm).assertSuccess

    awaitExit(fiber) match {
      case Exit.Failure(
            H2Error.ConnectionError(H2ErrorCode.EnhanceYourCalm, Some("connection going away"))
          ) =>
        ()
      case other => fail(s"expected ConnectionError(EnhanceYourCalm) for GOAWAY, got $other")
    }
    val frames = parseFrames(channel.writtenBytes)
    assert(!frames.exists { case _: RstStreamFrame => true; case _ => false }, s"unexpected RST back: $frames")
    assertEquals(pulls.get(), 2, "no pull after GOAWAY")
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("sent GOAWAY mid-stream wakes a parked writer with no RST_STREAM") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    val stream = registerRequest(conn, 1)
    stream.consumeSendWindow(65535 - 4).assertSuccess
    val pulls = new AtomicInteger(0)
    val chunks = ChunkStream
      .fromChunks(Chunk.fromString("AAAA"), Chunk.fromString("BBBB"))
      .map { chunk =>
        pulls.incrementAndGet(): Unit
        chunk
      }
    val fiber = runtime.fork(conn.sendStreamingResponse(1, 200, Nil, chunks)).assertSuccess
    waitUntil(3000, pulls.get() >= 2)

    conn.connection.initiateGoaway().assertSuccess

    awaitExit(fiber) match {
      case Exit.Failure(H2Error.ConnectionError(H2ErrorCode.NoError, Some("connection going away"))) => ()
      case other => fail(s"expected ConnectionError(NoError) for sent GOAWAY, got $other")
    }
    val frames = parseFrames(channel.writtenBytes)
    assert(!frames.exists { case _: RstStreamFrame => true; case _ => false }, s"unexpected RST back: $frames")
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("three concurrent streams share a constrained connection window without deadlock") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    registerRequest(conn, 1)
    registerRequest(conn, 3)
    registerRequest(conn, 5)
    conn.connection.consumeConnectionSendWindow(65535).assertSuccess

    val bodies = Map(
      1 -> List.fill(40)('A').mkString,
      3 -> List.fill(40)('B').mkString,
      5 -> List.fill(40)('C').mkString
    )
    val fibers = bodies.toList.map { case (streamId, body) =>
      runtime
        .fork(conn.sendStreamingResponse(streamId, 200, Nil, ChunkStream.fromString(body)))
        .assertSuccess
    }

    (1 to 60).foreach { _ =>
      Thread.sleep(5L)
      conn.connection.replenishConnectionSendWindow(7).assertSuccess
    }
    fibers.foreach { fiber =>
      awaitExit(fiber, Duration.ofSeconds(5)) match {
        case Exit.Success(()) => ()
        case other => fail(s"concurrent stream did not complete cleanly: $other")
      }
    }

    val frames = parseFrames(channel.writtenBytes)
    bodies.foreach { case (streamId, expected) =>
      val streamFrames = frames.filter {
        case data: DataFrame => data.streamId == streamId
        case headers: HeadersFrame => headers.streamId == streamId
        case _ => false
      }
      val headers = streamFrames.collectFirst { case headers: HeadersFrame => headers }
      assert(headers.exists(!_.isEndStream), s"stream $streamId missing streaming HEADERS")
      val dataFrames = streamFrames.collect { case data: DataFrame => data }
      assertEquals(dataFrames.count(_.isEndStream), 1, s"stream $streamId terminal frame count")
      val payload = dataFrames.map(frame => new String(frame.data, "UTF-8")).mkString
      assertEquals(payload, expected, s"stream $streamId payload mismatch")
    }
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("streaming response respects a small stream window with incremental stream and connection updates") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    conn.connection
      .applyPeerSettings(List(SettingsEntry(H2Frame.SettingsParam.InitialWindowSize, 8)))
      .assertSuccess
    val stream = registerRequest(conn, 1)
    conn.connection.consumeConnectionSendWindow(65535 - 3).assertSuccess

    val body = Array.tabulate[Byte](64)(i => ('a' + (i % 26)).toByte)
    val fiber = runtime
      .fork(conn.sendStreamingResponse(1, 200, Nil, ChunkStream.fromBytes(Bytes.fromArray(body))))
      .assertSuccess

    val deadline = System.nanoTime() + 4_000_000_000L
    var replenishments = 0
    while dataBytesWritten(channel) < body.length && System.nanoTime() < deadline do {
      if stream.sendWindow.assertSuccess <= 0 then {
        stream.replenishSendWindow(8).assertSuccess
        replenishments += 1
      }
      if conn.connection.connectionSendWindow.assertSuccess <= 0 then {
        conn.connection.replenishConnectionSendWindow(8).assertSuccess
        replenishments += 1
      }
      Thread.sleep(1L)
    }

    awaitExit(fiber, Duration.ofSeconds(5)) match {
      case Exit.Success(()) => ()
      case other => fail(s"streaming response did not complete under limited windows: $other")
    }

    val frames = parseFrames(channel.writtenBytes)
    val dataFrames = frames.collect { case data: DataFrame => data }
    assert(dataFrames.nonEmpty, "streaming response emitted no DATA")
    assertEquals(dataFrames.head.data.length, 3, "first DATA frame must respect the initial 3-byte connection credit")
    assert(
      dataFrames.forall(_.data.length <= 8),
      s"DATA frame exceeded stream credit: ${dataFrames.map(_.data.length)}"
    )
    assertEquals(dataFrames.map(_.data.length).sum, body.length)
    assertEquals(
      dataFrames.map(frame => new String(frame.data, "UTF-8")).mkString,
      new String(body, "UTF-8")
    )
    assertEquals(dataFrames.count(_.isEndStream), 1, "expected exactly one terminal END_STREAM")
    assert(replenishments > 0, "test did not exercise window replenishment")
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("HEADERS and CONTINUATION frames stay contiguous under concurrent DATA writes on a short-write channel") {
    val channel = new ShortWriteYieldingChannel(maxPerWrite = 64, delayMillis = 1L)
    val conn = H2ServerConnection(channel).assertSuccess
    registerRequest(conn, 1)
    registerRequest(conn, 3)
    val largeValue = "~" * (24 * 1024)

    val headerFiber = runtime
      .fork(
        conn.sendStreamingResponse(1, 200, List(("x-large", largeValue)), ChunkStream.fromString("one"))
      )
      .assertSuccess
    waitUntil(3000, channel.writtenBytes.nonEmpty)
    val dataFiber = runtime
      .fork(
        conn.sendStreamingResponse(3, 200, Nil, ChunkStream.fromString("B" * 4096))
      )
      .assertSuccess

    awaitExit(headerFiber, Duration.ofSeconds(10)) match {
      case Exit.Success(()) => ()
      case other => fail(s"header stream did not complete cleanly: $other")
    }
    awaitExit(dataFiber, Duration.ofSeconds(10)) match {
      case Exit.Success(()) => ()
      case other => fail(s"data stream did not complete cleanly: $other")
    }

    val frames = parseFrames(channel.writtenBytes)
    var openHeaderStream: Option[Int] = None
    var sawSplitHeaderBlock = false
    frames.foreach {
      case headers: HeadersFrame if !headers.isEndHeaders =>
        assert(openHeaderStream.isEmpty, s"HEADERS before END_HEADERS on stream $openHeaderStream")
        openHeaderStream = Some(headers.streamId)
        sawSplitHeaderBlock = true
      case cont: ContinuationFrame =>
        assertEquals(openHeaderStream, Some(cont.streamId), s"CONTINUATION outside its header block: $cont")
        if cont.isEndHeaders then openHeaderStream = None
      case other =>
        assert(openHeaderStream.isEmpty, s"frame interleaved between HEADERS and CONTINUATION: $other")
    }
    assert(openHeaderStream.isEmpty, s"unterminated header block on stream $openHeaderStream")
    assert(sawSplitHeaderBlock, "test did not produce a split HEADERS/CONTINUATION block")

    val stream1Payload = frames.collect { case data: DataFrame if data.streamId == 1 => data.data }
      .map(bytes => new String(bytes, "UTF-8"))
      .mkString
    val stream3Payload = frames.collect { case data: DataFrame if data.streamId == 3 => data.data }
      .map(bytes => new String(bytes, "UTF-8"))
      .mkString
    assertEquals(stream1Payload, "one")
    assertEquals(stream3Payload, "B" * 4096)
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
  }

  test("sendStreamingResponse fails with ProtocolError StreamError for an unknown stream") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess

    conn.sendStreamingResponse(1, 200, Nil, ChunkStream.empty).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.StreamError(1, H2ErrorCode.ProtocolError, Some(message))) =>
        assert(message.contains("Unknown stream 1"), message)
      case other => fail(s"expected ProtocolError StreamError for unknown stream, got $other")
    }
    assert(channel.writtenBytes.isEmpty, "unknown stream must not write frames")
  }

  test("sendStreamingResponse on a closed stream removes the stream, writes no frames, and returns unit") {
    val channel = new TestChannel
    val conn = H2ServerConnection(channel).assertSuccess
    val stream = registerRequest(conn, 1)
    stream.reset().assertSuccess

    conn.sendStreamingResponse(1, 200, Nil, ChunkStream.empty).assertSuccess
    assertEquals(conn.connection.streamCount.assertSuccess, 0)
    assert(channel.writtenBytes.isEmpty, "closed stream must not write frames")
  }

  private final class ShortWriteYieldingChannel(maxPerWrite: Int, delayMillis: Long)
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
}
