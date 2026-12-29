package org.ardaproject.eru.http.server

import munit.FunSuite

import java.io.{DataInputStream, EOFException}
import java.net.Socket
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import javax.net.ssl.SSLSocket
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.H2ErrorCode
import org.ardaproject.eru.http.server.H2StreamingTestSupport.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** Non-hostile integration tests for HTTP/2 server streaming responses (`Body.Stream`,
  * `Response.sse`, `Response.withSSE`). Covers incremental delivery, raw frame order and END_STREAM
  * semantics, HEAD and bodyless statuses, pre- and post-header failures, peer RST and GOAWAY,
  * concurrent streams, graceful shutdown bounds, TLS ALPN `h2`, and the absence of a cleartext h2c
  * path.
  */
class H2StreamingSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private def signal(promise: Promise[Nothing, Unit]): Eru[Nothing, Unit] =
    promise.succeed(()).eru.map(_ => ())

  private def await(eru: Eru[Nothing, Unit], timeout: Duration = Duration.ofSeconds(5)): Unit =
    eru.timeout(timeout).assertSuccess

  private def pullChunk(stream: ChunkStream, timeout: Duration = Duration.ofSeconds(5)): Option[(Chunk, ChunkStream)] =
    stream.pull.timeout(timeout).assertSuccess

  private def sleepMillis(millis: Long): Unit = {
    val _ = Eru.effect { Thread.sleep(millis); () }.attempt.unsafeRunSync()
  }

  private def drainText(stream: ChunkStream): String = {
    val builder = new StringBuilder
    var current = stream
    var done = false
    while !done do {
      pullChunk(current) match {
        case None => done = true
        case Some((chunk, rest)) =>
          builder.append(chunk.asString())
          current = rest
      }
    }
    builder.toString
  }

  private def gatedChunk(first: String, second: String, gate: Promise[Nothing, Unit]): ChunkStream =
    ChunkStream.fromString(first) ++ ChunkStream.eval(
      gate.await.eru.map(_ => ChunkStream.fromString(second))
    )

  private def incrementalCase(
    path: String,
    first: String,
    second: String,
    expectedContentType: Option[String]
  )(respond: ChunkStream => Eru[HttpError, Response[Body]]): Unit = {
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val handler: RequestHandler = _ => respond(gatedChunk(first, second, gate))

    withTlsH2Server(handler) { address =>
      val (channel, connection) = connectH2Client(address)
      try {
        assertEquals(channel.getApplicationProtocol, "h2", "TLS ALPN must negotiate h2")
        val streamId = connection.sendRequest("GET", path, s"${address.host}:${address.port}").assertSuccess
        val (headers, bodyStream) = connection
          .receiveResponseStreaming(streamId, 1024 * 1024)
          .timeout(Duration.ofSeconds(5))
          .assertSuccess
        assertEquals(
          headers.collectFirst { case (":status", value) => value },
          Some("200"),
          s"unexpected response headers: $headers"
        )
        assertEquals(
          headers.collectFirst { case ("content-type", value) => value },
          expectedContentType
        )
        assert(
          !headers.exists { case (name, _) => name == "connection" || name == "keep-alive" },
          s"forbidden headers survived: $headers"
        )
        val stream = bodyStream.getOrElse(fail(s"expected a streaming body, headers: $headers"))

        val firstChunk = pullChunk(stream).getOrElse(fail("expected the first chunk before the gate released"))
        assertEquals(firstChunk._1.asString(), first, "first chunk must arrive before the producer completes")

        gate.succeed(()).eru.assertSuccess
        val rest = firstChunk._2
        val fullBody = first + drainText(rest)
        assertEquals(fullBody, first + second, "streamed body must match all chunks")
        assert(
          !fullBody.contains("Internal Server Error") && !headers.exists { case (name, value) =>
            name == "content-type" && value.contains("text/plain")
          },
          "streaming success must not carry a 500 response"
        )
      } finally {
        Try(channel.close()): Unit
      }
    }
  }

  test("incremental HTTP/2 delivery of Response.sse over TLS ALPN h2") {
    incrementalCase("/sse", "data: first\n\n", "data: second\n\n", Some("text/event-stream")) { stream =>
      Response
        .sse(stream)
        .mapError(e =>
          HttpError.InvalidResponse(InvalidResponse(s"SSE header setup failed: $e", "RFC 9110 Section 15.6.1"))
        )
    }
  }

  test("incremental HTTP/2 delivery of Response.withSSE over TLS ALPN h2") {
    incrementalCase("/with-sse", "data: first\n\n", "data: second\n\n", Some("text/event-stream")) { stream =>
      Response
        .ok(Body.Empty)
        .withSSE(stream)
        .mapError(e =>
          HttpError.InvalidResponse(InvalidResponse(s"SSE header setup failed: $e", "RFC 9110 Section 15.6.1"))
        )
    }
  }

  test("incremental HTTP/2 delivery of direct Body.Stream over TLS ALPN h2") {
    incrementalCase("/stream", "first-chunk", "second-chunk", None) { stream =>
      Eru.succeed(Response.ok(Body.Stream(Eru.succeed(stream), None)))
    }
  }

  private def performRaw(
    handler: RequestHandler,
    method: String = "GET",
    path: String = "/",
    clientSettings: List[(Int, Int)] = Nil,
    maxFrames: Int = 256
  ): List[RawFrame] =
    withTlsH2Server(handler) { address =>
      withRawH2(address, clientSettings) { (_, out, in) =>
        sendRequest(out, 1, address, method, path)
        out.flush()
        readFramesUntil(in, maxFrames)(frame =>
          frame.frameType == FrameGoAway ||
            (frame.streamId == 1 && (
              frame.frameType == FrameRstStream ||
                ((frame.frameType == FrameHeaders || frame.frameType == FrameData) && frame.isEndStream)
            ))
        )
      }
    }

  private def stream1Headers(frames: List[RawFrame]): List[(String, String)] =
    frames
      .find(f => f.streamId == 1 && f.frameType == FrameHeaders)
      .map(decodeHeaders)
      .getOrElse(Nil)

  private def stream1Status(frames: List[RawFrame]): Option[String] =
    stream1Headers(frames).collectFirst { case (":status", value) => value }

  test("raw frame fixture: Response.sse writes HEADERS without END_STREAM, ordered DATA, and terminal END_STREAM") {
    val events = List(ServerSentEvent.data("hello"), ServerSentEvent.data("world"))
    val expected = events.map(_.toSSE).mkString
    val handler: RequestHandler = _ =>
      Response
        .sse(ServerSentEvent.toChunkStream(events))
        .mapError(e =>
          HttpError.InvalidResponse(InvalidResponse(s"SSE header setup failed: $e", "RFC 9110 Section 15.6.1"))
        )

    val frames = performRaw(handler, path = "/sse")
    assertEquals(stream1Status(frames), Some("200"), s"expected 200; frames: ${describe(frames)}")
    val headersFrame = frames.find(f => f.streamId == 1 && f.frameType == FrameHeaders).get
    assert(!headersFrame.isEndStream, s"streaming HEADERS must not set END_STREAM; frames: ${describe(frames)}")
    val headers = decodeHeaders(headersFrame)
    assert(headers.contains(("content-type", "text/event-stream")), s"missing content-type: $headers")
    assert(
      !headers.exists { case (name, _) => name == "connection" || name == "keep-alive" },
      s"connection-specific headers survived: $headers"
    )
    val dataFrames = frames.filter(f => f.streamId == 1 && f.frameType == FrameData)
    assert(dataFrames.nonEmpty, s"expected DATA frames; frames: ${describe(frames)}")
    assert(dataFrames.init.forall(!_.isEndStream), "only the terminal DATA frame may set END_STREAM")
    assert(dataFrames.last.isEndStream, "last DATA frame must carry END_STREAM")
    assertEquals(dataText(frames, 1), expected)
    assert(!dataText(frames, 1).contains("Internal Server Error"), "stream must not be a 500 response")
  }

  test("raw frame fixture: empty streaming body ends with an empty END_STREAM DATA frame") {
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(ChunkStream.empty), None)))

    val frames = performRaw(handler)
    assertEquals(stream1Status(frames), Some("200"), s"frames: ${describe(frames)}")
    val headersFrame = frames.find(f => f.streamId == 1 && f.frameType == FrameHeaders).get
    assert(!headersFrame.isEndStream, "HEADERS for a streaming body must not set END_STREAM")
    val dataFrames = frames.filter(f => f.streamId == 1 && f.frameType == FrameData)
    assertEquals(dataFrames.length, 1, s"expected one empty DATA frame; frames: ${describe(frames)}")
    assertEquals(dataFrames.head.payload.length, 0, "empty stream must terminate with empty DATA")
    assert(dataFrames.head.isEndStream, "terminal empty DATA must set END_STREAM")
  }

  test("raw frame fixture: content-length streaming body sends END_STREAM on the final DATA and no extra empty frame") {
    val handler: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(ChunkStream.fromString("abc")), Some(3L))))

    val frames = performRaw(handler)
    assertEquals(stream1Status(frames), Some("200"), s"frames: ${describe(frames)}")
    val dataFrames = frames.filter(f => f.streamId == 1 && f.frameType == FrameData)
    assertEquals(
      dataFrames.length,
      1,
      s"exact content-length must finish on the payload frame; frames: ${describe(frames)}"
    )
    assertEquals(new String(dataFrames.head.payload, UTF_8), "abc")
    assert(dataFrames.head.isEndStream, "final content-length DATA frame must set END_STREAM")
  }

  test("HEAD with a streaming body emits HEADERS with END_STREAM, no DATA, and pulls zero chunks") {
    val pulls = Ref.make(0).assertSuccess
    val stream = ChunkStream.eval(
      pulls.update(_ + 1).map(_ => ChunkStream.fromString("head body"))
    )
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(stream), None)))

    val frames = performRaw(handler, method = "HEAD")
    assertEquals(stream1Status(frames), Some("200"), s"frames: ${describe(frames)}")
    val headersFrame = frames.find(f => f.streamId == 1 && f.frameType == FrameHeaders).get
    assert(headersFrame.isEndStream, "HEAD HEADERS must carry END_STREAM")
    assert(
      !frames.exists(f => f.streamId == 1 && f.frameType == FrameData),
      s"HEAD must not emit DATA; frames: ${describe(frames)}"
    )
    assertEquals(pulls.get.assertSuccess, 0, "HEAD streaming body must not be pulled")
  }

  test("HEAD with a fixed body emits HEADERS with END_STREAM and no DATA") {
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.text("fixed head body")))

    val frames = performRaw(handler, method = "HEAD")
    assertEquals(stream1Status(frames), Some("200"), s"frames: ${describe(frames)}")
    val headersFrame = frames.find(f => f.streamId == 1 && f.frameType == FrameHeaders).get
    assert(headersFrame.isEndStream, "HEAD fixed response HEADERS must carry END_STREAM")
    assert(
      !frames.exists(f => f.streamId == 1 && f.frameType == FrameData),
      s"HEAD fixed response must not emit DATA; frames: ${describe(frames)}"
    )
  }

  test("204 and 304 bodyless responses emit HEADERS with END_STREAM and no DATA") {
    val cases: List[(Response[Body], String)] = List(
      Response.noContent -> "204",
      Response(StatusCode.NotModified, Headers.empty, Body.Empty) -> "304"
    )
    cases.foreach { case (response, expectedStatus) =>
      val frames = performRaw(_ => Eru.succeed(response))
      assertEquals(stream1Status(frames), Some(expectedStatus), s"frames: ${describe(frames)}")
      val headersFrame = frames.find(f => f.streamId == 1 && f.frameType == FrameHeaders).get
      assert(headersFrame.isEndStream, s"$expectedStatus HEADERS must carry END_STREAM")
      assert(
        !frames.exists(f => f.streamId == 1 && f.frameType == FrameData),
        s"$expectedStatus must not emit DATA; frames: ${describe(frames)}"
      )
    }
  }

  test("204 and 304 carrying Body.Stream still yield 500 before headers and pull zero chunks") {
    List(StatusCode.NoContent -> "204", StatusCode.NotModified -> "304").foreach { case (status, label) =>
      val pulls = Ref.make(0).assertSuccess
      val stream = ChunkStream.eval(pulls.update(_ + 1).map(_ => ChunkStream.fromString("x")))
      val handler: RequestHandler =
        _ => Eru.succeed(Response(status, Headers.empty, Body.Stream(Eru.succeed(stream), None)))

      val frames = performRaw(handler)
      assertEquals(stream1Status(frames), Some("500"), s"$label frames: ${describe(frames)}")
      assertEquals(dataText(frames, 1), "Internal Server Error", s"$label expected 500 body")
      assertEquals(pulls.get.assertSuccess, 0, s"$label invalid streaming response must not be pulled")
    }
  }

  test("Body.StreamWithTrailers over HTTP/2 streams chunks then trailer HEADERS carrying END_STREAM") {
    val trailerEvaluations = Ref.make(0).assertSuccess
    val chunks = ChunkStream.fromChunks(Chunk.fromString("hello "), Chunk.fromString("world"))
    val trailers = trailerEvaluations.update(_ + 1).map(_ => List("x-checksum" -> "abc", "x-trace" -> "42"))
    val handler: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.StreamWithTrailers(Eru.succeed(chunks), None, None, trailers)))

    val frames = performRaw(handler, path = "/trailers")
    assertEquals(stream1Status(frames), Some("200"), s"frames: ${describe(frames)}")
    val headerFrames = headersFramesForStream(frames, 1)
    assertEquals(headerFrames.length, 2, s"expected initial and trailer HEADERS; frames: ${describe(frames)}")
    assert(!headerFrames.head.isEndStream, "initial response HEADERS must not set END_STREAM")
    assert(headerFrames.head.isEndHeaders)
    val dataFrames = frames.filter(f => f.streamId == 1 && f.frameType == FrameData)
    assert(dataFrames.nonEmpty, s"expected DATA frames; frames: ${describe(frames)}")
    assert(dataFrames.forall(!_.isEndStream), "DATA must not end the stream when trailers follow")
    assertEquals(dataText(frames, 1), "hello world")
    val trailer = headerFrames(1)
    assert(trailer.isEndStream, "trailer HEADERS must carry END_STREAM")
    assert(trailer.isEndHeaders, "trailer block must set END_HEADERS")
    assertEquals(decodeHeaders(trailer), List("x-checksum" -> "abc", "x-trace" -> "42"))
    assert(
      frames.indexOf(trailer) > frames.lastIndexWhere(f => f.frameType == FrameData),
      s"trailer HEADERS must follow all DATA; frames: ${describe(frames)}"
    )
    assert(
      !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
      s"clean trailer completion must not reset or go away; frames: ${describe(frames)}"
    )
    assertEquals(trailerEvaluations.get.assertSuccess, 1)
  }

  test("HEAD with StreamWithTrailers emits HEADERS END_STREAM and pulls or evaluates nothing") {
    val pulls = Ref.make(0).assertSuccess
    val trailerEvaluations = Ref.make(0).assertSuccess
    val stream = ChunkStream.eval(pulls.update(_ + 1).map(_ => ChunkStream.fromString("head trailer body")))
    val trailers = trailerEvaluations.update(_ + 1).map(_ => List("x-trailer" -> "value"))
    val handler: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.StreamWithTrailers(Eru.succeed(stream), None, None, trailers)))

    val frames = performRaw(handler, method = "HEAD")
    assertEquals(stream1Status(frames), Some("200"), s"frames: ${describe(frames)}")
    val headerFrames = headersFramesForStream(frames, 1)
    assertEquals(headerFrames.length, 1, s"HEAD must emit only initial HEADERS; frames: ${describe(frames)}")
    assert(headerFrames.head.isEndStream, "HEAD HEADERS must carry END_STREAM")
    assert(
      !frames.exists(f => f.streamId == 1 && f.frameType == FrameData),
      s"HEAD must not emit DATA; frames: ${describe(frames)}"
    )
    assertEquals(pulls.get.assertSuccess, 0, "HEAD trailer body must not pull chunks")
    assertEquals(trailerEvaluations.get.assertSuccess, 0, "HEAD trailer body must not evaluate trailers")
  }

  test("204 and 304 carrying StreamWithTrailers yield 500 before headers and evaluate nothing") {
    List(StatusCode.NoContent -> "204", StatusCode.NotModified -> "304").foreach { case (status, label) =>
      val pulls = Ref.make(0).assertSuccess
      val trailerEvaluations = Ref.make(0).assertSuccess
      val stream = ChunkStream.eval(pulls.update(_ + 1).map(_ => ChunkStream.fromString("x")))
      val trailers = trailerEvaluations.update(_ + 1).map(_ => List("x-trailer" -> "value"))
      val handler: RequestHandler =
        _ =>
          Eru.succeed(
            Response(status, Headers.empty, Body.StreamWithTrailers(Eru.succeed(stream), None, None, trailers))
          )

      val frames = performRaw(handler)
      assertEquals(stream1Status(frames), Some("500"), s"$label frames: ${describe(frames)}")
      assertEquals(dataText(frames, 1), "Internal Server Error", s"$label expected 500 body")
      assertEquals(pulls.get.assertSuccess, 0, s"$label rejected trailer body must not pull chunks")
      assertEquals(trailerEvaluations.get.assertSuccess, 0, s"$label rejected trailer body must not evaluate trailers")
      assertEquals(
        headersFramesForStream(frames, 1).length,
        1,
        s"$label must send only the 500 HEADERS; frames: ${describe(frames)}"
      )
    }
  }

  test("HTTP/2 trailer bodies with declared contentLength or explicit Content-Length yield 500 before headers") {
    val explicitContentLength = Headers.empty.add(HeaderNames.ContentLength, "5").assertSuccess
    val cases: List[(String, Option[Long], Headers)] = List(
      ("declared contentLength", Some(5L), Headers.empty),
      ("explicit Content-Length", None, explicitContentLength)
    )
    cases.foreach { case (label, length, headers) =>
      val pulls = Ref.make(0).assertSuccess
      val trailerEvaluations = Ref.make(0).assertSuccess
      val stream = ChunkStream.eval(pulls.update(_ + 1).map(_ => ChunkStream.fromString("hello")))
      val trailers = trailerEvaluations.update(_ + 1).map(_ => List("x-trailer" -> "value"))
      val handler: RequestHandler =
        _ =>
          Eru.succeed(
            Response(StatusCode.Ok, headers, Body.StreamWithTrailers(Eru.succeed(stream), length, None, trailers))
          )

      val frames = performRaw(handler)
      assertEquals(stream1Status(frames), Some("500"), s"$label frames: ${describe(frames)}")
      assertEquals(dataText(frames, 1), "Internal Server Error", s"$label expected 500 body")
      assertEquals(pulls.get.assertSuccess, 0, s"$label must not pull chunks")
      assertEquals(trailerEvaluations.get.assertSuccess, 0, s"$label must not evaluate trailers")
      assertEquals(
        headersFramesForStream(frames, 1).length,
        1,
        s"$label must emit only the 500 HEADERS; frames: ${describe(frames)}"
      )
    }
  }

  private def assertTrailerFailure(
    handler: RequestHandler,
    expectedRst: H2ErrorCode,
    label: String
  ): Unit = {
    val frames = performRaw(handler)
    assertEquals(stream1Status(frames), Some("200"), s"$label frames: ${describe(frames)}")
    val headerFrames = headersFramesForStream(frames, 1)
    assertEquals(
      headerFrames.length,
      1,
      s"$label must emit no trailer HEADERS; frames: ${describe(frames)}"
    )
    assert(!headerFrames.head.isEndStream, s"$label initial HEADERS must not set END_STREAM")
    val rsts = frames.filter(f => f.streamId == 1 && f.frameType == FrameRstStream)
    assertEquals(rsts.length, 1, s"$label expected exactly one RST_STREAM; frames: ${describe(frames)}")
    assertEquals(rsts.head.rstErrorCode, Some(expectedRst.value), s"$label wrong RST code")
    assertEquals(rsts.head.payload.length, 4, s"$label RST_STREAM must carry only the error code")
    assert(
      !frames.exists(f => f.streamId == 1 && f.frameType == FrameData && f.isEndStream),
      s"$label must not complete the stream with END_STREAM; frames: ${describe(frames)}"
    )
    assert(
      !frames.exists(f => f.frameType == FrameGoAway),
      s"$label must not tear down the connection; frames: ${describe(frames)}"
    )
  }

  test("HTTP/2 trailer producer failure and defect after DATA send one RST_STREAM(INTERNAL_ERROR)") {
    val failing: RequestHandler = _ =>
      Eru.succeed(
        Response.ok(
          Body.StreamWithTrailers(
            Eru.succeed(ChunkStream.fromString("hello")),
            None,
            None,
            Eru.fail(HttpError.NetworkError("secret trailer failure text", None))
          )
        )
      )
    assertTrailerFailure(failing, H2ErrorCode.InternalError, "failing trailer producer")
    val frames = performRaw(failing)
    assert(!dataText(frames, 1).contains("secret trailer failure text"), "trailer failure text leaked")

    val defective: RequestHandler = _ =>
      Eru.succeed(
        Response.ok(
          Body.StreamWithTrailers(
            Eru.succeed(ChunkStream.fromString("hello")),
            None,
            None,
            Eru.defect(new RuntimeException("secret trailer defect text"))
          )
        )
      )
    assertTrailerFailure(defective, H2ErrorCode.InternalError, "defective trailer producer")
    assert(!dataText(performRaw(defective), 1).contains("secret trailer defect text"))
  }

  test("HTTP/2 malformed generated trailers send one RST_STREAM(PROTOCOL_ERROR) with no partial trailer block") {
    val cases: List[(String, List[(String, String)])] = List(
      "forbidden field" -> List("Content-Length" -> "5"),
      "pseudo-header field" -> List(":path" -> "/evil"),
      "invalid field name" -> List("X Bad" -> "value"),
      "invalid field value" -> List("x-test" -> "bad\r\nvalue"),
      "65 fields" -> (1 to 65).toList.map(i => s"x-t$i" -> "v"),
      "over 8 KiB" -> List("x-big" -> ("a" * 8160))
    )

    cases.foreach { case (label, fields) =>
      val handler: RequestHandler = _ =>
        Eru.succeed(
          Response.ok(
            Body.StreamWithTrailers(
              Eru.succeed(ChunkStream.fromString("hello")),
              None,
              None,
              Eru.succeed(fields)
            )
          )
        )
      assertTrailerFailure(handler, H2ErrorCode.ProtocolError, label)
      assertEquals(dataText(performRaw(handler), 1), "hello", s"$label body must be intact before reset")
    }
  }

  test("pre-header handler failure and invalid response keep the 500 mapping") {
    val failing: RequestHandler =
      _ => Eru.fail(HttpError.InvalidResponse(InvalidResponse("handler failure", "RFC 9110")))
    val frames = performRaw(failing)
    assertEquals(stream1Status(frames), Some("500"), s"frames: ${describe(frames)}")
    assertEquals(dataText(frames, 1), "Internal Server Error")

    val invalid: RequestHandler = _ => Eru.succeed(Response(StatusCode.Created, Headers.empty, Body.text("created")))
    val invalidFrames = performRaw(invalid)
    assertEquals(stream1Status(invalidFrames), Some("500"), s"frames: ${describe(invalidFrames)}")
    assertEquals(dataText(invalidFrames, 1), "Internal Server Error")
  }

  private def assertPostHeaderProducerFailure(handler: RequestHandler, label: String): Unit = {
    val frames = performRaw(handler)
    assertEquals(stream1Status(frames), Some("200"), s"$label frames: ${describe(frames)}")
    val headersFrame = frames.find(f => f.streamId == 1 && f.frameType == FrameHeaders).get
    assert(!headersFrame.isEndStream, s"$label HEADERS must not set END_STREAM")
    val rsts = frames.filter(f => f.streamId == 1 && f.frameType == FrameRstStream)
    assertEquals(rsts.length, 1, s"$label expected exactly one RST_STREAM; frames: ${describe(frames)}")
    assertEquals(
      rsts.head.rstErrorCode,
      Some(H2ErrorCode.InternalError.value),
      s"$label expected RST_STREAM(INTERNAL_ERROR)"
    )
    assertEquals(rsts.head.payload.length, 4, s"$label RST_STREAM must carry only the error code")
    assert(
      !frames.exists(f =>
        f.streamId == 1 && f.frameType == FrameHeaders && decodeHeaders(f).contains((":status", "500"))
      ),
      s"$label must not send a 500 response"
    )
    val body = dataText(frames, 1)
    assert(
      !body.contains("secret-exception-text") && !body.contains("secret failure text"),
      s"$label leaked error text: $body"
    )
  }

  test("producer ChunkStream.Fail after headers sends one RST_STREAM(INTERNAL_ERROR) with no 500") {
    val handler: RequestHandler = _ =>
      Eru.succeed(
        Response.ok(
          Body.Stream(Eru.succeed(ChunkStream.fail(HttpError.NetworkError("secret failure text", None))), None)
        )
      )
    assertPostHeaderProducerFailure(handler, "ChunkStream.Fail")
  }

  test("defective Body.Stream producer effect after headers sends one RST_STREAM(INTERNAL_ERROR) with no 500") {
    val handler: RequestHandler = _ =>
      Eru.succeed(
        Response.ok(
          Body.Stream(Eru.defect(new RuntimeException("secret-exception-text")), None)
        )
      )
    assertPostHeaderProducerFailure(handler, "defective producer")
  }

  test("client RST_STREAM mid-stream stops pulls, sends no RST back, and the connection serves another stream") {
    val pulls = Ref.make(0).assertSuccess
    val firstPullStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val stream = ChunkStream.eval(
      pulls
        .update(_ + 1)
        .flatMap(_ => signal(firstPullStarted))
        .map(_ =>
          ChunkStream.fromString("first") ++ ChunkStream.eval(
            pulls.update(_ + 1).map(_ => ChunkStream.fromString("second"))
          )
        )
    )
    val handler: RequestHandler = req =>
      if req.uri.path == "/stream" then Eru.succeed(Response.ok(Body.Stream(Eru.succeed(stream), None)))
      else Eru.succeed(Response.ok(Body.text("ok")))

    withTlsH2Server(handler) { address =>
      withRawH2(address, clientSettings = List((4, 0))) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/stream")
        out.flush()
        val headersFrames = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameHeaders)
        assertEquals(stream1Status(headersFrames), Some("200"), s"frames: ${describe(headersFrames)}")
        assert(!headersFrames.find(_.frameType == FrameHeaders).get.isEndStream, "stream HEADERS must not end")
        await(firstPullStarted.await.eru)
        sleepMillis(100)
        assertEquals(pulls.get.assertSuccess, 1, "server should be parked on the zero window after one pull")

        writeFrame(out, FrameRstStream, 0, 1, java.nio.ByteBuffer.allocate(4).putInt(H2ErrorCode.Cancel.value).array())
        out.flush()
        sleepMillis(100)
        assertEquals(pulls.get.assertSuccess, 1, "client RST must stop further pulls")

        sendRequest(out, 3, address, path = "/fixed")
        writeFrame(out, FrameWindowUpdate, 0, 3, java.nio.ByteBuffer.allocate(4).putInt(65535).array())
        out.flush()
        val rest = readFramesForStreams(in, out, Set(3))
        val all = headersFrames ++ rest
        assert(
          !all.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
          s"server must not answer RST_STREAM with RST_STREAM; frames: ${describe(all)}"
        )
        assert(
          !all.exists(f => f.streamId == 1 && f.frameType == FrameData),
          s"no DATA may be sent on the reset stream; frames: ${describe(all)}"
        )
        val stream3Headers = rest.find(f => f.streamId == 3 && f.frameType == FrameHeaders).get
        assertEquals(decodeHeaders(stream3Headers).collectFirst { case (":status", v) => v }, Some("200"))
        assertEquals(dataText(rest, 3), "ok", s"connection should serve another stream; frames: ${describe(rest)}")
        assertEquals(pulls.get.assertSuccess, 1, "pulls must stay stopped after RST")
      }
    }
  }

  test("peer GOAWAY mid-stream stops pulls, sends no RST, and closes the connection") {
    val pulls = Ref.make(0).assertSuccess
    val firstPullStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val stream = ChunkStream.eval(
      pulls
        .update(_ + 1)
        .flatMap(_ => signal(firstPullStarted))
        .map(_ =>
          ChunkStream.fromString("first") ++ ChunkStream.eval(
            pulls.update(_ + 1).map(_ => ChunkStream.fromString("second"))
          )
        )
    )
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(stream), None)))

    withTlsH2Server(handler) { address =>
      withRawH2(address, clientSettings = List((4, 0))) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/stream")
        out.flush()
        val headersFrames = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameHeaders)
        assertEquals(stream1Status(headersFrames), Some("200"), s"frames: ${describe(headersFrames)}")
        await(firstPullStarted.await.eru)
        sleepMillis(100)

        val goawayPayload = java.nio.ByteBuffer.allocate(8).putInt(1).putInt(H2ErrorCode.NoError.value).array()
        writeFrame(out, FrameGoAway, 0, 0, goawayPayload)
        out.flush()

        val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
        var eof = false
        while !eof && frames.length < 64 do {
          try frames += readFrame(in)
          catch { case _: EOFException | _: java.io.IOException => eof = true }
        }
        assert(eof, s"server must close after peer GOAWAY; frames: ${describe(frames.toList)}")
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
          s"server must not send RST_STREAM in response to peer GOAWAY; frames: ${describe(frames.toList)}"
        )
        val serverGoaways = frames.filter(_.frameType == FrameGoAway).toList
        assert(serverGoaways.nonEmpty, s"server must answer with GOAWAY; frames: ${describe(frames.toList)}")
        assert(
          serverGoaways.forall(_.goAwayErrorCode.contains(H2ErrorCode.NoError.value)),
          s"server GOAWAY must use NO_ERROR; frames: ${describe(frames.toList)}"
        )
        assertEquals(pulls.get.assertSuccess, 1, "GOAWAY must stop further pulls")
      }
    }
  }

  test("concurrent streaming responses interleave with intact payloads and parseable frames") {
    val expectedA = "A" * 24576
    val expectedB = "B" * 24576
    val expectedC = "C" * 24576

    def chunked(text: String): Body = {
      def bytes(part: String): Chunk = Chunk(Bytes.fromString(part, Charset.UTF8))
      Body.Stream(
        Eru.succeed(
          ChunkStream.fromChunks(
            bytes(text.substring(0, 8192)),
            bytes(text.substring(8192, 16384)),
            bytes(text.substring(16384))
          )
        ),
        Some(text.length.toLong)
      )
    }

    val handler: RequestHandler = req =>
      Eru.succeed(
        Response.ok(
          req.uri.path match {
            case "/a" => chunked(expectedA)
            case "/b" => chunked(expectedB)
            case _ => chunked(expectedC)
          }
        )
      )

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/a")
        sendRequest(out, 3, address, path = "/b")
        sendRequest(out, 5, address, path = "/c")
        out.flush()
        val frames = readFramesForStreams(in, out, Set(1, 3, 5), maxFrames = 512, replenishWindows = true)
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"no stream or connection error expected; frames: ${describe(frames)}"
        )
        List((1, expectedA), (3, expectedB), (5, expectedC)).foreach { case (streamId, expected) =>
          val headers = frames.find(f => f.streamId == streamId && f.frameType == FrameHeaders).get
          assertEquals(decodeHeaders(headers).collectFirst { case (":status", v) => v }, Some("200"))
          assertEquals(dataText(frames, streamId), expected, s"stream $streamId payload was corrupted")
          val dataFrames = frames.filter(f => f.streamId == streamId && f.frameType == FrameData)
          assert(dataFrames.lastOption.exists(_.isEndStream), s"stream $streamId must end with END_STREAM")
        }
      }
    }
  }

  test("graceful shutdown with an active pull-blocked streaming response is bounded and runs the finalizer") {
    val pulls = Ref.make(0).assertSuccess
    val pullStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val finalizerRan = Promise.make[Nothing, Unit](using runtime).assertSuccess

    val blockedPull: Eru[Nothing, ChunkStream] =
      pulls
        .update(_ + 1)
        .flatMap(_ => signal(pullStarted))
        .flatMap(_ => gate.await.eru)
        .ensure(signal(finalizerRan))
        .flatMap(_ => Eru.succeed(ChunkStream.fromString("never")))

    val handler: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(ChunkStream.eval(blockedPull)), None)))

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(2.seconds))
    try {
      val client = new Socket(handle.address.host, handle.address.port)
      try {
        trustAllSocketFactory.createSocket(client, handle.address.host, handle.address.port, true) match {
          case tls: SSLSocket =>
            val params = tls.getSSLParameters
            params.setApplicationProtocols(Array("h2"))
            tls.setSSLParameters(params)
            tls.setSoTimeout(5000)
            tls.startHandshake()
            val out = tls.getOutputStream
            out.write(ClientPreface)
            writeFrame(out, FrameSettings, 0, 0, settingsPayload(Nil))
            sendRequest(out, 1, handle.address, path = "/stream")
            out.flush()

            await(pullStarted.await.eru)
            val started = System.nanoTime()
            handle.shutdown()
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000L

            await(finalizerRan.await.eru, Duration.ofMillis(100))
            assertEquals(pulls.get.assertSuccess, 1, "no additional pull may run after shutdown")
            assert(elapsedMillis < 2500L, s"shutdown took ${elapsedMillis}ms, expected within timeout slack")
          case other =>
            fail(s"expected an SSLSocket, got: ${other.getClass.getName}")
        }
      } finally Try(client.close()): Unit
    } finally Try(java.nio.file.Files.deleteIfExists(handle.keystorePath)): Unit
  }

  test("graceful shutdown with a zero-window parked streaming writer is bounded and stops pulls") {
    val pulls = Ref.make(0).assertSuccess
    val pullStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val stream = ChunkStream.eval(
      pulls
        .update(_ + 1)
        .flatMap(_ => signal(pullStarted))
        .map(_ =>
          ChunkStream.fromString("first") ++ ChunkStream.eval(
            pulls.update(_ + 1).map(_ => ChunkStream.fromString("second"))
          )
        )
    )
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(stream), None)))

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(1.second))
    try {
      val client = new Socket(handle.address.host, handle.address.port)
      try {
        trustAllSocketFactory.createSocket(client, handle.address.host, handle.address.port, true) match {
          case tls: SSLSocket =>
            val params = tls.getSSLParameters
            params.setApplicationProtocols(Array("h2"))
            tls.setSSLParameters(params)
            tls.setSoTimeout(5000)
            tls.startHandshake()
            val out = tls.getOutputStream
            out.write(ClientPreface)
            writeFrame(out, FrameSettings, 0, 0, settingsPayload(List((4, 0))))
            sendRequest(out, 1, handle.address, path = "/stream")
            out.flush()
            val in = new DataInputStream(tls.getInputStream)
            val headers = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameHeaders)
            assertEquals(stream1Status(headers), Some("200"), s"frames: ${describe(headers)}")
            await(pullStarted.await.eru)
            sleepMillis(100)
            assertEquals(pulls.get.assertSuccess, 1, "server must be parked on the zero window after one pull")

            val started = System.nanoTime()
            handle.shutdown()
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
            assertEquals(pulls.get.assertSuccess, 1, "shutdown must not pull further chunks")
            assert(elapsedMillis < 2000L, s"shutdown took ${elapsedMillis}ms, expected bounded shutdown")
          case other =>
            fail(s"expected an SSLSocket, got: ${other.getClass.getName}")
        }
      } finally Try(client.close()): Unit
    } finally Try(java.nio.file.Files.deleteIfExists(handle.keystorePath)): Unit
  }

  test(
    "client RST_STREAM after DATA while a trailer producer is pending writes no trailer block and runs the finalizer"
  ) {
    val trailerStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val finalizerRan = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val trailers =
      signal(trailerStarted)
        .flatMap(_ => gate.await.eru)
        .ensure(signal(finalizerRan))
        .map(_ => List("x-trailer" -> "value"))
    val handler: RequestHandler = req =>
      if req.uri.path == "/trailers" then
        Eru.succeed(
          Response.ok(
            Body.StreamWithTrailers(Eru.succeed(ChunkStream.fromString("body")), None, None, trailers)
          )
        )
      else Eru.succeed(Response.ok(Body.text("ok")))

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/trailers")
        out.flush()
        val initial = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameData && f.payload.nonEmpty)
        assertEquals(stream1Status(initial), Some("200"), s"frames: ${describe(initial)}")
        await(trailerStarted.await.eru)
        writeFrame(out, FrameRstStream, 0, 1, java.nio.ByteBuffer.allocate(4).putInt(H2ErrorCode.Cancel.value).array())
        out.flush()
        sleepMillis(150)
        gate.succeed(()).eru.assertSuccess
        await(finalizerRan.await.eru)

        sendRequest(out, 3, address, path = "/fixed")
        out.flush()
        val rest = readFramesForStreams(in, out, Set(3))
        val all = initial ++ rest
        assertEquals(
          headersFramesForStream(all, 1).length,
          1,
          s"no trailer HEADERS after RST; frames: ${describe(all)}"
        )
        assert(
          !all.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
          s"server must not answer peer RST with RST_STREAM; frames: ${describe(all)}"
        )
        assertEquals(
          rest
            .find(f => f.streamId == 3 && f.frameType == FrameHeaders)
            .map(f => decodeHeaders(f).collectFirst { case (":status", v) => v }),
          Some(Some("200")),
          s"frames: ${describe(rest)}"
        )
        assertEquals(dataText(rest, 3), "ok")
      }
    }
  }

  test(
    "peer GOAWAY after DATA while a trailer producer is pending closes without a trailer block and runs the finalizer"
  ) {
    val trailerStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val finalizerRan = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val trailers =
      signal(trailerStarted)
        .flatMap(_ => gate.await.eru)
        .ensure(signal(finalizerRan))
        .map(_ => List("x-trailer" -> "value"))
    val handler: RequestHandler = _ =>
      Eru.succeed(
        Response.ok(Body.StreamWithTrailers(Eru.succeed(ChunkStream.fromString("body")), None, None, trailers))
      )

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/trailers")
        out.flush()
        val initial = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameData && f.payload.nonEmpty)
        assertEquals(stream1Status(initial), Some("200"), s"frames: ${describe(initial)}")
        await(trailerStarted.await.eru)

        val goawayPayload = java.nio.ByteBuffer.allocate(8).putInt(1).putInt(H2ErrorCode.NoError.value).array()
        writeFrame(out, FrameGoAway, 0, 0, goawayPayload)
        out.flush()
        sleepMillis(150)
        gate.succeed(()).eru.assertSuccess
        await(finalizerRan.await.eru)

        val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
        var eof = false
        while !eof && frames.length < 64 do {
          try frames += readFrame(in)
          catch { case _: EOFException | _: java.io.IOException => eof = true }
        }
        val all = initial ++ frames.toList
        assert(eof, s"server must close after peer GOAWAY; frames: ${describe(all)}")
        assertEquals(
          headersFramesForStream(all, 1).length,
          1,
          s"no trailer HEADERS after GOAWAY; frames: ${describe(all)}"
        )
        assert(
          !all.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
          s"server must not send RST_STREAM on GOAWAY; frames: ${describe(all)}"
        )
      }
    }
  }

  test("concurrent streaming responses with trailers keep trailer blocks parseable and ordered after DATA") {
    val expectedA = "A" * 20000
    val expectedB = "B" * 20000
    val expectedC = "C" * 20000

    val handler: RequestHandler = req =>
      Eru.succeed(
        Response.ok(
          Body.StreamWithTrailers(
            Eru.succeed(ChunkStream.fromString(req.uri.path match {
              case "/a" => expectedA
              case "/b" => expectedB
              case _ => expectedC
            })),
            None,
            None,
            Eru.succeed(List(s"x-path-${req.uri.path.stripPrefix("/")}" -> req.uri.path))
          )
        )
      )

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/a")
        sendRequest(out, 3, address, path = "/b")
        sendRequest(out, 5, address, path = "/c")
        out.flush()
        val frames = readFramesForStreams(in, out, Set(1, 3, 5), maxFrames = 1024, replenishWindows = true)
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"no stream or connection error expected; frames: ${describe(frames)}"
        )
        List((1, expectedA, "/a"), (3, expectedB, "/b"), (5, expectedC, "/c")).foreach {
          case (streamId, expected, path) =>
            val headers = headersFramesForStream(frames, streamId)
            assertEquals(headers.length, 2, s"stream $streamId must have initial and trailer HEADERS")
            assert(!headers.head.isEndStream, s"stream $streamId initial HEADERS must not end")
            assert(headers(1).isEndStream, s"stream $streamId trailer HEADERS must end")
            assertEquals(dataText(frames, streamId), expected, s"stream $streamId payload corrupted")
            assertEquals(
              trailerFields(frames, streamId),
              List(s"x-path-${path.stripPrefix("/")}" -> path)
            )
            assert(
              frames.indexOf(headers(1)) > frames.lastIndexWhere(f =>
                f.streamId == streamId && f.frameType == FrameData
              ),
              s"stream $streamId trailer must follow its DATA"
            )
        }
      }
    }
  }

  test("graceful shutdown with a blocked trailer producer is bounded and runs the finalizer") {
    val trailerStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val finalizerRan = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val trailers =
      signal(trailerStarted)
        .flatMap(_ => gate.await.eru)
        .ensure(signal(finalizerRan))
        .map(_ => List("x-trailer" -> "value"))
    val handler: RequestHandler = _ =>
      Eru.succeed(
        Response.ok(Body.StreamWithTrailers(Eru.succeed(ChunkStream.fromString("body")), None, None, trailers))
      )

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(2.seconds))
    try {
      val client = new Socket(handle.address.host, handle.address.port)
      try {
        trustAllSocketFactory.createSocket(client, handle.address.host, handle.address.port, true) match {
          case tls: SSLSocket =>
            val params = tls.getSSLParameters
            params.setApplicationProtocols(Array("h2"))
            tls.setSSLParameters(params)
            tls.setSoTimeout(5000)
            tls.startHandshake()
            val out = tls.getOutputStream
            out.write(ClientPreface)
            writeFrame(out, FrameSettings, 0, 0, settingsPayload(Nil))
            sendRequest(out, 1, handle.address, path = "/trailers")
            out.flush()
            val in = new DataInputStream(tls.getInputStream)
            val initial = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameData && f.payload.nonEmpty)
            assertEquals(stream1Status(initial), Some("200"), s"frames: ${describe(initial)}")
            await(trailerStarted.await.eru)

            val started = System.nanoTime()
            handle.shutdown()
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
            await(finalizerRan.await.eru, Duration.ofMillis(100))
            assert(elapsedMillis < 2500L, s"shutdown took ${elapsedMillis}ms, expected within timeout slack")
          case other => fail(s"expected an SSLSocket, got: ${other.getClass.getName}")
        }
      } finally Try(client.close()): Unit
    } finally Try(java.nio.file.Files.deleteIfExists(handle.keystorePath)): Unit
  }

  test("no cleartext h2c path exists: a plaintext h2 preface is answered as HTTP/1.1, not h2 frames") {
    val cfg = HttpServerConfig.localhost.withPort(0).copy(acceptorThreads = 1)
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.text("ok")))
    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val socket = new Socket(address.host, address.port)
            try {
              socket.setSoTimeout(3000)
              val out = socket.getOutputStream
              out.write(ClientPreface)
              out.write(writeFrameBytes(FrameSettings, 0, 0, Array.emptyByteArray))
              out.flush()
              val in = socket.getInputStream
              val buffer = new Array[Byte](512)
              val read = in.read(buffer)
              val responseText = new String(buffer, 0, math.max(0, read), "ISO-8859-1")
              assert(
                responseText.startsWith("HTTP/1.1 "),
                s"plaintext h2 preface must receive an HTTP/1.1 response, not h2; got: $responseText"
              )
              assert(
                !responseText.startsWith("HTTP/2") && !responseText.startsWith("PRI *"),
                s"no h2 frame response expected; got: $responseText"
              )
            } finally Try(socket.close()): Unit
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  private def writeFrameBytes(frameType: Int, flags: Int, streamId: Int, payload: Array[Byte]): Array[Byte] = {
    val header = new Array[Byte](9)
    header(0) = ((payload.length >>> 16) & 0xff).toByte
    header(1) = ((payload.length >>> 8) & 0xff).toByte
    header(2) = (payload.length & 0xff).toByte
    header(3) = frameType.toByte
    header(4) = flags.toByte
    header(5) = ((streamId >>> 24) & 0x7f).toByte
    header(6) = ((streamId >>> 16) & 0xff).toByte
    header(7) = ((streamId >>> 8) & 0xff).toByte
    header(8) = (streamId & 0xff).toByte
    header ++ payload
  }
}
