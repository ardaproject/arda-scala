package org.ardaproject.eru.http.server.hostile

import java.io.{EOFException, IOException}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.{H2ErrorCode, H2ServerConnection}
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.eru.http.server.*
import org.ardaproject.eru.http.server.H2StreamingTestSupport.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** Hostile coverage for pull-driven HTTP/2 request-body streaming.
  *
  * Covers a request flood with no handler consumption (bounded queued bytes, no receive-window
  * replenishment on receipt, no handler pull loop, server survival), unconsumed request streams
  * (complete early responses, RST_STREAM(NO_ERROR), connection credit return, handler finalizers,
  * no leaked stream state across two rounds of 70 streams on one connection), and a reset flood
  * across active request streams that trips the rapid-reset budget with GOAWAY(ENHANCE_YOUR_CALM)
  * while single legitimate aborts survive.
  */
class H2RequestStreamingHostileSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def munitTimeout: Duration = 60.seconds

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private val chunkSize = 1024
  private val unconsumedChunkSize = 256

  private def sleepMillis(millis: Long): Unit = {
    val _ = Eru.effect { Thread.sleep(millis); () }.attempt.unsafeRunSync()
  }

  private def waitUntil(timeoutMillis: Long, condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
    while !condition && System.nanoTime() < deadline do Thread.sleep(2L)
    assert(condition, s"condition not reached within ${timeoutMillis}ms")
  }

  private def await(promise: Promise[Nothing, Unit]): Unit =
    promise.await.eru.timeout(java.time.Duration.ofSeconds(5)).assertSuccess

  private def warmServer(): Unit = {
    withTlsH2Server(_ => Eru.succeed(Response.ok(Body.text("ok")))) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address)
        out.flush()
        readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameData && f.isEndStream): Unit
      }
    }
    sleepMillis(300)
  }

  private def readUntilAllRst(in: java.io.DataInputStream, streamIds: Set[Int], maxFrames: Int): List[RawFrame] = {
    val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
    val done = scala.collection.mutable.Set.empty[Int]
    while done.size < streamIds.size && frames.length < maxFrames do {
      try {
        val frame = readFrame(in)
        frames += frame
        if frame.frameType == FrameRstStream && streamIds.contains(frame.streamId) then done += frame.streamId
      } catch {
        case _: EOFException => done ++= streamIds -- done
      }
    }
    frames.toList
  }

  private def streamStatus(frames: List[RawFrame], streamId: Int): Option[String] =
    frames
      .find(f => f.streamId == streamId && f.frameType == FrameHeaders)
      .map(decodeHeaders)
      .flatMap(_.collectFirst { case (":status", value) => value })

  private val FrameContinuation = 0x9

  private def renderTrailerState(state: InboundTrailers.State): String = state match {
    case InboundTrailers.State.Unavailable => "Unavailable"
    case InboundTrailers.State.Available(fields) =>
      "Available(" + fields.map { case (n, v) => s"$n:$v" }.mkString(",") + ")"
    case InboundTrailers.State.Failed(error) => s"Failed(${error.message})"
  }

  private def encodeHpackString(s: String): Array[Byte] = {
    val bytes = s.getBytes(UTF_8)
    val out = new java.io.ByteArrayOutputStream()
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

  private def encodeTrailerHeader(name: String, value: String): Array[Byte] =
    Array[Byte](0x00) ++ encodeHpackString(name) ++ encodeHpackString(value)

  private def encodeTrailerBlock(fields: List[(String, String)]): Array[Byte] =
    fields.map { case (name, value) => encodeTrailerHeader(name, value) }.foldLeft(Array.emptyByteArray)(_ ++ _)

  test(
    "request flood without handler consumption stays bounded, sends no receive credit, and the connection survives"
  ) {
    requireHostileMode()
    warmServer()
    val baseline = ResourceSnapshot.capture()

    val streamCount = 24
    val streamIds = (0 until streamCount).map(i => 2 * i + 1).toList
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val handlerCalls = new AtomicInteger(0)
    val pulls = new AtomicInteger(0)
    val consumedBytes = new AtomicInteger(0)

    val handler: RequestHandler = req =>
      req.body match {
        case s: Body.Stream =>
          Eru.effectTotal { handlerCalls.incrementAndGet(): Unit }.flatMap { _ =>
            gate.await.eru.flatMap { _ =>
              s.chunks.flatMap { stream =>
                def loop(current: ChunkStream, total: Int): Eru[HttpError, Int] =
                  Eru.effectTotal { pulls.incrementAndGet(): Unit }.flatMap { _ =>
                    current.pull.flatMap {
                      case None => Eru.succeed(total)
                      case Some((chunk, rest)) => loop(rest, total + chunk.size)
                    }
                  }
                loop(stream, 0)
              }
            }.flatMap { total =>
              Eru.effectTotal {
                consumedBytes.addAndGet(total): Unit
                Response.ok(Body.Text(total.toString))
              }
            }
          }
        case _ => Eru.succeed(Response.ok(Body.Text("ok")))
      }

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(1.second))
    try {
      withRawH2(handle.address) { (_, out, in) =>
        streamIds.foreach(id =>
          sendRequest(out, id, handle.address, method = "POST", path = "/flood", endStream = false)
        )
        streamIds.foreach(id => writeFrame(out, FrameData, 0, id, new Array[Byte](chunkSize)))
        writeFrame(out, FramePing, 0, 0, Array[Byte](1, 1, 1, 1, 1, 1, 1, 1))
        out.flush()

        waitUntil(3000, handlerCalls.get() == streamCount)
        val beforePull = readFramesUntil(in, maxFrames = 256)(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
        assert(
          beforePull.exists(f => f.frameType == FramePing && (f.flags & FlagAck) != 0),
          s"PING ACK expected after queued DATA; frames: ${describe(beforePull)}"
        )
        assert(
          !beforePull.exists(_.frameType == FrameWindowUpdate),
          s"no receive-window credit may be sent while handlers do not pull; frames: ${describe(beforePull)}"
        )
        assertEquals(pulls.get(), 0, "handlers must not have pulled while gated")
        assert(
          streamCount.toLong * chunkSize <= 65535L,
          "flood fixture must stay inside the advertised connection receive window"
        )
        sleepMillis(100)
        assertEquals(pulls.get(), 0, "no handler pull loop may run while gated")

        gate.succeed(()).eru.assertSuccess
        streamIds.foreach(id => writeFrame(out, FrameData, FlagEndStream, id, Array.emptyByteArray))
        out.flush()

        val responses = readFramesForStreams(in, out, streamIds.toSet, maxFrames = 2048)
        assert(
          !responses.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"flood streams must complete cleanly without RST/GOAWAY; frames: ${describe(responses)}"
        )
        streamIds.foreach { id =>
          assertEquals(streamStatus(responses, id), Some("200"), s"stream $id frames: ${describe(responses)}")
          assertEquals(dataText(responses, id), chunkSize.toString, s"stream $id did not consume its chunk")
        }
        assertEquals(
          pulls.get(),
          streamCount * 2,
          "each gated handler pulls one data chunk and one clean end marker"
        )
        assertEquals(consumedBytes.get(), streamCount * chunkSize)

        val freshId = streamIds.max + 2
        sendRequest(out, freshId, handle.address, path = "/health")
        out.flush()
        val fresh = readFramesForStreams(in, out, Set(freshId))
        assertEquals(streamStatus(fresh, freshId), Some("200"), s"fresh frames: ${describe(fresh)}")
        assertEquals(dataText(fresh, freshId), "ok")
        assert(
          !fresh.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"fresh stream after flood must succeed; frames: ${describe(fresh)}"
        )
      }
    } finally {
      handle.shutdown()
    }

    sleepMillis(300)
    val after = ResourceSnapshot.capture()
    val delta = after.minus(baseline)
    println(s"hostile request flood delta: $delta")
    assert(
      delta.heapUsedBytes < 30L * 1024 * 1024,
      s"heap retained ${delta.heapUsedBytes / 1024 / 1024}MB after request flood. Baseline=$baseline After=$after"
    )
    assert(
      delta.threadCount <= 64,
      s"thread delta ${delta.threadCount} after request flood (carrier pool bounded). Baseline=$baseline After=$after"
    )
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors < 10L,
        s"FD delta ${delta.openFileDescriptors} after request flood. Baseline=$baseline After=$after"
      )
    }
  }

  test(
    "unconsumed request streams return early responses with RST_STREAM(NO_ERROR), credit, and finalizers across two rounds"
  ) {
    requireHostileMode()
    warmServer()
    val baseline = ResourceSnapshot.capture()

    val roundSize = 70
    val gateRef =
      Ref.make[Promise[Nothing, Unit]](Promise.make[Nothing, Unit](using runtime).assertSuccess).assertSuccess
    val finalizers = new AtomicInteger(0)

    val handler: RequestHandler = req =>
      req.body match {
        case _: Body.Stream =>
          gateRef.get
            .flatMap(_.await.eru)
            .map(_ => Response.ok(Body.Text("early")))
            .ensure(Eru.effectTotal { finalizers.incrementAndGet(): Unit })
        case _ => Eru.succeed(Response.ok(Body.Text("ok")))
      }

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(1.second))
    try {
      withRawH2(handle.address) { (_, out, in) =>
        var nextId = 1
        (1 to 2).foreach { round =>
          val ids = (0 until roundSize)
            .map(_ => {
              val id = nextId
              nextId += 2
              id
            })
            .toList
          val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
          gateRef.set(gate).assertSuccess

          ids.foreach(id =>
            sendRequest(out, id, handle.address, method = "POST", path = s"/early-$round", endStream = false)
          )
          ids.foreach(id => writeFrame(out, FrameData, 0, id, new Array[Byte](unconsumedChunkSize)))
          writeFrame(out, FramePing, 0, 0, Array[Byte](2, 2, 2, 2, 2, 2, 2, 2))
          out.flush()

          val pong = readFramesUntil(in, maxFrames = 512)(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
          assert(
            pong.exists(f => f.frameType == FramePing && (f.flags & FlagAck) != 0),
            s"round $round PING ACK expected after queued DATA; frames: ${describe(pong)}"
          )
          assert(
            !pong.exists(_.frameType == FrameWindowUpdate),
            s"round $round no receive-window credit before cleanup; frames: ${describe(pong)}"
          )
          gate.succeed(()).eru.assertSuccess

          val initialFrames = readUntilAllRst(in, ids.toSet, maxFrames = 4096)
          val expectedCredit = roundSize.toLong * unconsumedChunkSize
          val framesBuffer = scala.collection.mutable.ListBuffer.empty[RawFrame]
          framesBuffer ++= initialFrames
          while framesBuffer
              .filter(f => f.frameType == FrameWindowUpdate && f.streamId == 0)
              .map(f => ByteBuffer.wrap(f.payload).getInt.toLong)
              .sum < expectedCredit && framesBuffer.length < 6144
          do framesBuffer += readFrame(in)
          val frames = framesBuffer.toList
          assertEquals(
            frames.count(f => f.frameType == FrameRstStream && ids.contains(f.streamId)),
            roundSize,
            s"round $round expected one RST_STREAM(NO_ERROR) per stream; frames: ${describe(frames)}"
          )
          assert(
            !frames.exists(_.frameType == FrameGoAway),
            s"round $round unconsumed streams must not tear down the connection; frames: ${describe(frames)}"
          )
          ids.foreach { id =>
            assertEquals(streamStatus(frames, id), Some("200"), s"round $round stream $id response")
            assertEquals(dataText(frames, id), "early", s"round $round stream $id body")
            val rsts = frames.filter(f => f.streamId == id && f.frameType == FrameRstStream)
            assertEquals(rsts.length, 1, s"round $round stream $id RST count")
            assertEquals(ByteBuffer.wrap(rsts.head.payload).getInt, H2ErrorCode.NoError.value)
            val streamUpdates = frames.filter(f => f.streamId == id && f.frameType == FrameWindowUpdate)
            assert(streamUpdates.isEmpty, s"round $round stream $id got stream WINDOW_UPDATE: ${describe(frames)}")
          }
          val connCredit = frames
            .filter(f => f.frameType == FrameWindowUpdate && f.streamId == 0)
            .map(f => ByteBuffer.wrap(f.payload).getInt.toLong)
            .sum
          assertEquals(
            connCredit,
            roundSize.toLong * unconsumedChunkSize,
            s"round $round discarded request DATA must return connection credit; frames: ${describe(frames)}"
          )
          waitUntil(3000, finalizers.get() == round * roundSize)
        }

        val freshId = nextId
        sendRequest(out, freshId, handle.address, path = "/health")
        out.flush()
        val fresh = readFramesForStreams(in, out, Set(freshId))
        assertEquals(streamStatus(fresh, freshId), Some("200"), s"fresh frames: ${describe(fresh)}")
        assertEquals(dataText(fresh, freshId), "ok")
        assert(
          !fresh.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"fresh stream after two unconsumed rounds must succeed; frames: ${describe(fresh)}"
        )
      }
    } finally {
      handle.shutdown()
    }

    sleepMillis(300)
    val after = ResourceSnapshot.capture()
    val delta = after.minus(baseline)
    println(s"hostile unconsumed request streams delta: $delta")
    assert(
      delta.heapUsedBytes < 30L * 1024 * 1024,
      s"heap retained ${delta.heapUsedBytes / 1024 / 1024}MB after unconsumed streams. Baseline=$baseline After=$after"
    )
    assert(
      delta.threadCount <= 64,
      s"thread delta ${delta.threadCount} after unconsumed streams. Baseline=$baseline After=$after"
    )
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors < 10L,
        s"FD delta ${delta.openFileDescriptors} after unconsumed streams. Baseline=$baseline After=$after"
      )
    }
  }

  test(
    "RST_STREAM flood across active request streams trips GOAWAY(ENHANCE_YOUR_CALM), stops pulls, and runs finalizers within bounds"
  ) {
    requireHostileMode()
    warmServer()
    val baseline = ResourceSnapshot.capture()

    val pulls = new AtomicInteger(0)
    val finalizers = new AtomicInteger(0)
    val handler: RequestHandler = req =>
      req.body match {
        case s: Body.Stream =>
          s.chunks.flatMap { stream =>
            def loop(current: ChunkStream): Eru[HttpError, Response[Body]] =
              Eru.effectTotal { pulls.incrementAndGet(): Unit }.flatMap { _ =>
                current.pull.attempt.flatMap {
                  case Result.Success(None) => Eru.succeed(Response.ok(Body.Empty))
                  case Result.Success(Some((_, rest))) => loop(rest)
                  case Result.Failure(_) => Eru.succeed(Response.ok(Body.Empty))
                }
              }
            loop(stream)
          }
            .ensure(Eru.effectTotal { finalizers.incrementAndGet(): Unit })
        case _ => Eru.succeed(Response.ok(Body.Text("ok")))
      }

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(1.second))
    val streamCount = H2ServerConnection.ResetBudget + 5
    val streamIds = (0 until streamCount).map(i => 2 * i + 1).toList
    try {
      withRawH2(handle.address) { (_, out, in) =>
        streamIds.foreach(id =>
          sendRequest(out, id, handle.address, method = "POST", path = "/reset", endStream = false)
        )
        out.flush()
        waitUntil(3000, pulls.get() == streamCount)
        sleepMillis(100)
        assertEquals(pulls.get(), streamCount, "each handler must be parked on one body pull")

        streamIds.take(H2ServerConnection.ResetBudget - 1).foreach { id =>
          writeFrame(out, FrameRstStream, 0, id, ByteBuffer.allocate(4).putInt(H2ErrorCode.Cancel.value).array())
        }
        writeFrame(out, FramePing, 0, 0, Array[Byte](3, 3, 3, 3, 3, 3, 3, 3))
        out.flush()

        val afterAllowed =
          readFramesUntil(in, maxFrames = 512)(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
        assert(
          afterAllowed.exists(f => f.frameType == FramePing && (f.flags & FlagAck) != 0),
          s"server must stay alive after ${H2ServerConnection.ResetBudget - 1} resets; frames: ${describe(afterAllowed)}"
        )
        assert(
          !afterAllowed.exists(f => f.frameType == FrameGoAway || f.frameType == FrameRstStream),
          s"resets within budget must not GOAWAY or reply RST; frames: ${describe(afterAllowed)}"
        )
        assertEquals(pulls.get(), streamCount, "reset streams must not pull again")

        val crossingId = streamIds(H2ServerConnection.ResetBudget - 1)
        writeFrame(out, FrameRstStream, 0, crossingId, ByteBuffer.allocate(4).putInt(H2ErrorCode.Cancel.value).array())
        out.flush()

        val tail = scala.collection.mutable.ListBuffer.empty[RawFrame]
        var closed = false
        while !closed && tail.length < 256 do {
          try {
            val frame = readFrame(in)
            tail += frame
            assert(
              frame.frameType != FrameRstStream,
              s"server must not send RST_STREAM in response to RST_STREAM; frames: ${describe(tail.toList)}"
            )
          } catch {
            case _: EOFException | _: IOException => closed = true
          }
        }
        assert(closed, s"server must close after GOAWAY; frames: ${describe(tail.toList)}")
        val goaways = tail.filter(_.frameType == FrameGoAway).toList
        assertEquals(goaways.length, 1, s"expected one GOAWAY; frames: ${describe(tail.toList)}")
        assertEquals(
          goaways.head.goAwayErrorCode,
          Some(H2ErrorCode.EnhanceYourCalm.value),
          s"GOAWAY error code must be ENHANCE_YOUR_CALM; frames: ${describe(tail.toList)}"
        )
        assertEquals(pulls.get(), streamCount, "no further pull may run after GOAWAY/close")
        waitUntil(3000, finalizers.get() == streamCount)
        sleepMillis(100)
        assertEquals(pulls.get(), streamCount, "pulls must stay stopped")
      }
    } finally {
      handle.shutdown()
    }

    sleepMillis(300)
    val after = ResourceSnapshot.capture()
    val delta = after.minus(baseline)
    println(s"hostile request reset flood delta: $delta")
    assert(
      delta.heapUsedBytes < 30L * 1024 * 1024,
      s"heap retained ${delta.heapUsedBytes / 1024 / 1024}MB after reset flood. Baseline=$baseline After=$after"
    )
    assert(
      delta.threadCount <= 64,
      s"thread delta ${delta.threadCount} after reset flood. Baseline=$baseline After=$after"
    )
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors < 10L,
        s"FD delta ${delta.openFileDescriptors} after reset flood. Baseline=$baseline After=$after"
      )
    }
  }

  test(
    "a single legitimate client RST_STREAM during an active request stream is accepted and the connection keeps serving"
  ) {
    requireHostileMode()
    val firstConsumed = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val finalizerRan = Promise.make[Nothing, Unit](using runtime).assertSuccess

    val handler: RequestHandler = req =>
      req.body match {
        case s: Body.Stream =>
          s.chunks.flatMap { stream =>
            def loop(current: ChunkStream, first: Boolean): Eru[HttpError, Response[Body]] =
              current.pull.attempt.flatMap {
                case Result.Success(None) => Eru.succeed(Response.ok(Body.Empty))
                case Result.Success(Some((_, rest))) =>
                  val mark = if first then firstConsumed.succeed(()).eru.map(_ => ()) else Eru.unit
                  mark.flatMap(_ => loop(rest, first = false))
                case Result.Failure(_) => Eru.succeed(Response.ok(Body.Empty))
              }
            loop(stream, first = true)
          }
            .ensure(finalizerRan.succeed(()).eru.map(_ => ()))
        case _ => Eru.succeed(Response.ok(Body.Text("ok")))
      }

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/reset", endStream = false)
        writeFrame(out, FrameData, 0, 1, "first".getBytes(UTF_8))
        out.flush()
        await(firstConsumed)

        writeFrame(out, FrameRstStream, 0, 1, ByteBuffer.allocate(4).putInt(H2ErrorCode.Cancel.value).array())
        writeFrame(out, FramePing, 0, 0, Array[Byte](5, 5, 5, 5, 5, 5, 5, 5))
        out.flush()
        await(finalizerRan)
        val afterReset = readFramesUntil(in, maxFrames = 128)(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
        assert(
          !afterReset.exists(f => f.frameType == FrameGoAway),
          s"single legitimate reset must not trigger GOAWAY; frames: ${describe(afterReset)}"
        )
        assert(
          !afterReset.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
          s"server must not answer RST_STREAM with RST_STREAM; frames: ${describe(afterReset)}"
        )

        sendRequest(out, 3, address, path = "/after-reset")
        out.flush()
        val rest = readFramesForStreams(in, out, Set(3))
        assertEquals(streamStatus(rest, 3), Some("200"), s"frames: ${describe(rest)}")
        assertEquals(dataText(rest, 3), "ok")
      }
    }
  }

  test(
    "active-stream trailer floods reject with RST_STREAM(PROTOCOL_ERROR), expose no Available, and leave no leaked stream state"
  ) {
    requireHostileMode()
    warmServer()
    val baseline = ResourceSnapshot.capture()

    val availableSeen = new AtomicBoolean(false)
    val observed = new ConcurrentHashMap[String, String]()
    val done = new ConcurrentHashMap[String, Promise[Nothing, Unit]]()
    val cases = List(
      ("65-fields", (1 to 65).toList.map(i => s"x-t$i" -> "v"), true, "exceeds 64 fields"),
      ("over-8-KiB", List("x-big" -> ("a" * 8160)), true, "exceeds 8192 bytes"),
      ("pseudo-header", List(":path" -> "/evil"), true, "Pseudo-header in trailers"),
      ("forbidden", List("content-length" -> "5"), true, "forbidden in the trailer section"),
      ("missing-end-stream", List("x-trailer" -> "value"), false, "Second HEADERS without END_STREAM")
    )
    val rounds = 3
    (0 until rounds).foreach { round =>
      cases.indices.foreach { index =>
        val path = s"/r$round-$index"
        done.put(path, Promise.make[Nothing, Unit](using runtime).assertSuccess)
      }
    }

    def record(state: InboundTrailers.State): Unit = state match {
      case _: InboundTrailers.State.Available => availableSeen.set(true): Unit
      case _ => ()
    }

    val handler: RequestHandler = req =>
      req.body match {
        case stream: Body.Stream =>
          req.trailers.read.flatMap { before =>
            val path = req.uri.path
            Eru.effectTotal {
              record(before)
              observed.put(path, renderTrailerState(before)): Unit
            }.flatMap { _ =>
              stream.asString().attempt.flatMap {
                case Result.Success(_) =>
                  req.trailers.read.flatMap { after =>
                    Eru.effectTotal {
                      record(after)
                      observed.put(path, s"${renderTrailerState(before)}|${renderTrailerState(after)}"): Unit
                    }.flatMap(_ => Option(done.get(path)).fold(Eru.unit)(_.succeed(()).eru.map(_ => ())))
                      .map(_ => Response.ok(Body.Empty))
                  }
                case Result.Failure(_) =>
                  req.trailers.read.flatMap { after =>
                    Eru.effectTotal {
                      record(after)
                      observed.put(path, s"${renderTrailerState(before)}|${renderTrailerState(after)}"): Unit
                    }.flatMap(_ => Option(done.get(path)).fold(Eru.unit)(_.succeed(()).eru.map(_ => ())))
                      .map(_ => Response.ok(Body.Empty))
                  }
              }
            }
          }
        case _ => Eru.succeed(Response.ok(Body.Text("ok")))
      }

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(1.second))
    try {
      withRawH2(handle.address) { (_, out, in) =>
        var streamId = 1
        (0 until rounds).foreach { round =>
          cases.zipWithIndex.foreach { case ((label, fields, endStream, expectedFragment), index) =>
            val path = s"/r$round-$index"
            sendRequest(out, streamId, handle.address, method = "POST", path = path, endStream = false)
            writeFrame(out, FrameData, 0, streamId, "body".getBytes(UTF_8))
            val flags = FlagEndHeaders | (if endStream then FlagEndStream else 0)
            writeFrame(out, FrameHeaders, flags, streamId, encodeTrailerBlock(fields))
            out.flush()

            val frames =
              readFramesUntil(in, maxFrames = 256)(f => f.streamId == streamId && f.frameType == FrameRstStream)
            val rst = frames.find(f => f.streamId == streamId && f.frameType == FrameRstStream)
            assert(rst.isDefined, s"$label round $round expected RST_STREAM(PROTOCOL_ERROR); ${describe(frames)}")
            assertEquals(ByteBuffer.wrap(rst.get.payload).getInt, H2ErrorCode.ProtocolError.value, label)
            assert(
              !frames.exists(f => f.streamId == streamId && f.frameType == FrameHeaders),
              s"$label round $round must not deliver a response; frames: ${describe(frames)}"
            )
            await(done.get(path))
            val recorded = observed.get(path)
            assertEquals(recorded.takeWhile(_ != '|'), "Unavailable", s"$label round $round before pull")
            assert(recorded.contains("|Failed("), s"$label round $round after failed pull: $recorded")
            assert(recorded.contains(expectedFragment), s"$label round $round after failed pull: $recorded")
            assert(!recorded.contains("Available"), s"$label round $round exposed fields: $recorded")
            streamId += 2
          }
        }

        val freshId = streamId
        sendRequest(out, freshId, handle.address, path = "/fresh-after-trailer-flood")
        out.flush()
        val fresh = readFramesForStreams(in, out, Set(freshId))
        assertEquals(streamStatus(fresh, freshId), Some("200"), s"fresh frames: ${describe(fresh)}")
        assertEquals(dataText(fresh, freshId), "ok")
        assert(
          !fresh.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"fresh stream after trailer flood must succeed; frames: ${describe(fresh)}"
        )
      }
    } finally {
      handle.shutdown()
    }

    sleepMillis(300)
    val after = ResourceSnapshot.capture()
    val delta = after.minus(baseline)
    println(s"hostile active-stream trailer flood delta: $delta")
    assert(!availableSeen.get(), "no trailer flood case may expose Available fields")
    assert(
      delta.heapUsedBytes < 30L * 1024 * 1024,
      s"heap retained ${delta.heapUsedBytes / 1024 / 1024}MB after trailer flood. Baseline=$baseline After=$after"
    )
    assert(
      delta.threadCount <= 64,
      s"thread delta ${delta.threadCount} after trailer flood. Baseline=$baseline After=$after"
    )
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors < 10L,
        s"FD delta ${delta.openFileDescriptors} after trailer flood. Baseline=$baseline After=$after"
      )
    }
  }

  test(
    "repeated malformed trailer continuation frames reject with GOAWAY(PROTOCOL_ERROR), expose no Available, and stay bounded"
  ) {
    requireHostileMode()
    warmServer()
    val baseline = ResourceSnapshot.capture()

    val availableSeen = new AtomicBoolean(false)
    val observed = new ConcurrentHashMap[String, String]()
    val attempts = 6
    (0 until attempts).foreach { index =>
      observed.put(s"/malformed-$index", "Unavailable"): Unit
    }

    def record(state: InboundTrailers.State): Unit = state match {
      case _: InboundTrailers.State.Available => availableSeen.set(true): Unit
      case _ => ()
    }

    val handler: RequestHandler = req =>
      req.trailers.read.flatMap { before =>
        val path = req.uri.path
        Eru.effectTotal {
          record(before)
          observed.put(path, renderTrailerState(before)): Unit
        }.flatMap { _ =>
          req.body match {
            case stream: Body.Stream =>
              stream.asString().attempt.flatMap {
                case Result.Success(_) =>
                  req.trailers.read.flatMap { after =>
                    Eru.effectTotal {
                      record(after)
                      observed.put(path, s"${renderTrailerState(before)}|${renderTrailerState(after)}"): Unit
                    }.map(_ => Response.ok(Body.Empty))
                  }
                case Result.Failure(_) =>
                  req.trailers.read.flatMap { after =>
                    Eru.effectTotal {
                      record(after)
                      observed.put(path, s"${renderTrailerState(before)}|${renderTrailerState(after)}"): Unit
                    }.map(_ => Response.ok(Body.Empty))
                  }
              }
            case _ => Eru.succeed(Response.ok(Body.Text("ok")))
          }
        }
      }

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(1.second))
    try {
      (0 until attempts).foreach { index =>
        val path = s"/malformed-$index"
        withRawH2(handle.address) { (_, out, in) =>
          sendRequest(out, 1, handle.address, method = "POST", path = path, endStream = false)
          writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
          val block = encodeTrailerHeader("x-trailer", "value")
          val split = block.length / 2
          writeFrame(out, FrameHeaders, FlagEndStream, 1, block.take(split))
          if index % 2 == 0 then writeFrame(out, FramePing, 0, 0, Array[Byte](7, 7, 7, 7, 7, 7, 7, 7))
          else {
            writeFrame(out, FrameContinuation, FlagEndHeaders, 3, block.drop(split))
            writeFrame(out, FrameContinuation, FlagEndHeaders, 1, block.drop(split))
          }
          out.flush()

          val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
          var closed = false
          while !closed && frames.length < 128 do {
            try frames += readFrame(in)
            catch { case _: EOFException | _: IOException => closed = true }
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
          val recorded = observed.get(path)
          assert(
            recorded == "Unavailable" || recorded.startsWith("Unavailable|Failed("),
            s"$path recorded trailer state: $recorded"
          )
          assert(!recorded.contains("Available"), s"$path exposed fields: $recorded")
        }
      }
    } finally {
      handle.shutdown()
    }

    sleepMillis(300)
    val after = ResourceSnapshot.capture()
    val delta = after.minus(baseline)
    println(s"hostile malformed trailer continuation delta: $delta")
    assert(!availableSeen.get(), "no malformed trailer run may expose Available fields")
    assert(
      delta.heapUsedBytes < 30L * 1024 * 1024,
      s"heap retained ${delta.heapUsedBytes / 1024 / 1024}MB after malformed trailers. Baseline=$baseline After=$after"
    )
    assert(
      delta.threadCount <= 64,
      s"thread delta ${delta.threadCount} after malformed trailers. Baseline=$baseline After=$after"
    )
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors < 10L,
        s"FD delta ${delta.openFileDescriptors} after malformed trailers. Baseline=$baseline After=$after"
      )
    }
  }
}
