package org.ardaproject.eru.http.server

import munit.FunSuite

import java.io.{ByteArrayOutputStream, EOFException}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.{ConcurrentHashMap, TimeUnit}
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.H2ErrorCode
import org.ardaproject.eru.http.server.H2StreamingTestSupport.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** HTTP/2 server integration tests for `Request.trailers` surfacing over TLS ALPN `h2`. */
class H2RequestTrailerSurfacingSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(30, TimeUnit.SECONDS)

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private val FrameContinuation = 0x9

  private def await(promise: Promise[Nothing, Unit]): Unit =
    promise.await.eru.timeout(Duration.ofSeconds(5)).assertSuccess

  private def sleepMillis(millis: Long): Unit = {
    val _ = Eru.effect { Thread.sleep(millis); () }.attempt.unsafeRunSync()
  }

  private def render(state: InboundTrailers.State): String = state match {
    case InboundTrailers.State.Unavailable => "Unavailable"
    case InboundTrailers.State.Available(fields) =>
      "Available(" + fields.map { case (n, v) => s"$n:$v" }.mkString(",") + ")"
    case InboundTrailers.State.Failed(error) => s"Failed(${error.message})"
  }

  private def fieldsText(fields: List[(String, String)]): String =
    fields.map { case (n, v) => s"$n:$v" }.mkString(",")

  private def stateText(state: InboundTrailers.State): String = state match {
    case InboundTrailers.State.Available(fields) if fields.nonEmpty => fieldsText(fields)
    case other => render(other)
  }

  private def statusOf(frames: List[RawFrame], streamId: Int): Option[String] =
    frames
      .find(f => f.streamId == streamId && f.frameType == FrameHeaders)
      .map(decodeHeaders)
      .flatMap(_.collectFirst { case (":status", value) => value })

  private def hpackString(s: String): Array[Byte] = {
    val bytes = s.getBytes(UTF_8)
    val out = new ByteArrayOutputStream()
    if bytes.length < 127 then out.write(bytes.length)
    else {
      out.write(127)
      var rest = bytes.length - 127
      while rest >= 128 do {
        out.write((rest % 128) + 128)
        rest = rest / 128
      }
      out.write(rest)
    }
    out.write(bytes)
    out.toByteArray
  }

  private def encodeLiteralHeader(name: String, value: String): Array[Byte] =
    Array[Byte](0x00) ++ hpackString(name) ++ hpackString(value)

  private def encodeTrailerBlock(fields: List[(String, String)]): Array[Byte] =
    fields.map { case (name, value) => encodeLiteralHeader(name, value) }.foldLeft(Array.emptyByteArray)(_ ++ _)

  private def drain(stream: ChunkStream): Eru[HttpError, Unit] =
    stream.pull.flatMap {
      case None => Eru.unit
      case Some((_, rest)) => drain(rest)
    }

  private def drainToString(stream: ChunkStream, acc: StringBuilder): Eru[HttpError, String] =
    stream.pull.flatMap {
      case None => Eru.succeed(acc.toString)
      case Some((chunk, rest)) => drainToString(rest, acc.append(chunk.asString(Charset.UTF8)))
    }

  private def gatedPullHandler(
    firstPulled: Promise[Nothing, Unit],
    gate: Promise[Nothing, Unit],
    done: Promise[Nothing, Unit],
    observed: AtomicReference[String],
    received: AtomicReference[String]
  ): RequestHandler = req =>
    req.trailers.read.flatMap { before =>
      req.body match {
        case stream: Body.Stream =>
          stream.chunks.flatMap { initial =>
            initial.pull.flatMap {
              case Some((chunk, rest)) =>
                val acc = new StringBuilder(chunk.asString(Charset.UTF8))
                Eru.effectTotal { observed.set(render(before)): Unit }
                  .flatMap(_ => firstPulled.succeed(()).eru)
                  .flatMap(_ => gate.await.eru)
                  .flatMap { _ =>
                    drainToString(rest, acc).attempt.flatMap { result =>
                      req.trailers.read.flatMap { after =>
                        val outcome = result match {
                          case Result.Success(_) => "clean"
                          case Result.Failure(error) => s"failed:${error.message}"
                        }
                        Eru.effectTotal {
                          received.set(acc.toString): Unit
                          observed.set(s"${render(before)}|${render(after)}|$outcome"): Unit
                        }.flatMap(_ => done.succeed(()).eru)
                          .map(_ => Response.ok(Body.Empty))
                      }
                    }
                  }
              case None =>
                Eru.effectTotal { observed.set(s"${render(before)}|empty"): Unit }
                  .flatMap(_ => done.succeed(()).eru)
                  .map(_ => Response.ok(Body.Empty))
            }
          }
        case _ => Eru.succeed(Response.ok(Body.Empty))
      }
    }

  private def echoStateHandler: RequestHandler = req =>
    req.body match {
      case stream: Body.Stream =>
        stream
          .asString()
          .flatMap(_ =>
            req.trailers.read.map {
              case state @ InboundTrailers.State.Available(fields) if fields.isEmpty =>
                Response.ok(Body.Text(stateText(state)))
              case InboundTrailers.State.Available(fields) =>
                Response.ok(Body.Text(fieldsText(fields)))
              case other =>
                Response(StatusCode.InternalServerError, Headers.empty, Body.Text(render(other)))
            }
          )
      case _ =>
        req.trailers.read.map { state =>
          Response.ok(Body.Text(stateText(state)))
        }
    }

  test(
    "valid trailing HEADERS split across CONTINUATION frames surface fields and the connection serves another stream"
  ) {
    val handler: RequestHandler = req =>
      if req.uri.path == "/second" then Eru.succeed(Response.ok(Body.Text("second")))
      else echoStateHandler(req)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/trailers", endStream = false)
        writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
        val block = encodeTrailerBlock(List("x-a" -> "one", "x-b" -> "two"))
        val split = block.length / 2
        writeFrame(out, FrameHeaders, FlagEndStream, 1, block.take(split))
        writeFrame(out, FrameContinuation, FlagEndHeaders, 1, block.drop(split))
        out.flush()

        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "x-a:one,x-b:two")
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"clean trailer block must not reset or go away; frames: ${describe(frames)}"
        )

        sendRequest(out, 3, address, path = "/second")
        out.flush()
        val second = readFramesForStreams(in, out, Set(3))
        assertEquals(statusOf(second, 3), Some("200"), s"frames: ${describe(second)}")
        assertEquals(dataText(second, 3), "second")
        assert(
          !second.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"reused connection must stay clean; frames: ${describe(second)}"
        )
      }
    }
  }

  test(
    "reads before the pull, after the first DATA chunk, and after trailing HEADERS before the end pull stay Unavailable"
  ) {
    val firstPulled = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess

    val handler: RequestHandler = req =>
      req.body match {
        case stream: Body.Stream =>
          req.trailers.read.flatMap { before =>
            stream.chunks.flatMap { initial =>
              initial.pull.flatMap {
                case None => Eru.succeed(Response(StatusCode.InternalServerError, Headers.empty, Body.Text("empty")))
                case Some((_, rest)) =>
                  req.trailers.read.flatMap { afterFirst =>
                    Eru.effectTotal { (): Unit }
                      .flatMap(_ => firstPulled.succeed(()).eru)
                      .flatMap(_ => gate.await.eru)
                      .flatMap { _ =>
                        req.trailers.read.flatMap { beforeEnd =>
                          drain(rest).flatMap { _ =>
                            req.trailers.read.map { afterEnd =>
                              Response.ok(
                                Body.Text(
                                  s"${render(before)}|${render(afterFirst)}|${render(beforeEnd)}|${render(afterEnd)}"
                                )
                              )
                            }
                          }
                        }
                      }
                  }
              }
            }
          }
        case _ => Eru.succeed(Response(StatusCode.InternalServerError, Headers.empty, Body.Text("no stream")))
      }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/phased", endStream = false)
        writeFrame(out, FrameData, 0, 1, "first".getBytes(UTF_8))
        out.flush()
        await(firstPulled)

        writeFrame(out, FrameHeaders, FlagEndStream | FlagEndHeaders, 1, encodeLiteralHeader("x-a", "one"))
        writeFrame(out, FramePing, 0, 0, Array[Byte](1, 2, 3, 4, 5, 6, 7, 8))
        out.flush()
        val pong = readFramesUntil(in, maxFrames = 64)(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
        assert(pong.exists(f => f.frameType == FramePing && (f.flags & FlagAck) != 0), describe(pong))

        gate.succeed(()).eru.assertSuccess
        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(
          dataText(frames, 1),
          "Unavailable|Unavailable|Unavailable|Available(x-a:one)"
        )
      }
    }
  }

  test("clean DATA END_STREAM without trailers reports Available(Nil)") {
    withTlsH2Server(echoStateHandler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/clean", endStream = false)
        writeFrame(out, FrameData, FlagEndStream, 1, "body".getBytes(UTF_8))
        out.flush()
        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "Available()")
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"frames: ${describe(frames)}"
        )
      }
    }
  }

  test("request HEADERS with END_STREAM (Body.Empty) reports Available(Nil)") {
    withTlsH2Server(echoStateHandler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "GET", path = "/empty", endStream = true)
        out.flush()
        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "Available()")
      }
    }
  }

  test(
    "invalid trailing HEADERS reject with RST_STREAM(PROTOCOL_ERROR), fail the body, and expose no Available fields"
  ) {
    val cases = List(
      ("forbidden", List("content-length" -> "5"), true, "forbidden in the trailer section"),
      ("invalid-name", List("X Bad" -> "v"), true, "Invalid trailer field name"),
      ("pseudo-header", List(":path" -> "/evil"), true, "Pseudo-header in trailers"),
      ("65-fields", (1 to 65).toList.map(i => s"x-t$i" -> "v"), true, "exceeds 64 fields"),
      ("over-8-KiB", List("x-big" -> ("a" * 8160)), true, "exceeds 8192 bytes"),
      ("missing-end-stream", List("x-trailer" -> "value"), false, "Second HEADERS without END_STREAM")
    )

    val observed = new ConcurrentHashMap[String, String]()
    val done = new ConcurrentHashMap[String, Promise[Nothing, Unit]]()
    cases.zipWithIndex.foreach { case (_, index) =>
      done.put(s"/case-$index", Promise.make[Nothing, Unit](using runtime).assertSuccess)
    }

    val handler: RequestHandler = req =>
      req.trailers.read.flatMap { before =>
        val path = req.uri.path
        req.body match {
          case stream: Body.Stream =>
            stream.chunks.flatMap { initial =>
              def loop(current: ChunkStream): Eru[HttpError, Response[Body]] =
                current.pull.attempt.flatMap {
                  case Result.Success(None) =>
                    req.trailers.read.flatMap { after =>
                      Eru.effectTotal { observed.put(path, s"${render(before)}|${render(after)}"): Unit }
                        .flatMap(_ => Option(done.get(path)).fold(Eru.unit)(_.succeed(()).eru.map(_ => ())))
                        .map(_ => Response.ok(Body.Empty))
                    }
                  case Result.Success(Some((_, rest))) => loop(rest)
                  case Result.Failure(_) =>
                    req.trailers.read.flatMap { after =>
                      Eru.effectTotal { observed.put(path, s"${render(before)}|${render(after)}"): Unit }
                        .flatMap(_ => Option(done.get(path)).fold(Eru.unit)(_.succeed(()).eru.map(_ => ())))
                        .map(_ => Response.ok(Body.Empty))
                    }
                }
              loop(initial)
            }
          case _ =>
            Eru.effectTotal { observed.put(path, render(before)): Unit }
              .flatMap(_ => Option(done.get(path)).fold(Eru.unit)(_.succeed(()).eru.map(_ => ())))
              .map(_ => Response.ok(Body.Empty))
        }
      }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        var streamId = 1
        cases.zipWithIndex.foreach { case ((label, fields, endStream, expectedFragment), index) =>
          val path = s"/case-$index"
          sendRequest(out, streamId, address, method = "POST", path = path, endStream = false)
          writeFrame(out, FrameData, 0, streamId, "body".getBytes(UTF_8))
          val flags = FlagEndHeaders | (if endStream then FlagEndStream else 0)
          writeFrame(out, FrameHeaders, flags, streamId, encodeTrailerBlock(fields))
          out.flush()

          val frames =
            readFramesUntil(in, maxFrames = 256)(f => f.streamId == streamId && f.frameType == FrameRstStream)
          val rst = frames.find(f => f.streamId == streamId && f.frameType == FrameRstStream)
          assert(rst.isDefined, s"$label expected RST_STREAM(PROTOCOL_ERROR); frames: ${describe(frames)}")
          assertEquals(ByteBuffer.wrap(rst.get.payload).getInt, H2ErrorCode.ProtocolError.value, label)
          assert(
            !frames.exists(f => f.streamId == streamId && f.frameType == FrameHeaders),
            s"$label must not deliver a response; frames: ${describe(frames)}"
          )
          await(done.get(path))
          val recorded = observed.get(path)
          assertEquals(recorded.takeWhile(_ != '|'), "Unavailable", s"$label before pull")
          assert(recorded.contains("|Failed("), s"$label after failed pull: $recorded")
          assert(recorded.contains(expectedFragment), s"$label after failed pull: $recorded")
          assert(!recorded.contains("Available"), s"$label must not expose Available: $recorded")

          streamId += 2
        }

        val freshId = streamId
        sendRequest(out, freshId, address, path = "/fresh")
        out.flush()
        val fresh = readFramesForStreams(in, out, Set(freshId))
        assertEquals(statusOf(fresh, freshId), Some("200"), s"frames: ${describe(fresh)}")
        assert(
          !fresh.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"fresh stream after rejected trailers must succeed; frames: ${describe(fresh)}"
        )
      }
    }
  }

  test("malformed trailer continuation frames keep the connection-error rejection and expose no Available fields") {
    val observed = new ConcurrentHashMap[String, String]()
    val done = new ConcurrentHashMap[String, Promise[Nothing, Unit]]()
    val paths = List("/interleaved", "/wrong-stream")
    paths.foreach(path => done.put(path, Promise.make[Nothing, Unit](using runtime).assertSuccess))

    val handler: RequestHandler = req =>
      req.trailers.read.flatMap { before =>
        val path = req.uri.path
        req.body match {
          case stream: Body.Stream =>
            stream.asString().attempt.flatMap {
              case Result.Success(_) =>
                req.trailers.read.flatMap { after =>
                  Eru.effectTotal { observed.put(path, s"${render(before)}|${render(after)}"): Unit }
                    .flatMap(_ => Option(done.get(path)).fold(Eru.unit)(_.succeed(()).eru.map(_ => ())))
                    .map(_ => Response.ok(Body.Empty))
                }
              case Result.Failure(_) =>
                req.trailers.read.flatMap { after =>
                  Eru.effectTotal { observed.put(path, s"${render(before)}|${render(after)}"): Unit }
                    .flatMap(_ => Option(done.get(path)).fold(Eru.unit)(_.succeed(()).eru.map(_ => ())))
                    .map(_ => Response.ok(Body.Empty))
                }
            }
          case _ =>
            Eru.effectTotal { observed.put(path, render(before)): Unit }
              .flatMap(_ => Option(done.get(path)).fold(Eru.unit)(_.succeed(()).eru.map(_ => ())))
              .map(_ => Response.ok(Body.Empty))
        }
      }

    withTlsH2Server(handler) { address =>
      paths.foreach { path =>
        withRawH2(address) { (_, out, in) =>
          sendRequest(out, 1, address, method = "POST", path = path, endStream = false)
          writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
          val block = encodeLiteralHeader("x-trailer", "value")
          val split = block.length / 2
          writeFrame(out, FrameHeaders, FlagEndStream, 1, block.take(split))
          if path == "/interleaved" then writeFrame(out, FramePing, 0, 0, Array[Byte](7, 7, 7, 7, 7, 7, 7, 7))
          else writeFrame(out, FrameContinuation, FlagEndHeaders, 3, block.drop(split))
          if path == "/wrong-stream" then writeFrame(out, FrameContinuation, FlagEndHeaders, 1, block.drop(split))
          out.flush()

          val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
          var closed = false
          while !closed && frames.length < 128 do {
            try frames += readFrame(in)
            catch { case _: EOFException | _: java.io.IOException => closed = true }
          }
          assert(
            frames.exists(f =>
              f.frameType == FrameGoAway && f.goAwayErrorCode.contains(H2ErrorCode.ProtocolError.value)
            ),
            s"$path expected GOAWAY(PROTOCOL_ERROR); frames: ${describe(frames.toList)}"
          )
          assert(
            !frames.exists(f => f.streamId == 1 && f.frameType == FrameHeaders),
            s"$path must not deliver a response; frames: ${describe(frames.toList)}"
          )
          Try(done.get(path).await.eru.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync()): Unit
          val recorded = Option(observed.get(path)).getOrElse("Unavailable")
          assert(
            recorded == "Unavailable" || recorded.startsWith("Unavailable|Failed("),
            s"$path recorded trailer state: $recorded"
          )
          assert(!recorded.contains("Available"), s"$path must not expose Available: $recorded")
        }
      }
    }
  }

  test("peer RST_STREAM mid-body fails the pull, publishes Failed(error), and the connection serves another stream") {
    val firstConsumed = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val done = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val observed = new AtomicReference[String]("")

    val handler: RequestHandler = req =>
      req.trailers.read.flatMap { before =>
        req.body match {
          case stream: Body.Stream =>
            Eru.effectTotal { observed.set(render(before)): Unit }.flatMap { _ =>
              stream.chunks.flatMap { initial =>
                def loop(current: ChunkStream, first: Boolean): Eru[HttpError, Response[Body]] =
                  current.pull.attempt.flatMap {
                    case Result.Success(None) =>
                      req.trailers.read
                        .flatMap(after =>
                          Eru.effectTotal { observed.set(s"${render(before)}|${render(after)}"): Unit }
                            .flatMap(_ => done.succeed(()).eru)
                            .map(_ => Response.ok(Body.Empty))
                        )
                    case Result.Success(Some((_, rest))) =>
                      val mark =
                        if first then firstConsumed.succeed(()).eru.map(_ => ())
                        else Eru.unit
                      mark.flatMap(_ => loop(rest, first = false))
                    case Result.Failure(_) =>
                      req.trailers.read
                        .flatMap(after =>
                          Eru.effectTotal { observed.set(s"${render(before)}|${render(after)}"): Unit }
                            .flatMap(_ => done.succeed(()).eru)
                            .map(_ => Response.ok(Body.Empty))
                        )
                  }
                loop(initial, first = true)
              }
            }
          case _ => Eru.succeed(Response.ok(Body.Text("ok")))
        }
      }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/reset", endStream = false)
        writeFrame(out, FrameData, 0, 1, "partial".getBytes(UTF_8))
        out.flush()
        await(firstConsumed)

        writeFrame(out, FrameRstStream, 0, 1, ByteBuffer.allocate(4).putInt(H2ErrorCode.Cancel.value).array())
        writeFrame(out, FramePing, 0, 0, Array[Byte](4, 4, 4, 4, 4, 4, 4, 4))
        out.flush()

        await(done)
        val recorded = observed.get()
        assert(recorded.startsWith("Unavailable|Failed("), s"peer RST recorded state: $recorded")
        assert(
          recorded.toLowerCase.contains("cancel") || recorded.toLowerCase.contains("reset"),
          s"peer RST error should describe the reset: $recorded"
        )
        assert(!recorded.contains("Available"), s"peer RST must not expose Available: $recorded")

        val afterReset = readFramesUntil(in, maxFrames = 128)(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
        assert(
          !afterReset.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
          s"server must not reply to peer RST; frames: ${describe(afterReset)}"
        )

        sendRequest(out, 3, address, path = "/after-reset")
        out.flush()
        val rest = readFramesForStreams(in, out, Set(3))
        assertEquals(statusOf(rest, 3), Some("200"), s"frames: ${describe(rest)}")
      }
    }
  }

  test("peer GOAWAY mid-body fails the pull, publishes Failed(error), and closes the connection as today") {
    val firstConsumed = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val done = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val observed = new AtomicReference[String]("")

    val handler: RequestHandler = req =>
      req.trailers.read.flatMap { before =>
        req.body match {
          case stream: Body.Stream =>
            Eru.effectTotal { observed.set(render(before)): Unit }.flatMap { _ =>
              stream.chunks.flatMap { initial =>
                def loop(current: ChunkStream, first: Boolean): Eru[HttpError, Response[Body]] =
                  current.pull.attempt.flatMap {
                    case Result.Success(None) =>
                      req.trailers.read
                        .flatMap(after =>
                          Eru.effectTotal { observed.set(s"${render(before)}|${render(after)}"): Unit }
                            .flatMap(_ => done.succeed(()).eru)
                            .map(_ => Response.ok(Body.Empty))
                        )
                    case Result.Success(Some((_, rest))) =>
                      val mark =
                        if first then firstConsumed.succeed(()).eru.map(_ => ())
                        else Eru.unit
                      mark.flatMap(_ => loop(rest, first = false))
                    case Result.Failure(_) =>
                      req.trailers.read
                        .flatMap(after =>
                          Eru.effectTotal { observed.set(s"${render(before)}|${render(after)}"): Unit }
                            .flatMap(_ => done.succeed(()).eru)
                            .map(_ => Response.ok(Body.Empty))
                        )
                  }
                loop(initial, first = true)
              }
            }
          case _ => Eru.succeed(Response.ok(Body.Text("ok")))
        }
      }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/goaway", endStream = false)
        writeFrame(out, FrameData, 0, 1, "partial".getBytes(UTF_8))
        out.flush()
        await(firstConsumed)

        val goawayPayload = ByteBuffer.allocate(8).putInt(1).putInt(H2ErrorCode.NoError.value).array()
        writeFrame(out, FrameGoAway, 0, 0, goawayPayload)
        out.flush()

        val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
        var eof = false
        while !eof && frames.length < 128 do {
          try frames += readFrame(in)
          catch { case _: EOFException | _: java.io.IOException => eof = true }
        }
        assert(eof, s"server must close after peer GOAWAY; frames: ${describe(frames.toList)}")
        assert(
          frames.exists(f => f.frameType == FrameGoAway && f.goAwayErrorCode.contains(H2ErrorCode.NoError.value)),
          s"server GOAWAY must use NO_ERROR; frames: ${describe(frames.toList)}"
        )
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
          s"server must not send RST_STREAM on peer GOAWAY; frames: ${describe(frames.toList)}"
        )
        Try(done.await.eru.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync()): Unit
        val recorded = observed.get()
        assert(
          recorded.startsWith("Unavailable|Failed(") || recorded == "Unavailable",
          s"peer GOAWAY recorded state: $recorded"
        )
        assert(!recorded.contains("Available"), s"peer GOAWAY must not expose Available: $recorded")
      }
    }
  }

  test("early response before body consumption reads Unavailable and keeps RST_STREAM(NO_ERROR)") {
    val observed = new AtomicReference[String]("")
    val handlerRan = Promise.make[Nothing, Unit](using runtime).assertSuccess

    val handler: RequestHandler = req =>
      req.trailers.read.flatMap { state =>
        Eru.effectTotal { observed.set(render(state)): Unit }
          .flatMap(_ => handlerRan.succeed(()).eru)
          .map(_ => Response.ok(Body.Text("early")))
      }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/early", endStream = false)
        writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
        out.flush()
        await(handlerRan)
        assertEquals(observed.get(), "Unavailable")

        val frames = readFramesUntil(in, maxFrames = 128)(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "early")
        val rst = frames.find(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assert(rst.isDefined, s"expected RST_STREAM(NO_ERROR); frames: ${describe(frames)}")
        assertEquals(ByteBuffer.wrap(rst.get.payload).getInt, H2ErrorCode.NoError.value)
        assert(
          !frames.exists(_.frameType == FrameGoAway),
          s"early response must not tear down the connection; frames: ${describe(frames)}"
        )
      }
    }
  }

  test(
    "duplicate trailing HEADERS after the first END_STREAM block reject with STREAM_CLOSED and never replace fields"
  ) {
    val firstPulled = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val done = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val observed = new AtomicReference[String]("")
    val received = new AtomicReference[String]("")

    withTlsH2Server(gatedPullHandler(firstPulled, gate, done, observed, received)) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/duplicate-trailers", endStream = false)
        writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
        out.flush()
        await(firstPulled)

        writeFrame(out, FrameHeaders, FlagEndStream | FlagEndHeaders, 1, encodeLiteralHeader("x-first", "one"))
        val secondBlock = encodeLiteralHeader("x-second", "two")
        val split = secondBlock.length / 2
        writeFrame(out, FrameHeaders, FlagEndStream, 1, secondBlock.take(split))
        writeFrame(out, FrameContinuation, FlagEndHeaders, 1, secondBlock.drop(split))
        out.flush()

        val frames = readFramesUntil(in, maxFrames = 128)(f => f.streamId == 1 && f.frameType == FrameRstStream)
        val rst = frames.find(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assert(rst.isDefined, s"expected RST_STREAM(STREAM_CLOSED); frames: ${describe(frames)}")
        assertEquals(ByteBuffer.wrap(rst.get.payload).getInt, H2ErrorCode.StreamClosed.value)
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameHeaders),
          s"duplicate trailing block must not deliver a response; frames: ${describe(frames)}"
        )
        assert(
          !frames.exists(_.frameType == FrameGoAway),
          s"duplicate trailing HEADERS must not tear down the connection; frames: ${describe(frames)}"
        )

        gate.succeed(()).eru.assertSuccess
        await(done)
        val recorded = observed.get()
        assert(recorded.startsWith("Unavailable|Failed("), s"duplicate block recorded state: $recorded")
        assert(recorded.contains("Second HEADERS"), s"duplicate block error: $recorded")
        assert(!recorded.contains("Available"), s"duplicate block exposed fields: $recorded")
        assert(!recorded.contains("x-second"), s"duplicate block fields leaked: $recorded")
        assertEquals(received.get(), "body")

        sendRequest(out, 3, address, path = "/fresh-after-duplicate")
        out.flush()
        val fresh = readFramesForStreams(in, out, Set(3))
        assertEquals(statusOf(fresh, 3), Some("200"), s"fresh frames: ${describe(fresh)}")
        assert(
          !fresh.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"fresh stream after duplicate trailers must succeed; frames: ${describe(fresh)}"
        )
      }
    }
  }

  test("DATA after the first trailing END_STREAM block rejects with STREAM_CLOSED and never delivers late bytes") {
    val firstPulled = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val done = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val observed = new AtomicReference[String]("")
    val received = new AtomicReference[String]("")

    withTlsH2Server(gatedPullHandler(firstPulled, gate, done, observed, received)) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/data-after-end", endStream = false)
        writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
        out.flush()
        await(firstPulled)

        writeFrame(out, FrameHeaders, FlagEndStream | FlagEndHeaders, 1, encodeLiteralHeader("x-first", "one"))
        writeFrame(out, FrameData, 0, 1, "late".getBytes(UTF_8))
        out.flush()

        val frames = readFramesUntil(in, maxFrames = 128)(f => f.streamId == 1 && f.frameType == FrameRstStream)
        val rst = frames.find(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assert(rst.isDefined, s"expected RST_STREAM(STREAM_CLOSED); frames: ${describe(frames)}")
        assertEquals(ByteBuffer.wrap(rst.get.payload).getInt, H2ErrorCode.StreamClosed.value)
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameHeaders),
          s"late DATA must not deliver a response; frames: ${describe(frames)}"
        )
        assert(
          !frames.exists(_.frameType == FrameGoAway),
          s"late DATA must not tear down the connection; frames: ${describe(frames)}"
        )

        gate.succeed(()).eru.assertSuccess
        await(done)
        val recorded = observed.get()
        assert(recorded.startsWith("Unavailable|Failed("), s"late DATA recorded state: $recorded")
        assert(recorded.contains("DATA on closed stream"), s"late DATA error: $recorded")
        assert(!recorded.contains("Available"), s"late DATA exposed fields: $recorded")
        assertEquals(received.get(), "body")
        assert(!received.get().contains("late"), s"late DATA bytes must not be delivered: ${received.get()}")

        sendRequest(out, 3, address, path = "/fresh-after-late-data")
        out.flush()
        val fresh = readFramesForStreams(in, out, Set(3))
        assertEquals(statusOf(fresh, 3), Some("200"), s"fresh frames: ${describe(fresh)}")
        assert(
          !fresh.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"fresh stream after late DATA must succeed; frames: ${describe(fresh)}"
        )
      }
    }
  }

  test("early response followed by trailing HEADERS emits no STREAM_CLOSED or duplicate RST") {
    val handler: RequestHandler = req =>
      if req.uri.path == "/fresh-early" then Eru.succeed(Response.ok(Body.Text("fresh")))
      else Eru.succeed(Response.ok(Body.Text("early")))

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        var streamId = 1
        (1 to 3).foreach { round =>
          sendRequest(out, streamId, address, method = "POST", path = s"/early-$round", endStream = false)
          writeFrame(out, FrameData, 0, streamId, "body".getBytes(UTF_8))
          out.flush()

          val early = readFramesUntil(in, maxFrames = 64)(f => f.streamId == streamId && f.frameType == FrameRstStream)
          assertEquals(statusOf(early, streamId), Some("200"), s"round $round frames: ${describe(early)}")
          assertEquals(dataText(early, streamId), "early")
          val earlyRsts = early.filter(f => f.streamId == streamId && f.frameType == FrameRstStream)
          assertEquals(earlyRsts.length, 1, s"round $round early RST count; frames: ${describe(early)}")
          assertEquals(ByteBuffer.wrap(earlyRsts.head.payload).getInt, H2ErrorCode.NoError.value)

          val block = encodeLiteralHeader("x-late", "value")
          val split = block.length / 2
          writeFrame(out, FrameHeaders, FlagEndStream, streamId, block.take(split))
          writeFrame(out, FrameContinuation, FlagEndHeaders, streamId, block.drop(split))
          writeFrame(out, FramePing, 0, 0, Array[Byte](round.toByte, 1, 2, 3, 4, 5, 6, 7))
          out.flush()

          val tail = readFramesUntil(in, maxFrames = 128)(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
          assert(
            tail.exists(f => f.frameType == FramePing && (f.flags & FlagAck) != 0),
            s"round $round expected PING ACK; frames: ${describe(tail)}"
          )
          assert(
            !tail.exists(f => f.streamId == streamId && f.frameType == FrameRstStream),
            s"round $round late trailing HEADERS must emit no extra RST; frames: ${describe(tail)}"
          )
          assert(
            !tail.exists(_.frameType == FrameGoAway),
            s"round $round late trailing HEADERS must not tear down the connection; frames: ${describe(tail)}"
          )
          streamId += 2
        }

        sendRequest(out, streamId, address, path = "/fresh-early")
        out.flush()
        val fresh = readFramesForStreams(in, out, Set(streamId))
        assertEquals(statusOf(fresh, streamId), Some("200"), s"fresh frames: ${describe(fresh)}")
        assertEquals(dataText(fresh, streamId), "fresh")
        assert(
          !fresh.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"fresh stream after early-response trailers must succeed; frames: ${describe(fresh)}"
        )
      }
    }
  }

  test("HEAD request without a body reports Available(Nil) and the response has no DATA") {
    val observed = new AtomicReference[String]("")
    val handler: RequestHandler = req =>
      req.trailers.read.map { state =>
        observed.set(render(state)): Unit
        Response.ok(Body.Text("hello"))
      }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "HEAD", path = "/head", endStream = true)
        out.flush()
        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameData),
          s"HEAD response must not emit DATA; frames: ${describe(frames)}"
        )
        assertEquals(observed.get(), "Available()")
      }
    }
  }

  test("HEAD with DATA and trailing HEADERS keeps the method/body validation rejection and never calls the handler") {
    val calls = new AtomicInteger(0)
    val handler: RequestHandler = _ => {
      calls.incrementAndGet(): Unit
      Eru.succeed(Response.ok(Body.Text("unexpected")))
    }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "HEAD", path = "/head-body", endStream = false)
        writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
        writeFrame(out, FrameHeaders, FlagEndStream | FlagEndHeaders, 1, encodeLiteralHeader("x-a", "one"))
        out.flush()

        val frames =
          readFramesUntil(in, maxFrames = 128)(f =>
            f.frameType == FrameGoAway ||
              (f.streamId == 1 && ((f.frameType == FrameHeaders && f.isEndStream) || f.frameType == FrameRstStream))
          )
        assertEquals(statusOf(frames, 1), Some("400"), s"frames: ${describe(frames)}")
        assertEquals(calls.get(), 0, "invalid HEAD request must not reach the handler")
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameData),
          s"HEAD error response must not emit DATA; frames: ${describe(frames)}"
        )
        sleepMillis(50)
        assertEquals(calls.get(), 0, "invalid HEAD request must not reach the handler later")
      }
    }
  }
}
