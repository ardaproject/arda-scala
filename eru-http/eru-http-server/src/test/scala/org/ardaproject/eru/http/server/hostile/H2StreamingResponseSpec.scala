package org.ardaproject.eru.http.server.hostile

import java.io.EOFException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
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

/** Hostile tests for HTTP/2 streaming responses.
  *
  * Covers zero-window parked writers (bounded pulls, resources, and shutdown), mid-stream peer
  * RST_STREAM and GOAWAY, producer failure after headers, content-length enforcement, and
  * frame-write serialization under concurrent streams. Fixed `Body.Text` and `Body.Binary`
  * responses remain positive controls.
  */
class H2StreamingResponseSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private def sleepMillis(millis: Long): Unit = {
    val _ = Eru.effect { Thread.sleep(millis); () }.attempt.unsafeRunSync()
  }

  private def signal(promise: Promise[Nothing, Unit]): Eru[Nothing, Unit] =
    promise.succeed(()).eru.map(_ => ())

  private def await(eru: Eru[Nothing, Unit], timeout: Duration = Duration.ofSeconds(5)): Unit =
    eru.timeout(timeout).assertSuccess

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

  private def isTerminalForStream(frame: RawFrame, streamId: Int): Boolean =
    frame.frameType == FrameGoAway ||
      (frame.streamId == streamId && (
        frame.frameType == FrameRstStream ||
          ((frame.frameType == FrameHeaders || frame.frameType == FrameData) && frame.isEndStream)
      ))

  private def streamHeaders(frames: List[RawFrame], streamId: Int): List[(String, String)] =
    frames
      .find(f => f.streamId == streamId && f.frameType == FrameHeaders)
      .map(decodeHeaders)
      .getOrElse(Nil)

  private def streamStatus(frames: List[RawFrame], streamId: Int): Option[String] =
    streamHeaders(frames, streamId).collectFirst { case (":status", value) => value }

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
        readFramesUntil(in, maxFrames)(frame => isTerminalForStream(frame, 1))
      }
    }

  private def gatedTwoChunkStream(pulls: Ref[Int], started: Promise[Nothing, Unit]): ChunkStream =
    ChunkStream.eval(
      pulls
        .update(_ + 1)
        .flatMap(_ => signal(started))
        .map(_ =>
          ChunkStream.fromString("first") ++ ChunkStream.eval(
            pulls.update(_ + 1).map(_ => ChunkStream.fromString("second"))
          )
        )
    )

  test("zero-window parked writers stay bounded, stop pulling, and shut down within timeout") {
    requireHostileMode()

    withTlsH2Server(_ => Eru.succeed(Response.ok(Body.text("ok")))) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address)
        out.flush()
        readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameData && f.isEndStream): Unit
      }
    }
    sleepMillis(300)
    val baseline = ResourceSnapshot.capture()
    val pulls = Ref.make(0).assertSuccess
    val handler: RequestHandler = _ =>
      Eru.succeed(
        Response.ok(
          Body.Stream(
            Eru.succeed(
              ChunkStream.eval(
                pulls
                  .update(_ + 1)
                  .map(_ =>
                    ChunkStream.fromString("first") ++ ChunkStream.eval(
                      pulls.update(_ + 1).map(_ => ChunkStream.fromString("second"))
                    )
                  )
              )
            ),
            None
          )
        )
      )

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(1.second))
    try {
      withRawH2(handle.address, clientSettings = List((4, 0))) { (_, out, in) =>
        List(1, 3, 5).foreach(streamId => sendRequest(out, streamId, handle.address, path = "/stream"))
        out.flush()

        var seenHeaders = Set.empty[Int]
        var framesRead = 0
        while seenHeaders.size < 3 && framesRead < 64 do {
          val frame = readFrame(in)
          framesRead += 1
          if frame.frameType == FrameHeaders && Set(1, 3, 5).contains(frame.streamId) then {
            assertEquals(streamStatus(List(frame), frame.streamId), Some("200"))
            seenHeaders += frame.streamId
          }
          assert(frame.frameType != FrameGoAway, "connection must not go away while streams park")
        }
        assertEquals(seenHeaders, Set(1, 3, 5), "all three streams must receive response HEADERS")

        waitUntil(2000, pulls.get.assertSuccess == 3)
        sleepMillis(250)
        assertEquals(pulls.get.assertSuccess, 3, "parked writers must not keep pulling")

        val started = System.nanoTime()
        handle.shutdown()
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
        assertEquals(pulls.get.assertSuccess, 3, "shutdown must not pull further chunks")
        assert(
          elapsedMillis < 2000L,
          s"shutdown with parked writers took ${elapsedMillis}ms, timeout configured 1000ms"
        )
      }
    } finally {
      handle.shutdown()
    }

    sleepMillis(300)
    val after = ResourceSnapshot.capture()
    val delta = after.minus(baseline)
    println(s"hostile zero-window parked writers delta: $delta")
    assert(
      delta.heapUsedBytes < 30L * 1024 * 1024,
      s"heap retained ${delta.heapUsedBytes / 1024 / 1024}MB after bounded shutdown. " +
        s"Baseline=$baseline After=$after"
    )
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors < 10L,
        s"FD delta ${delta.openFileDescriptors} after bounded shutdown. " +
          s"Baseline=$baseline After=$after"
      )
    }
  }

  test("peer RST_STREAM mid-stream stops pulls, sends no RST back, and the connection serves another stream") {
    requireHostileMode()

    val pulls = Ref.make(0).assertSuccess
    val firstPullStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val stream = gatedTwoChunkStream(pulls, firstPullStarted)
    val handler: RequestHandler = req =>
      if req.uri.path == "/stream" then Eru.succeed(Response.ok(Body.Stream(Eru.succeed(stream), None)))
      else Eru.succeed(Response.ok(Body.text("ok")))

    withTlsH2Server(handler) { address =>
      withRawH2(address, clientSettings = List((4, 0))) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/stream")
        out.flush()
        val headersFrames = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameHeaders)
        assertEquals(streamStatus(headersFrames, 1), Some("200"), s"frames: ${describe(headersFrames)}")
        await(firstPullStarted.await.eru)
        sleepMillis(100)
        assertEquals(pulls.get.assertSuccess, 1)

        writeFrame(out, FrameRstStream, 0, 1, ByteBuffer.allocate(4).putInt(H2ErrorCode.Cancel.value).array())
        out.flush()
        sleepMillis(100)
        assertEquals(pulls.get.assertSuccess, 1, "RST must stop pulls")

        sendRequest(out, 3, address, path = "/fixed")
        writeFrame(out, FrameWindowUpdate, 0, 3, ByteBuffer.allocate(4).putInt(65535).array())
        out.flush()
        val rest = readFramesForStreams(in, out, Set(3))
        val all = headersFrames ++ rest
        assert(
          !all.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
          s"server must not send RST_STREAM in response to RST_STREAM; frames: ${describe(all)}"
        )
        assert(!all.exists(f => f.streamId == 1 && f.frameType == FrameData), "reset stream must emit no DATA")
        assertEquals(streamStatus(rest, 3), Some("200"), s"frames: ${describe(rest)}")
        assertEquals(dataText(rest, 3), "ok")
        assertEquals(pulls.get.assertSuccess, 1)
      }
    }
  }

  test("peer GOAWAY mid-stream stops pulls, sends no RST back, and closes the connection") {
    requireHostileMode()

    val pulls = Ref.make(0).assertSuccess
    val firstPullStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val stream = gatedTwoChunkStream(pulls, firstPullStarted)
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(stream), None)))

    withTlsH2Server(handler) { address =>
      withRawH2(address, clientSettings = List((4, 0))) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/stream")
        out.flush()
        val headersFrames = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameHeaders)
        assertEquals(streamStatus(headersFrames, 1), Some("200"), s"frames: ${describe(headersFrames)}")
        await(firstPullStarted.await.eru)
        sleepMillis(100)

        val goawayPayload = ByteBuffer.allocate(8).putInt(1).putInt(H2ErrorCode.NoError.value).array()
        writeFrame(out, FrameGoAway, 0, 0, goawayPayload)
        out.flush()

        val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
        var eof = false
        while !eof && frames.length < 64 do {
          try frames += readFrame(in)
          catch { case _: EOFException | _: java.io.IOException => eof = true }
        }
        assert(eof, s"connection must close after peer GOAWAY; frames: ${describe(frames.toList)}")
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
          s"server must not send RST_STREAM; frames: ${describe(frames.toList)}"
        )
        val serverGoaways = frames.filter(_.frameType == FrameGoAway).toList
        assert(serverGoaways.nonEmpty, s"server must send GOAWAY; frames: ${describe(frames.toList)}")
        assert(
          serverGoaways.forall(_.goAwayErrorCode.contains(H2ErrorCode.NoError.value)),
          s"server GOAWAY must be NO_ERROR; frames: ${describe(frames.toList)}"
        )
        assertEquals(pulls.get.assertSuccess, 1, "GOAWAY must stop pulls")
      }
    }
  }

  private def assertProducerFailure(handler: RequestHandler, label: String): Unit = {
    val frames = performRaw(handler)
    assertEquals(streamStatus(frames, 1), Some("200"), s"$label frames: ${describe(frames)}")
    val headersFrame = frames.find(f => f.streamId == 1 && f.frameType == FrameHeaders).get
    assert(!headersFrame.isEndStream, s"$label HEADERS must not end the stream")
    val rsts = frames.filter(f => f.streamId == 1 && f.frameType == FrameRstStream)
    assertEquals(rsts.length, 1, s"$label expected one RST_STREAM; frames: ${describe(frames)}")
    assertEquals(rsts.head.rstErrorCode, Some(H2ErrorCode.InternalError.value), s"$label wrong RST code")
    assertEquals(rsts.head.payload.length, 4, s"$label RST_STREAM must carry empty debug data")
    assert(
      !frames.exists(f =>
        f.streamId == 1 && f.frameType == FrameHeaders && decodeHeaders(f).contains((":status", "500"))
      ),
      s"$label must not send a 500"
    )
    val body = dataText(frames, 1)
    assert(
      !body.contains("secret-exception-text") && !body.contains("secret failure text"),
      s"$label leaked text: $body"
    )
  }

  test("producer failure after headers sends exactly one RST_STREAM(INTERNAL_ERROR) with empty debug data") {
    requireHostileMode()

    val failHandler: RequestHandler = _ =>
      Eru.succeed(
        Response.ok(
          Body.Stream(Eru.succeed(ChunkStream.fail(HttpError.NetworkError("secret failure text", None))), None)
        )
      )
    assertProducerFailure(failHandler, "ChunkStream.Fail")

    val defectHandler: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.Stream(Eru.defect(new RuntimeException("secret-exception-text")), None)))
    assertProducerFailure(defectHandler, "defective producer")
  }

  test("content-length overrun and premature end send RST_STREAM(PROTOCOL_ERROR)") {
    requireHostileMode()

    val overrun: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(ChunkStream.fromString("abcd")), Some(2L))))
    val overrunFrames = performRaw(overrun)
    assertEquals(streamStatus(overrunFrames, 1), Some("200"), s"overrun frames: ${describe(overrunFrames)}")
    val overrunRsts = overrunFrames.filter(f => f.streamId == 1 && f.frameType == FrameRstStream)
    assertEquals(overrunRsts.length, 1, s"overrun frames: ${describe(overrunFrames)}")
    assertEquals(overrunRsts.head.rstErrorCode, Some(H2ErrorCode.ProtocolError.value))
    assert(!overrunFrames.exists(f => f.streamId == 1 && f.frameType == FrameData), "overrun must not send DATA")

    val premature: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(ChunkStream.fromString("ab")), Some(5L))))
    val prematureFrames = performRaw(premature)
    assertEquals(streamStatus(prematureFrames, 1), Some("200"), s"premature frames: ${describe(prematureFrames)}")
    val prematureRsts = prematureFrames.filter(f => f.streamId == 1 && f.frameType == FrameRstStream)
    assertEquals(prematureRsts.length, 1, s"premature frames: ${describe(prematureFrames)}")
    assertEquals(prematureRsts.head.rstErrorCode, Some(H2ErrorCode.ProtocolError.value))
    assertEquals(dataText(prematureFrames, 1), "ab", "premature stream may send the bytes it had")
  }

  test("frame-write serialization under concurrent streams keeps every frame parseable and payloads intact") {
    requireHostileMode()

    val payloadA = "A" * 40960
    val payloadB = "B" * 40960
    val payloadC = "C" * 40960

    def streamed(text: String): Body =
      Body.Stream(Eru.succeed(ChunkStream.fromString(text)), Some(text.length.toLong))

    val handler: RequestHandler = req =>
      Eru.succeed(
        Response.ok(
          req.uri.path match {
            case "/a" => streamed(payloadA)
            case "/b" => streamed(payloadB)
            case _ => streamed(payloadC)
          }
        )
      )

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/a")
        sendRequest(out, 3, address, path = "/b")
        sendRequest(out, 5, address, path = "/c")
        out.flush()

        val frames = readFramesForStreams(in, out, Set(1, 3, 5), maxFrames = 1024, replenishWindows = true)
        val frameTypes = frames.map(f => s"0x${f.frameType.toHexString}/${f.streamId}/${f.payload.length}")
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"no stream or connection error expected; frames: $frameTypes"
        )
        List((1, payloadA), (3, payloadB), (5, payloadC)).foreach { case (streamId, expected) =>
          assertEquals(streamStatus(frames, streamId), Some("200"), s"stream $streamId headers")
          assertEquals(dataText(frames, streamId), expected, s"stream $streamId payload was corrupted")
          val dataFrames = frames.filter(f => f.streamId == streamId && f.frameType == FrameData)
          assert(dataFrames.nonEmpty, s"stream $streamId must have DATA frames")
          assert(dataFrames.last.isEndStream, s"stream $streamId must end with END_STREAM")
          assert(dataFrames.init.forall(!_.isEndStream), s"intermediate DATA for stream $streamId must not end")
        }
      }
    }
  }

  test("shutdown awaits streaming handlers forked while shutdown drains and stays bounded") {
    requireHostileMode()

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

      // One connection receives a small /stream request followed by a near-limit /late header
      // block in the same write. The connection loop forks the /stream handler and is still
      // decoding the /late block when shutdown snapshots the tracker; the /late handler is forked
      // during the drain, after the snapshot.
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

  test("fixed Body.Text over HTTP/2 returns 200 with its body") {
    requireHostileMode()
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.text("fixed body")))

    val frames = performRaw(handler)
    assertEquals(streamStatus(frames, 1), Some("200"), s"frames: ${describe(frames)}")
    assertEquals(dataText(frames, 1), "fixed body", s"frames: ${describe(frames)}")
  }

  test("fixed Body.Binary over HTTP/2 returns 200 with its body") {
    requireHostileMode()
    val handler: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.binary(Bytes.fromArray("fixed binary".getBytes("UTF-8")))))

    val frames = performRaw(handler)
    assertEquals(streamStatus(frames, 1), Some("200"), s"frames: ${describe(frames)}")
    assertEquals(dataText(frames, 1), "fixed binary", s"frames: ${describe(frames)}")
  }

  private def assertServerTrailerFailure(
    handler: RequestHandler,
    expectedCode: H2ErrorCode,
    label: String
  ): List[RawFrame] = {
    val frames = performRaw(handler)
    assertEquals(streamStatus(frames, 1), Some("200"), s"$label frames: ${describe(frames)}")
    val headerFrames = frames.filter(f => f.streamId == 1 && f.frameType == FrameHeaders)
    assertEquals(headerFrames.length, 1, s"$label must emit no trailer HEADERS; frames: ${describe(frames)}")
    assert(!headerFrames.head.isEndStream, s"$label initial HEADERS must not set END_STREAM")
    val rsts = frames.filter(f => f.streamId == 1 && f.frameType == FrameRstStream)
    assertEquals(rsts.length, 1, s"$label expected one RST_STREAM; frames: ${describe(frames)}")
    assertEquals(rsts.head.rstErrorCode, Some(expectedCode.value), s"$label wrong RST code")
    assertEquals(rsts.head.payload.length, 4, s"$label RST_STREAM must carry only the error code")
    assert(
      !frames.exists(f => f.streamId == 1 && f.frameType == FrameData && f.isEndStream),
      s"$label must not complete the stream with END_STREAM; frames: ${describe(frames)}"
    )
    assert(
      !frames.exists(f => f.frameType == FrameGoAway),
      s"$label must not go away; frames: ${describe(frames)}"
    )
    frames
  }

  test("trailer producer failure and defect after DATA send one RST_STREAM(INTERNAL_ERROR) with no trailer block") {
    requireHostileMode()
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
    val failingFrames = assertServerTrailerFailure(failing, H2ErrorCode.InternalError, "failing trailer producer")
    assertEquals(dataText(failingFrames, 1), "hello")
    assert(!dataText(failingFrames, 1).contains("secret trailer failure text"))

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
    val defectFrames = assertServerTrailerFailure(defective, H2ErrorCode.InternalError, "defective trailer producer")
    assert(!dataText(defectFrames, 1).contains("secret trailer defect text"))
  }

  test(
    "forbidden, invalid, pseudo-header, 65-field, and over-8-KiB generated trailers send RST_STREAM(PROTOCOL_ERROR)"
  ) {
    requireHostileMode()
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
      val frames = assertServerTrailerFailure(handler, H2ErrorCode.ProtocolError, label)
      assertEquals(dataText(frames, 1), "hello", s"$label body must be intact before reset")
    }
  }

  test("bodyless statuses and declared content-length trailer bodies answer 500 before headers without pulling") {
    requireHostileMode()
    val declaredLength = Response(
      StatusCode.Ok,
      Headers.empty,
      Body.StreamWithTrailers(
        Eru.succeed(ChunkStream.fromString("hello")),
        Some(5L),
        None,
        Eru.succeed(List("x-trailer" -> "v"))
      )
    )
    val explicitLength = Response(
      StatusCode.Ok,
      Headers.empty.add(HeaderNames.ContentLength, "5").assertSuccess,
      Body.StreamWithTrailers(
        Eru.succeed(ChunkStream.fromString("hello")),
        None,
        None,
        Eru.succeed(List("x-trailer" -> "v"))
      )
    )
    val cases: List[(Response[Body], String)] = List(
      Response(
        StatusCode.NoContent,
        Headers.empty,
        Body.StreamWithTrailers(
          Eru.succeed(ChunkStream.fromString("hello")),
          None,
          None,
          Eru.succeed(List("x-trailer" -> "v"))
        )
      ) -> "204 trailer body",
      Response(
        StatusCode.NotModified,
        Headers.empty,
        Body.StreamWithTrailers(
          Eru.succeed(ChunkStream.fromString("hello")),
          None,
          None,
          Eru.succeed(List("x-trailer" -> "v"))
        )
      ) -> "304 trailer body",
      declaredLength -> "declared contentLength",
      explicitLength -> "explicit Content-Length"
    )
    cases.foreach { case (response, label) =>
      val frames = performRaw(_ => Eru.succeed(response))
      assertEquals(streamStatus(frames, 1), Some("500"), s"$label frames: ${describe(frames)}")
      assertEquals(dataText(frames, 1), "Internal Server Error", s"$label expected 500 body")
      assertEquals(
        frames.count(f => f.streamId == 1 && f.frameType == FrameHeaders),
        1,
        s"$label must emit only the 500 HEADERS; frames: ${describe(frames)}"
      )
      assert(
        !frames.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
        s"$label must not reset the stream; frames: ${describe(frames)}"
      )
    }
  }

  private def pendingTrailerInterruption(goaway: Boolean, label: String): Unit = {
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
          Response.ok(Body.StreamWithTrailers(Eru.succeed(ChunkStream.fromString("body")), None, None, trailers))
        )
      else Eru.succeed(Response.ok(Body.text("ok")))

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/trailers")
        out.flush()
        val initial = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameData && f.payload.nonEmpty)
        assertEquals(streamStatus(initial, 1), Some("200"), s"$label frames: ${describe(initial)}")
        await(trailerStarted.await.eru)

        if goaway then {
          val payload = ByteBuffer.allocate(8).putInt(1).putInt(H2ErrorCode.NoError.value).array()
          writeFrame(out, FrameGoAway, 0, 0, payload)
        } else {
          writeFrame(out, FrameRstStream, 0, 1, ByteBuffer.allocate(4).putInt(H2ErrorCode.Cancel.value).array())
        }
        out.flush()
        sleepMillis(150)
        gate.succeed(()).eru.assertSuccess
        await(finalizerRan.await.eru)

        if goaway then {
          val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
          var eof = false
          while !eof && frames.length < 64 do {
            try frames += readFrame(in)
            catch { case _: EOFException | _: java.io.IOException => eof = true }
          }
          val all = initial ++ frames.toList
          assert(eof, s"$label must close after GOAWAY; frames: ${describe(all)}")
          assertEquals(
            all.count(f => f.streamId == 1 && f.frameType == FrameHeaders),
            1,
            s"$label must emit no trailer HEADERS; frames: ${describe(all)}"
          )
          assert(
            !all.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
            s"$label must not send RST_STREAM on GOAWAY; frames: ${describe(all)}"
          )
        } else {
          sendRequest(out, 3, address, path = "/fixed")
          out.flush()
          val rest = readFramesForStreams(in, out, Set(3))
          val all = initial ++ rest
          assertEquals(
            all.count(f => f.streamId == 1 && f.frameType == FrameHeaders),
            1,
            s"$label must emit no trailer HEADERS; frames: ${describe(all)}"
          )
          assert(
            !all.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
            s"$label must not answer RST_STREAM with RST_STREAM; frames: ${describe(all)}"
          )
          assertEquals(streamStatus(rest, 3), Some("200"), s"$label frames: ${describe(rest)}")
          assertEquals(dataText(rest, 3), "ok", s"$label connection must serve another stream")
        }
      }
    }
  }

  test("peer RST_STREAM after DATA with a pending trailer producer prevents the trailer block and runs the finalizer") {
    requireHostileMode()
    pendingTrailerInterruption(goaway = false, "peer RST")
  }

  test("peer GOAWAY after DATA with a pending trailer producer closes without a trailer block and runs the finalizer") {
    requireHostileMode()
    pendingTrailerInterruption(goaway = true, "peer GOAWAY")
  }
}
