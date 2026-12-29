package org.ardaproject.eru.http.server

import munit.FunSuite

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.H2ErrorCode
import org.ardaproject.eru.http.server.H2StreamingTestSupport.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** Non-hostile integration tests for pull-driven HTTP/2 request-body streaming and full duplex.
  *
  * Covers incremental delivery and handler-driven pull, receive-window replenishment on pull only,
  * declared Content-Length metadata and mismatch rejection, early responses with
  * RST_STREAM(NO_ERROR) and credit return, clean body consumption and connection reuse, client
  * RST_STREAM cleanup with finalizers, interleaved concurrent request streams, validated request
  * trailers, and a streaming response while request DATA is still arriving.
  */
class H2RequestStreamingSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(30, java.util.concurrent.TimeUnit.SECONDS)

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private def await(promise: Promise[Nothing, Unit]): Unit =
    promise.await.eru.timeout(Duration.ofSeconds(5)).assertSuccess

  private def streamBody(req: Request[Body]): Body.Stream = req.body match {
    case s: Body.Stream => s
    case other => fail(s"expected Body.Stream request body, got ${other.getClass.getSimpleName}")
  }

  private def collectBody(stream: Body.Stream): Eru[HttpError, String] = stream.asString()

  private def echoResponse(req: Request[Body]): Eru[HttpError, Response[Body]] = req.body match {
    case s: Body.Stream =>
      collectBody(s).map(text => Response.ok(Body.Text(text)))
    case _ =>
      Eru.succeed(Response.ok(Body.Text("no-stream")))
  }

  private def statusOf(frames: List[RawFrame], streamId: Int): Option[String] =
    frames
      .find(f => f.streamId == streamId && f.frameType == FrameHeaders)
      .map(decodeHeaders)
      .flatMap(_.collectFirst { case (":status", value) => value })

  test("incremental request upload delivers the first chunk before the client sends the next") {
    val firstChunk = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val firstText = new AtomicReference[String]("")
    val handler: RequestHandler = req =>
      streamBody(req).chunks.flatMap { stream =>
        def loop(current: ChunkStream, acc: StringBuilder, first: Boolean): Eru[HttpError, String] =
          current.pull.flatMap {
            case None => Eru.succeed(acc.toString)
            case Some((chunk, rest)) =>
              val text = chunk.asString(Charset.UTF8)
              val mark =
                if first then
                  Eru.effectTotal { firstText.set(text): Unit }.flatMap(_ => firstChunk.succeed(()).eru.map(_ => ()))
                else Eru.unit
              mark.flatMap(_ => loop(rest, acc.append(text), first = false))
          }
        loop(stream, new StringBuilder, first = true).map(text => Response.ok(Body.Text(text)))
      }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/upload", endStream = false)
        writeFrame(out, FrameData, 0, 1, "hello".getBytes(UTF_8))
        out.flush()

        await(firstChunk)
        assertEquals(firstText.get(), "hello", "handler must receive the first chunk before the next is sent")

        writeFrame(out, FrameData, FlagEndStream, 1, " world".getBytes(UTF_8))
        out.flush()

        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "hello world")
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"clean streaming request must not reset or go away; frames: ${describe(frames)}"
        )
      }
    }
  }

  test("receive windows replenish only when the handler pulls, and a PONG overtakes the queued DATA") {
    val releasePull = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val firstPulled = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val handler: RequestHandler = req =>
      streamBody(req).chunks.flatMap { stream =>
        releasePull.await.eru.flatMap(_ => stream.pull).flatMap {
          case Some((chunk, rest)) =>
            firstPulled.succeed(()).eru.flatMap { _ =>
              rest.pull.map {
                case None => Response.ok(Body.Text(chunk.asString(Charset.UTF8)))
                case Some((_, _)) => Response.ok(Body.Text("unexpected-second-chunk"))
              }
            }
          case None => Eru.succeed(Response.ok(Body.Text("empty")))
        }
      }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/gate", endStream = false)
        writeFrame(out, FrameData, 0, 1, "abc".getBytes(UTF_8))
        writeFrame(out, FramePing, 0, 0, Array[Byte](1, 2, 3, 4, 5, 6, 7, 8))
        out.flush()

        val beforePull = readFramesUntil(in)(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
        assert(beforePull.exists(f => f.frameType == FramePing && (f.flags & FlagAck) != 0), describe(beforePull))
        assert(
          !beforePull.exists(_.frameType == FrameWindowUpdate),
          s"DATA receipt must not replenish receive windows before a handler pull; frames: ${describe(beforePull)}"
        )

        releasePull.succeed(()).eru.assertSuccess
        await(firstPulled)

        val afterPull =
          readFramesUntil(in, maxFrames = 64)(f => f.frameType == FrameWindowUpdate && f.streamId == 1) ++ Nil
        val updates = afterPull.filter(_.frameType == FrameWindowUpdate)
        assert(
          updates.exists(f => f.streamId == 1 && ByteBuffer.wrap(f.payload).getInt == 3),
          s"stream WINDOW_UPDATE 3 expected on pull; frames: ${describe(afterPull)}"
        )
        assert(
          updates.exists(f => f.streamId == 0 && ByteBuffer.wrap(f.payload).getInt == 3),
          s"connection WINDOW_UPDATE 3 expected on pull; frames: ${describe(afterPull)}"
        )

        writeFrame(out, FrameData, FlagEndStream, 1, Array.emptyByteArray)
        out.flush()
        val rest = readFramesForStreams(in, out, Set(1))
        val all = afterPull ++ rest
        assertEquals(statusOf(all, 1), Some("200"), s"frames: ${describe(all)}")
        assertEquals(dataText(all, 1), "abc")
      }
    }
  }

  test("declared Content-Length is carried on Body.Stream and a mismatch rejects with RST_STREAM(PROTOCOL_ERROR)") {
    val observedLength = new AtomicReference[Option[Long]](None)
    val validHandler: RequestHandler = req =>
      Eru.effectTotal { observedLength.set(streamBody(req).contentLength): Unit }
        .flatMap(_ => echoResponse(req))

    withTlsH2Server(validHandler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(
          out,
          1,
          address,
          method = "POST",
          path = "/sized",
          endStream = false,
          extra = List("content-length" -> "5")
        )
        writeFrame(out, FrameData, 0, 1, "he".getBytes(UTF_8))
        writeFrame(out, FrameData, FlagEndStream, 1, "llo".getBytes(UTF_8))
        out.flush()

        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "hello")
        assertEquals(observedLength.get(), Some(5L), "Body.Stream.contentLength must carry the declared length")
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"clean sized body must not reset or go away; frames: ${describe(frames)}"
        )
      }
    }

    val failure = new AtomicReference[Option[HttpError]](None)
    val mismatchDone = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val mismatchHandler: RequestHandler = req =>
      streamBody(req).chunks.flatMap { stream =>
        def loop(current: ChunkStream): Eru[HttpError, Response[Body]] =
          current.pull.attempt.flatMap {
            case Result.Success(None) => Eru.succeed(Response.ok(Body.Empty))
            case Result.Success(Some((_, rest))) => loop(rest)
            case Result.Failure(error) =>
              Eru.effectTotal { failure.set(Some(error)): Unit }
                .flatMap(_ => mismatchDone.succeed(()).eru.map(_ => Response.ok(Body.Empty)))
          }
        loop(stream)
      }

    withTlsH2Server(mismatchHandler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(
          out,
          1,
          address,
          method = "POST",
          path = "/mismatch",
          endStream = false,
          extra = List("content-length" -> "5")
        )
        writeFrame(out, FrameData, FlagEndStream, 1, "abc".getBytes(UTF_8))
        out.flush()

        val frames = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameRstStream)
        val rst = frames.find(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assert(rst.isDefined, s"expected RST_STREAM for Content-Length mismatch; frames: ${describe(frames)}")
        assertEquals(ByteBuffer.wrap(rst.get.payload).getInt, H2ErrorCode.ProtocolError.value)
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameHeaders),
          s"mismatched body must not receive response HEADERS; frames: ${describe(frames)}"
        )
        await(mismatchDone)
        failure.get().foreach {
          case e: HttpError.ProtocolError =>
            assert(e.message.contains("Content-Length mismatch: expected 5, received 3"), e.message)
          case other => fail(s"expected HttpError.ProtocolError for mismatch, got $other")
        }
        assert(failure.get().isDefined, "handler body stream must observe the Content-Length mismatch failure")
      }
    }
  }

  test(
    "early response completes then sends RST_STREAM(NO_ERROR), discards queued DATA with connection credit, and reuses the connection"
  ) {
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val handler: RequestHandler = req =>
      if req.uri.path == "/early" then gate.await.eru.map(_ => Response.ok(Body.Text("early")))
      else Eru.succeed(Response.ok(Body.Text("second")))

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/early", endStream = false)
        writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
        writeFrame(out, FramePing, 0, 0, Array[Byte](9, 8, 7, 6, 5, 4, 3, 2))
        out.flush()
        val pong = readFramesUntil(in)(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
        assert(pong.exists(f => f.frameType == FramePing && (f.flags & FlagAck) != 0), describe(pong))

        gate.succeed(()).eru.assertSuccess
        val beforeCredit = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameRstStream)
        val creditFrame = readFrame(in)
        val stream1Frames = beforeCredit :+ creditFrame
        assertEquals(statusOf(stream1Frames, 1), Some("200"), s"frames: ${describe(stream1Frames)}")
        assertEquals(dataText(stream1Frames, 1), "early", s"frames: ${describe(stream1Frames)}")
        val rst = stream1Frames.find(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assert(rst.isDefined, s"expected RST_STREAM(NO_ERROR); frames: ${describe(stream1Frames)}")
        assertEquals(ByteBuffer.wrap(rst.get.payload).getInt, H2ErrorCode.NoError.value)
        assert(
          !stream1Frames.exists(f => f.streamId == 1 && f.frameType == FrameWindowUpdate),
          s"discarded request DATA must not send a stream WINDOW_UPDATE; frames: ${describe(stream1Frames)}"
        )
        val connCredit = stream1Frames
          .filter(f => f.frameType == FrameWindowUpdate && f.streamId == 0)
          .map(f => ByteBuffer.wrap(f.payload).getInt)
          .sum
        assertEquals(
          connCredit,
          4,
          s"discarded request DATA must return connection credit; frames: ${describe(stream1Frames)}"
        )
        assert(
          !stream1Frames.exists(_.frameType == FrameGoAway),
          s"early response must not tear down the connection; frames: ${describe(stream1Frames)}"
        )

        sendRequest(out, 3, address, path = "/second")
        out.flush()
        val rest = readFramesForStreams(in, out, Set(3))
        val all = stream1Frames ++ rest
        assert(
          !all.exists(f => f.streamId == 1 && f.frameType == FrameRstStream && f != rst.get),
          s"exactly one RST_STREAM(NO_ERROR) expected; frames: ${describe(all)}"
        )
        assertEquals(statusOf(rest, 3), Some("200"), s"frames: ${describe(rest)}")
        assertEquals(dataText(rest, 3), "second")
      }
    }
  }

  test("consuming the full request body to clean None sends no RST and keeps the connection reusable") {
    val handler: RequestHandler = req => echoResponse(req)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/echo", endStream = false)
        writeFrame(out, FrameData, 0, 1, "abc".getBytes(UTF_8))
        writeFrame(out, FrameData, FlagEndStream, 1, "def".getBytes(UTF_8))
        out.flush()
        val first = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(first, 1), Some("200"), s"frames: ${describe(first)}")
        assertEquals(dataText(first, 1), "abcdef")
        assert(
          !first.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"cleanly consumed request must not RST or GOAWAY; frames: ${describe(first)}"
        )

        sendRequest(out, 3, address, method = "POST", path = "/echo", endStream = false)
        writeFrame(out, FrameData, FlagEndStream, 3, "next".getBytes(UTF_8))
        out.flush()
        val second = readFramesForStreams(in, out, Set(3))
        assertEquals(statusOf(second, 3), Some("200"), s"frames: ${describe(second)}")
        assertEquals(dataText(second, 3), "next")
        assert(
          !second.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"second clean request must not RST or GOAWAY; frames: ${describe(second)}"
        )
      }
    }
  }

  test(
    "client RST_STREAM during an active request stream stops pulls, runs the finalizer, sends no RST reply, and serves another stream"
  ) {
    val firstConsumed = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val handlerDone = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val finalizerRan = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val failure = new AtomicReference[Option[HttpError]](None)

    val handler: RequestHandler = req =>
      if req.uri.path == "/reset" then
        streamBody(req).chunks.flatMap { stream =>
          def loop(current: ChunkStream, first: Boolean): Eru[HttpError, Response[Body]] =
            current.pull.attempt.flatMap {
              case Result.Success(None) => Eru.succeed(Response.ok(Body.Empty))
              case Result.Success(Some((_, rest))) =>
                val mark = if first then firstConsumed.succeed(()).eru.map(_ => ()) else Eru.unit
                mark.flatMap(_ => loop(rest, first = false))
              case Result.Failure(error) =>
                Eru.effectTotal { failure.set(Some(error)): Unit }
                  .flatMap(_ => handlerDone.succeed(()).eru.map(_ => Response.ok(Body.Empty)))
            }
          loop(stream, first = true)
        }
          .ensure(finalizerRan.succeed(()).eru.map(_ => ()))
      else Eru.succeed(Response.ok(Body.Text("other")))

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/reset", endStream = false)
        writeFrame(out, FrameData, 0, 1, "partial".getBytes(UTF_8))
        out.flush()
        await(firstConsumed)

        writeFrame(
          out,
          FrameRstStream,
          0,
          1,
          ByteBuffer.allocate(4).putInt(H2ErrorCode.Cancel.value).array()
        )
        writeFrame(out, FramePing, 0, 0, Array[Byte](4, 4, 4, 4, 4, 4, 4, 4))
        out.flush()

        await(handlerDone)
        await(finalizerRan)
        failure.get().foreach {
          case e: HttpError.ProtocolError =>
            assert(e.message.toLowerCase.contains("cancel") || e.message.contains("reset"), e.message)
          case other => fail(s"expected typed cancellation/stream error, got $other")
        }
        assert(failure.get().isDefined, "client RST must fail the active request body pull")

        val afterReset = readFramesUntil(in)(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
        assert(
          !afterReset.exists(f =>
            f.streamId == 1 && (f.frameType == FrameRstStream || f.frameType == FrameData || f.frameType == FrameHeaders)
          ),
          s"server must not reply to client RST or emit frames on the reset stream; frames: ${describe(afterReset)}"
        )

        sendRequest(out, 3, address, path = "/other")
        out.flush()
        val rest = readFramesForStreams(in, out, Set(3))
        assertEquals(statusOf(rest, 3), Some("200"), s"frames: ${describe(rest)}")
        assertEquals(dataText(rest, 3), "other")
      }
    }
  }

  test("interleaved concurrent request streams deliver each payload to its parallel handler") {
    val handler: RequestHandler = req => echoResponse(req)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/a", endStream = false)
        sendRequest(out, 3, address, method = "POST", path = "/b", endStream = false)
        writeFrame(out, FrameData, 0, 1, "aa".getBytes(UTF_8))
        writeFrame(out, FrameData, 0, 3, "bb".getBytes(UTF_8))
        writeFrame(out, FrameData, FlagEndStream, 1, "AA".getBytes(UTF_8))
        writeFrame(out, FrameData, FlagEndStream, 3, "BB".getBytes(UTF_8))
        out.flush()

        val frames = readFramesForStreams(in, out, Set(1, 3), maxFrames = 256, replenishWindows = true)
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(statusOf(frames, 3), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "aaAA", s"stream 1 payload mismatch; frames: ${describe(frames)}")
        assertEquals(dataText(frames, 3), "bbBB", s"stream 3 payload mismatch; frames: ${describe(frames)}")
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"interleaved clean streams must not reset or go away; frames: ${describe(frames)}"
        )
      }
    }
  }

  test(
    "valid request trailers end the body cleanly and invalid trailers reject with RST_STREAM(PROTOCOL_ERROR) and body failure"
  ) {
    val handler: RequestHandler = req => echoResponse(req)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/trailers", endStream = false)
        writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
        writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, 1, literalHeader("x-trailer", "value"))
        out.flush()

        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "body")
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"valid request trailers must end cleanly; frames: ${describe(frames)}"
        )
      }
    }

    val failure = new AtomicReference[Option[HttpError]](None)
    val invalidDone = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val invalidHandler: RequestHandler = req =>
      streamBody(req).chunks.flatMap { stream =>
        def loop(current: ChunkStream): Eru[HttpError, Response[Body]] =
          current.pull.attempt.flatMap {
            case Result.Success(None) => Eru.succeed(Response.ok(Body.Empty))
            case Result.Success(Some((_, rest))) => loop(rest)
            case Result.Failure(error) =>
              Eru.effectTotal { failure.set(Some(error)): Unit }
                .flatMap(_ => invalidDone.succeed(()).eru.map(_ => Response.ok(Body.Empty)))
          }
        loop(stream)
      }

    withTlsH2Server(invalidHandler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/bad-trailers", endStream = false)
        writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
        writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, 1, literalHeader("content-length", "5"))
        out.flush()

        val frames = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameRstStream)
        val rst = frames.find(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assert(rst.isDefined, s"expected RST_STREAM(PROTOCOL_ERROR) for forbidden trailer; frames: ${describe(frames)}")
        assertEquals(ByteBuffer.wrap(rst.get.payload).getInt, H2ErrorCode.ProtocolError.value)
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameHeaders),
          s"invalid trailers must not deliver a response; frames: ${describe(frames)}"
        )
        await(invalidDone)
        failure.get().foreach {
          case e: HttpError.ProtocolError =>
            assert(e.message.contains("forbidden in the trailer section"), e.message)
          case other => fail(s"expected HttpError.ProtocolError for invalid trailers, got $other")
        }
        assert(failure.get().isDefined, "invalid trailers must fail the request body stream")
      }
    }
  }

  test("declared Content-Length over maxRequestSize is rejected before handler dispatch and before DATA") {
    val calls = new AtomicInteger(0)
    val handler: RequestHandler = req =>
      Eru.effectTotal { calls.incrementAndGet(): Unit }
        .flatMap(_ => echoResponse(req))

    withTlsH2Server(handler, _.withMaxRequestSize(8)) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(
          out,
          1,
          address,
          method = "POST",
          path = "/over",
          endStream = false,
          extra = List("content-length" -> "9")
        )
        out.flush()

        val frames = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameRstStream)
        val rst = frames.find(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assert(rst.isDefined, s"expected RST_STREAM(ENHANCE_YOUR_CALM); frames: ${describe(frames)}")
        assertEquals(ByteBuffer.wrap(rst.get.payload).getInt, H2ErrorCode.EnhanceYourCalm.value)
        assertEquals(calls.get(), 0, "handler must not run for a declared over-cap body")
        assert(
          !frames.exists(_.frameType == FrameWindowUpdate),
          s"declared over-cap rejection must not credit a DATA frame; frames: ${describe(frames)}"
        )
      }
    }
  }

  test("full-duplex streaming response echoes request DATA while the request body is still open") {
    val handler: RequestHandler = req =>
      streamBody(req).chunks.map { requestStream =>
        def step(current: ChunkStream): ChunkStream =
          ChunkStream.eval(
            current.pull.attempt.map {
              case Result.Success(None) => ChunkStream.Empty
              case Result.Success(Some((chunk, rest))) =>
                ChunkStream.single(chunk) ++ step(rest)
              case Result.Failure(error) => ChunkStream.fail(error)
            }
          )
        Response.ok(Body.Stream(Eru.succeed(step(requestStream)), None))
      }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/echo-stream", endStream = false)
        out.flush()
        val headerFrames = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameHeaders)
        assertEquals(statusOf(headerFrames, 1), Some("200"), s"frames: ${describe(headerFrames)}")
        assert(
          !headerFrames.find(f => f.streamId == 1 && f.frameType == FrameHeaders).get.isEndStream,
          s"streaming response HEADERS must not end the stream; frames: ${describe(headerFrames)}"
        )

        writeFrame(out, FrameData, 0, 1, "hello".getBytes(UTF_8))
        out.flush()
        val first = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameData && f.payload.nonEmpty)
        val firstData = first.filter(f => f.streamId == 1 && f.frameType == FrameData)
        assertEquals(firstData.map(f => new String(f.payload, UTF_8)).mkString, "hello", s"frames: ${describe(first)}")
        assert(firstData.forall(!_.isEndStream), "echoed first chunk must not end the response")

        writeFrame(out, FrameData, FlagEndStream, 1, " world".getBytes(UTF_8))
        out.flush()
        val rest =
          readFramesUntil(in, maxFrames = 128)(f => f.streamId == 1 && f.frameType == FrameData && f.isEndStream)
        val allDataFrames = (first ++ rest).filter(f => f.streamId == 1 && f.frameType == FrameData)
        assertEquals(allDataFrames.map(f => new String(f.payload, UTF_8)).mkString, "hello world")
        val all = first ++ rest
        assert(
          !all.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"full-duplex exchange must not RST or GOAWAY; frames: ${describe(all)}"
        )
      }
    }
  }
}
