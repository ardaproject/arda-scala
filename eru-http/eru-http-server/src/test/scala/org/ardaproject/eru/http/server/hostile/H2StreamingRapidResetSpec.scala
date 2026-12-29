package org.ardaproject.eru.http.server.hostile

import java.io.{EOFException, IOException}
import java.nio.ByteBuffer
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

/** Hostile HTTP/2 rapid-reset coverage during streaming responses (CVE-2023-44487).
  *
  * Floods RST_STREAM frames across active streaming responses opened with a zero receive window:
  * the server accepts resets until the rolling budget trips, answers GOAWAY(ENHANCE_YOUR_CALM), and
  * closes; pulls stop, no RST_STREAM is sent back, and resources stay bounded. A single legitimate
  * mid-stream reset is accepted without GOAWAY and the connection keeps serving.
  */
class H2StreamingRapidResetSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private def sleepMillis(millis: Long): Unit = {
    val _ = Eru.effect { Thread.sleep(millis); () }.attempt.unsafeRunSync()
  }

  private def waitUntil(timeoutMillis: Long, condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
    while !condition && System.nanoTime() < deadline do Thread.sleep(2L)
    assert(condition, s"condition not reached within ${timeoutMillis}ms")
  }

  private def resetFramePayload(): Array[Byte] =
    ByteBuffer.allocate(4).putInt(H2ErrorCode.Cancel.value).array()

  private def pingPayload(): Array[Byte] =
    Array[Byte](1, 2, 3, 4, 5, 6, 7, 8)

  private def isPingAck(frame: RawFrame): Boolean =
    frame.frameType == FramePing && (frame.flags & FlagAck) != 0

  private def streamStatus(frames: List[RawFrame], streamId: Int): Option[String] =
    frames
      .find(f => f.streamId == streamId && f.frameType == FrameHeaders)
      .map(decodeHeaders)
      .flatMap(_.collectFirst { case (":status", value) => value })

  test("RST_STREAM flood during active streaming responses trips the budget with GOAWAY(ENHANCE_YOUR_CALM)") {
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
            Eru.succeed(ChunkStream.eval(pulls.update(_ + 1).map(_ => ChunkStream.fromString("x")))),
            None
          )
        )
      )

    val handle = startTlsH2Server(handler, _.withGracefulShutdownTimeout(1.second))
    val streamCount = H2ServerConnection.ResetBudget + 5
    val streamIds = (0 until streamCount).map(i => 2 * i + 1).toList
    try {
      withRawH2(handle.address, clientSettings = List((4, 0))) { (_, out, in) =>
        streamIds.foreach(id => sendRequest(out, id, handle.address, path = "/stream"))
        out.flush()

        val seenHeaders = scala.collection.mutable.Set.empty[Int]
        var framesRead = 0
        val openingFrames = scala.collection.mutable.ListBuffer.empty[RawFrame]
        while seenHeaders.size < streamCount && framesRead < 1024 do {
          val frame = readFrame(in)
          framesRead += 1
          openingFrames += frame
          if frame.frameType == FrameHeaders && streamIds.contains(frame.streamId) then {
            assertEquals(streamStatus(List(frame), frame.streamId), Some("200"))
            seenHeaders += frame.streamId
          }
          assert(
            frame.frameType != FrameGoAway && frame.frameType != FrameRstStream,
            s"opening streams must not fail; frames: ${describe(openingFrames.toList)}"
          )
        }
        assertEquals(seenHeaders.size, streamCount, "all streaming streams must receive HEADERS")
        waitUntil(3000, pulls.get.assertSuccess == streamCount)
        sleepMillis(100)
        assertEquals(pulls.get.assertSuccess, streamCount, "zero-window parked writers pull once each")

        // Accept the first ResetBudget - 1 resets: the connection must stay alive.
        streamIds.take(H2ServerConnection.ResetBudget - 1).foreach { id =>
          writeFrame(out, FrameRstStream, 0, id, resetFramePayload())
        }
        writeFrame(out, FramePing, 0, 0, pingPayload())
        out.flush()

        var pingAcked = false
        var afterBudgetFrames = 0
        val postResetFrames = scala.collection.mutable.ListBuffer.empty[RawFrame]
        while !pingAcked && afterBudgetFrames < 512 do {
          val frame = readFrame(in)
          afterBudgetFrames += 1
          postResetFrames += frame
          assert(
            frame.frameType != FrameGoAway && frame.frameType != FrameRstStream,
            s"resets within budget must not trigger GOAWAY/RST; frames: ${describe(postResetFrames.toList)}"
          )
          if isPingAck(frame) then pingAcked = true
        }
        assert(pingAcked, s"server must stay alive after ${H2ServerConnection.ResetBudget - 1} resets")

        // The next reset crosses the budget: GOAWAY(ENHANCE_YOUR_CALM) and close.
        val crossingId = streamIds(H2ServerConnection.ResetBudget - 1)
        writeFrame(out, FrameRstStream, 0, crossingId, resetFramePayload())
        out.flush()

        val tailFrames = scala.collection.mutable.ListBuffer.empty[RawFrame]
        var closed = false
        while !closed && tailFrames.length < 256 do {
          try {
            val frame = readFrame(in)
            tailFrames += frame
            assert(
              frame.frameType != FrameRstStream,
              s"server must not send RST_STREAM in response to RST_STREAM; frames: ${describe(tailFrames.toList)}"
            )
          } catch {
            case _: EOFException | _: IOException =>
              closed = true
          }
        }
        assert(closed, s"server must close after GOAWAY; frames: ${describe(tailFrames.toList)}")
        val goaways = tailFrames.filter(_.frameType == FrameGoAway).toList
        assertEquals(goaways.length, 1, s"expected one GOAWAY; frames: ${describe(tailFrames.toList)}")
        assertEquals(
          goaways.head.goAwayErrorCode,
          Some(H2ErrorCode.EnhanceYourCalm.value),
          s"GOAWAY error code must be ENHANCE_YOUR_CALM; frames: ${describe(tailFrames.toList)}"
        )
        assert(
          !tailFrames.exists(f => f.frameType == FrameData || f.frameType == FrameRstStream),
          s"no DATA or RST after the reset flood; frames: ${describe(tailFrames.toList)}"
        )

        val pullsAtClose = pulls.get.assertSuccess
        assertEquals(pullsAtClose, streamCount, "pulls must stop at one per stream under the zero window")
        sleepMillis(300)
        assertEquals(pulls.get.assertSuccess, pullsAtClose, "pulls must stay stopped after GOAWAY/close")
      }
    } finally {
      handle.shutdown()
    }

    sleepMillis(300)
    val after = ResourceSnapshot.capture()
    val delta = after.minus(baseline)
    println(s"hostile streaming rapid-reset delta: $delta")
    assert(
      delta.heapUsedBytes < 30L * 1024 * 1024,
      s"heap retained ${delta.heapUsedBytes / 1024 / 1024}MB after streaming rapid-reset. " +
        s"Baseline=$baseline After=$after"
    )
    assert(
      delta.threadCount <= 64,
      s"thread delta ${delta.threadCount} after streaming rapid-reset (carrier pool expansion is bounded)\n" +
        s"Baseline=$baseline After=$after"
    )
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors < 10L,
        s"FD delta ${delta.openFileDescriptors} after streaming rapid-reset. " +
          s"Baseline=$baseline After=$after"
      )
    }
  }

  test("a single legitimate mid-stream RST_STREAM is accepted without GOAWAY and the connection keeps serving") {
    requireHostileMode()

    val pulls = Ref.make(0).assertSuccess
    val firstPullStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val stream = ChunkStream.eval(
      pulls
        .update(_ + 1)
        .flatMap(_ => firstPullStarted.succeed(()).eru)
        .map(_ =>
          ChunkStream.fromString("first") ++ ChunkStream.eval(
            pulls.update(_ + 1).flatMap(_ => gate.await.eru).map(_ => ChunkStream.Empty)
          )
        )
    )
    val handler: RequestHandler = req =>
      if req.uri.path == "/stream" then Eru.succeed(Response.ok(Body.Stream(Eru.succeed(stream), None)))
      else Eru.succeed(Response.ok(Body.text("ok")))

    try {
      withTlsH2Server(handler) { address =>
        withRawH2(address) { (_, out, in) =>
          sendRequest(out, 1, address, path = "/stream")
          out.flush()
          val frames = readFramesUntil(in)(f => f.streamId == 1 && f.frameType == FrameData)
          assertEquals(streamStatus(frames, 1), Some("200"), s"frames: ${describe(frames)}")
          waitUntil(3000, pulls.get.assertSuccess == 2)
          assertEquals(dataText(frames, 1), "first", s"frames: ${describe(frames)}")

          writeFrame(out, FrameRstStream, 0, 1, resetFramePayload())
          out.flush()
          sleepMillis(100)
          assertEquals(pulls.get.assertSuccess, 2, "RST must stop pulls")

          sendRequest(out, 3, address, path = "/fixed")
          out.flush()
          val rest = readFramesForStreams(in, out, Set(3))
          val all = frames ++ rest
          assert(
            !all.exists(f => f.frameType == FrameGoAway),
            s"single legitimate reset must not trigger GOAWAY; frames: ${describe(all)}"
          )
          assert(
            !all.exists(f => f.streamId == 1 && f.frameType == FrameRstStream),
            s"server must not answer RST_STREAM with RST_STREAM; frames: ${describe(all)}"
          )
          assertEquals(streamStatus(rest, 3), Some("200"), s"frames: ${describe(rest)}")
          assertEquals(dataText(rest, 3), "ok")
          assertEquals(pulls.get.assertSuccess, 2)
        }
      }
    } finally {
      val _ = gate.succeed(()).attempt.unsafeRunSync()
      ()
    }
  }
}
