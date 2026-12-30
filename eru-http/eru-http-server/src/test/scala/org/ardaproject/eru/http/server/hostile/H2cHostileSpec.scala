package org.ardaproject.eru.http.server.hostile

import java.io.{ByteArrayOutputStream, DataInputStream, EOFException, InputStream}
import java.net.{Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable.ListBuffer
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

/** Hostile coverage for plaintext prior-knowledge HTTP/2 (h2c).
  *
  * Covers stalled truncated prefaces with concurrent HTTP/1.1 and h2c availability, preface
  * byte-drip timing, malformed reserved-line prefixes, repeated mixed traffic, PROXY v2 hostile
  * interaction, frame-path flood/limit defenses, slow-consumer write timeouts, and HTTP/1.1
  * upgrade-smuggling attempts that must never switch protocols.
  */
class H2cHostileSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def munitTimeout: scala.concurrent.duration.Duration = 60.seconds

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

  private def assertResourceBounds(before: ResourceSnapshot, after: ResourceSnapshot, label: String): Unit = {
    val delta = after.minus(before)
    println(s"hostile $label delta: $delta")
    assert(
      delta.heapUsedBytes < 30L * 1024 * 1024,
      s"$label heap delta ${delta.heapUsedBytes / 1024 / 1024}MB exceeds bound. Baseline=$before After=$after"
    )
    assert(
      delta.threadCount <= 64,
      s"$label thread delta ${delta.threadCount} exceeds bound. Baseline=$before After=$after"
    )
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors < 10L,
        s"$label FD delta ${delta.openFileDescriptors} exceeds bound. Baseline=$before After=$after"
      )
    }
  }

  private def readAllUntilEof(socket: Socket): Array[Byte] = {
    val collected = new ByteArrayOutputStream()
    val buffer = new Array[Byte](4096)
    val in = socket.getInputStream
    var done = false
    while !done do {
      val n =
        try in.read(buffer)
        catch {
          case e: SocketTimeoutException => throw e
          case _: java.io.IOException => -1
        }
      if n < 0 then done = true
      else collected.write(buffer, 0, n)
    }
    collected.toByteArray
  }

  private def readHttp1StatusLine(in: InputStream): String = {
    val buf = new ByteArrayOutputStream()
    var prev = -1
    var done = false
    while !done do {
      val b = in.read()
      if b < 0 then done = true
      else if b == '\n' && prev == '\r' then done = true
      else {
        buf.write(b)
        prev = b
      }
    }
    val bytes = buf.toByteArray
    if bytes.nonEmpty && bytes.last == '\r' then new String(bytes, 0, bytes.length - 1, "ISO-8859-1")
    else new String(bytes, "ISO-8859-1")
  }

  private def readHttp1Response(in: InputStream): String = {
    val statusLine = readHttp1StatusLine(in)
    val headerLines = ListBuffer.empty[String]
    var line = readHttp1StatusLine(in)
    while line.nonEmpty do {
      headerLines += line
      line = readHttp1StatusLine(in)
    }
    val headers = headerLines.collect {
      case header if header.contains(":") =>
        val idx = header.indexOf(':')
        header.substring(0, idx).trim.toLowerCase(java.util.Locale.ROOT) -> header.substring(idx + 1).trim
    }.toMap
    val contentLength = headers.get("content-length").flatMap(_.toIntOption).getOrElse(0)
    val bodyBytes = new Array[Byte](contentLength)
    var offset = 0
    var remaining = contentLength
    while remaining > 0 do {
      val n = in.read(bodyBytes, offset, remaining)
      if n < 0 then remaining = 0
      else {
        offset += n
        remaining -= n
      }
    }
    val body = new String(bodyBytes, 0, offset, UTF_8)
    s"$statusLine\n$body"
  }

  private def h1Get(address: ServerAddress, path: String): String = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(4000)
      val out = socket.getOutputStream
      out.write(s"GET $path HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"))
      out.flush()
      new String(readAllUntilEof(socket), "ISO-8859-1")
    } finally Try(socket.close()): Unit
  }

  private def statusOf(frames: List[RawFrame], streamId: Int): Option[String] =
    frames
      .find(f => f.streamId == streamId && f.frameType == FrameHeaders)
      .map(decodeHeaders)
      .flatMap(_.collectFirst { case (":status", value) => value })

  private def h2cGetStatus(address: ServerAddress, path: String): Option[String] =
    withRawH2c(address) { (_, out, in) =>
      sendRequest(out, 1, address, path = path)
      out.flush()
      val frames = readFramesForStreams(in, out, Set(1))
      statusOf(frames, 1)
    }

  private def readUntilClose(in: DataInputStream, maxFrames: Int): (List[RawFrame], Boolean) = {
    val frames = ListBuffer.empty[RawFrame]
    var closed = false
    while !closed && frames.length < maxFrames do {
      try frames += readFrame(in)
      catch {
        case e: SocketTimeoutException => throw e
        case _: java.io.IOException => closed = true
      }
    }
    (frames.toList, closed)
  }

  private def readUntilGoawayAndClose(in: DataInputStream, maxFrames: Int = 512): (List[RawFrame], Boolean) =
    readUntilClose(in, maxFrames)

  private def frameBytes(frameType: Int, flags: Int, streamId: Int, payload: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    writeFrame(out, frameType, flags, streamId, payload)
    out.toByteArray
  }

  private def buildPreamble(src: String, dst: String, srcPort: Int, dstPort: Int): Array[Byte] = {
    val sig = ProxyProtocol.Signature
    val payload = new Array[Byte](12)
    val srcBytes = IpKey.parse(src).get.bytes
    val dstBytes = IpKey.parse(dst).get.bytes
    System.arraycopy(srcBytes, 0, payload, 0, 4)
    System.arraycopy(dstBytes, 0, payload, 4, 4)
    payload(8) = ((srcPort >>> 8) & 0xff).toByte
    payload(9) = (srcPort & 0xff).toByte
    payload(10) = ((dstPort >>> 8) & 0xff).toByte
    payload(11) = (dstPort & 0xff).toByte

    val out = new Array[Byte](16 + payload.length)
    System.arraycopy(sig, 0, out, 0, 12)
    out(12) = 0x21.toByte
    out(13) = 0x11.toByte
    out(14) = ((payload.length >>> 8) & 0xff).toByte
    out(15) = (payload.length & 0xff).toByte
    System.arraycopy(payload, 0, out, 16, payload.length)
    out
  }

  private def prefaceAndRequest(address: ServerAddress, streamId: Int, path: String): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    out.write(ClientPreface)
    writeFrame(out, FrameSettings, 0, 0, settingsPayload(Nil))
    writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, streamId, requestHeaderBlock(address, path = path))
    out.toByteArray
  }

  private def endlessChunks(chunk: Chunk): ChunkStream = {
    def loop(): ChunkStream =
      ChunkStream.eval(Eru.effect { Thread.sleep(1); () }.attempt.map(_ => ChunkStream.single(chunk) ++ loop()))
    loop()
  }

  test("stalled truncated h2c prefaces are bounded while concurrent h1 and h2c requests succeed") {
    requireHostileMode()

    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Text("ok")))
    val handle = startH2cServer(handler, _.withReadHeaderTimeout(500.millis).copy(maxConnections = 64))
    try {
      assertEquals(h1Get(handle.address, "/warm").take(12), "HTTP/1.1 200")
      assertEquals(h2cGetStatus(handle.address, "/warm"), Some("200"))
      sleepMillis(200)
      val baseline = ResourceSnapshot.capture()

      val prefixLengths = List(0, 1, 2, 3, 4, 5, 7, 8, 10, 12, 14, 15, 16, 17, 20, 23)
      val stalled = prefixLengths.map { length =>
        val socket = new Socket(handle.address.host, handle.address.port)
        try {
          socket.setSoTimeout(4000)
          val out = socket.getOutputStream
          if length > 0 then out.write(ClientPreface, 0, length)
          out.flush()
          val started = System.nanoTime()
          (socket, length, started)
        } catch {
          case e: Throwable =>
            Try(socket.close()): Unit
            throw e
        }
      }

      val h1Response = h1Get(handle.address, "/concurrent-h1")
      assert(h1Response.startsWith("HTTP/1.1 200"), s"concurrent h1 failed: ${h1Response.take(120)}")
      assert(h1Response.contains("ok"), s"concurrent h1 body missing: $h1Response")
      assertEquals(h2cGetStatus(handle.address, "/concurrent-h2c"), Some("200"))

      stalled.foreach { case (socket, length, started) =>
        try {
          val response = new String(readAllUntilEof(socket), "ISO-8859-1")
          val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
          assert(elapsedMillis < 3000L, s"stalled prefix length $length took ${elapsedMillis}ms")
          if response.nonEmpty then {
            assert(
              response.startsWith("HTTP/1.1 408"),
              s"prefix length $length must answer 408 or close; got: ${response.take(120)}"
            )
            assert(
              response.toLowerCase(java.util.Locale.ROOT).contains("connection: close"),
              s"prefix length $length expected Connection: close: $response"
            )
          }
          assert(!response.contains("HTTP/1.1 200"), s"stalled prefix length $length was served")
        } finally Try(socket.close()): Unit
      }

      sleepMillis(200)
      handle.shutdown()
      sleepMillis(300)
      val after = ResourceSnapshot.capture()
      assertResourceBounds(baseline, after, "stalled h2c prefaces")
    } finally handle.shutdown()
  }

  test("fragmented preface drip within the per-read deadline succeeds; a gap beyond it closes or answers 408") {
    requireHostileMode()

    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Text("ok")))
    val handle = startH2cServer(handler, _.withReadHeaderTimeout(500.millis))
    try {
      val drip = new Socket(handle.address.host, handle.address.port)
      try {
        drip.setSoTimeout(5000)
        val out = drip.getOutputStream
        ClientPreface.foreach { byte =>
          out.write(byte.toInt)
          out.flush()
          Thread.sleep(25)
        }
        writeFrame(out, FrameSettings, 0, 0, settingsPayload(Nil))
        writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, 1, requestHeaderBlock(handle.address))
        out.flush()
        val in = new DataInputStream(drip.getInputStream)
        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"drip frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "ok")
      } finally Try(drip.close()): Unit

      val gapped = new Socket(handle.address.host, handle.address.port)
      try {
        gapped.setSoTimeout(4000)
        val started = System.nanoTime()
        val out = gapped.getOutputStream
        out.write(ClientPreface, 0, 10)
        out.flush()
        Thread.sleep(900)
        val response = new String(readAllUntilEof(gapped), "ISO-8859-1")
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
        assert(elapsedMillis < 3000L, s"gapped drip took ${elapsedMillis}ms")
        assert(
          response.isEmpty || response.startsWith("HTTP/1.1 408"),
          s"gapped drip must close or answer 408; got: ${response.take(120)}"
        )
      } finally Try(gapped.close()): Unit

      val malformedSocket = new Socket(handle.address.host, handle.address.port)
      try {
        malformedSocket.setSoTimeout(4000)
        val out = malformedSocket.getOutputStream
        out.write("PRI * HTTP/2.0\r\nX".getBytes("US-ASCII"))
        out.flush()
        val response = new String(readAllUntilEof(malformedSocket), "ISO-8859-1")
        assert(response.startsWith("HTTP/1.1 400"), s"malformed reserved line must answer 400: ${response.take(120)}")
      } finally Try(malformedSocket.close()): Unit

      (1 to 3).foreach { round =>
        val h1 = h1Get(handle.address, s"/mixed-h1-$round")
        assert(h1.startsWith("HTTP/1.1 200"), s"round $round h1 failed: ${h1.take(120)}")
        assertEquals(h2cGetStatus(handle.address, s"/mixed-h2c-$round"), Some("200"), s"round $round h2c failed")
      }
    } finally handle.shutdown()
  }

  test("PROXY Required rejects preamble-less h2c without serving and stays within resource bounds") {
    requireHostileMode()

    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val handler: RequestHandler = req =>
      Eru.effectTotal { calls.incrementAndGet(): Unit }
        .flatMap(_ =>
          Eru.succeed(
            Response.ok(Body.Text(req.clientAddress.map(_.hostAddress).getOrElse("none")))
          )
        )
    val handle = startH2cServer(handler, _.withProxyProtocolMode(ProxyProtocolMode.Required))
    try {
      val warm = new Socket(handle.address.host, handle.address.port)
      try {
        warm.setSoTimeout(4000)
        val out = warm.getOutputStream
        out.write(buildPreamble("7.7.7.7", "10.0.0.1", 12345, handle.address.port))
        out.write(prefaceAndRequest(handle.address, 1, "/warm"))
        out.flush()
        val in = new DataInputStream(warm.getInputStream)
        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"warm frames: ${describe(frames)}")
      } finally Try(warm.close()): Unit
      calls.set(0)
      sleepMillis(200)
      val baseline = ResourceSnapshot.capture()

      (1 to 6).foreach { attempt =>
        val socket = new Socket(handle.address.host, handle.address.port)
        try {
          socket.setSoTimeout(3000)
          val out = socket.getOutputStream
          out.write(prefaceAndRequest(handle.address, 1, s"/reject-$attempt"))
          out.flush()
          val firstByte =
            try socket.getInputStream.read()
            catch { case _: java.io.IOException => -1 }
          assertEquals(firstByte, -1, s"attempt $attempt must be rejected without serving")
        } finally Try(socket.close()): Unit
      }
      assertEquals(calls.get(), 0, "preamble-less h2c clients must not reach the handler")

      sleepMillis(200)
      handle.shutdown()
      sleepMillis(300)
      val after = ResourceSnapshot.capture()
      assertResourceBounds(baseline, after, "required proxy h2c rejection")
    } finally handle.shutdown()
  }

  test("PROXY Optional replay seed works for h2c and malformed PROXY frames stay rejected within bounds") {
    requireHostileMode()

    val handler: RequestHandler = req =>
      Eru.succeed(
        Response.ok(Body.Text(req.clientAddress.map(a => s"${a.hostAddress}:${a.source}").getOrElse("none")))
      )
    val handle = startH2cServer(handler, _.withProxyProtocolMode(ProxyProtocolMode.Optional))
    try {
      assertEquals(h2cGetStatus(handle.address, "/warm"), Some("200"))
      sleepMillis(200)
      val baseline = ResourceSnapshot.capture()

      (1 to 4).foreach { _ =>
        assertEquals(h2cGetStatus(handle.address, "/replay"), Some("200"), "Optional replay seed must serve h2c")
      }

      (1 to 4).foreach { attempt =>
        val socket = new Socket(handle.address.host, handle.address.port)
        try {
          socket.setSoTimeout(3000)
          val badHeader = new Array[Byte](4)
          badHeader(0) = 0x11.toByte
          badHeader(1) = 0x11.toByte
          badHeader(2) = 0x00.toByte
          badHeader(3) = 0x00.toByte
          val out = socket.getOutputStream
          out.write(ProxyProtocol.Signature)
          out.write(badHeader)
          out.flush()
          val firstByte =
            try socket.getInputStream.read()
            catch { case _: java.io.IOException => -1 }
          assertEquals(firstByte, -1, s"malformed PROXY attempt $attempt must be rejected")
        } finally Try(socket.close()): Unit
      }

      sleepMillis(200)
      handle.shutdown()
      sleepMillis(300)
      val after = ResourceSnapshot.capture()
      assertResourceBounds(baseline, after, "optional proxy h2c interaction")
    } finally handle.shutdown()
  }

  test("PROXY Off treats PROXY-looking bytes on an h2c attempt as bad HTTP and never serves h2") {
    requireHostileMode()

    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val handler: RequestHandler = req =>
      Eru.effectTotal { calls.incrementAndGet(): Unit }
        .flatMap(_ => Eru.succeed(Response.ok(Body.Text(s"served:${req.uri.path}"))))
    val handle = startH2cServer(handler)
    try {
      (1 to 3).foreach { attempt =>
        val socket = new Socket(handle.address.host, handle.address.port)
        try {
          socket.setSoTimeout(3000)
          val out = socket.getOutputStream
          out.write(buildPreamble("1.2.3.4", "10.0.0.1", 12345, handle.address.port))
          out.write(prefaceAndRequest(handle.address, 1, s"/off-$attempt"))
          out.flush()
          val response = new String(readAllUntilEof(socket), "ISO-8859-1")
          assert(
            response.startsWith("HTTP/1.1 400"),
            s"Off mode must treat PROXY+h2c bytes as bad HTTP; got: ${response.take(120)}"
          )
          assert(!response.contains("served:"), s"Off mode must not serve the handler: $response")
        } finally Try(socket.close()): Unit
      }
      assertEquals(calls.get(), 0, "Off mode PROXY-looking bytes must not reach the handler")
    } finally handle.shutdown()
  }

  test("h2c SETTINGS and PING floods trip existing budgets with GOAWAY(ENHANCE_YOUR_CALM) and bounded resources") {
    requireHostileMode()

    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Text("ok")))
    val handle = startH2cServer(handler)
    try {
      assertEquals(h2cGetStatus(handle.address, "/warm"), Some("200"))
      sleepMillis(200)
      val baseline = ResourceSnapshot.capture()

      withRawH2c(handle.address) { (_, out, in) =>
        (1 to H2ServerConnection.SettingsBudget + 5).foreach(_ =>
          writeFrame(out, FrameSettings, 0, 0, settingsPayload(Nil))
        )
        out.flush()
        val (frames, closed) = readUntilGoawayAndClose(in)
        val goaway = frames.find(_.frameType == FrameGoAway)
        assert(goaway.isDefined, s"expected GOAWAY after SETTINGS flood; frames: ${describe(frames)}")
        assertEquals(goaway.flatMap(_.goAwayErrorCode), Some(H2ErrorCode.EnhanceYourCalm.value))
        assert(closed, "SETTINGS flood connection must close")
      }

      withRawH2c(handle.address) { (_, out, in) =>
        (1 to H2ServerConnection.PingBudget + 5).foreach { i =>
          val payload = Array[Byte](i.toByte, 1, 2, 3, 4, 5, 6, 7)
          writeFrame(out, FramePing, 0, 0, payload)
        }
        out.flush()
        val (frames, closed) = readUntilGoawayAndClose(in)
        val goaway = frames.find(_.frameType == FrameGoAway)
        assert(goaway.isDefined, s"expected GOAWAY after PING flood; frames: ${describe(frames)}")
        assertEquals(goaway.flatMap(_.goAwayErrorCode), Some(H2ErrorCode.EnhanceYourCalm.value))
        assert(closed, "PING flood connection must close")
        val pongs = frames.count(f => f.frameType == FramePing && (f.flags & FlagAck) != 0)
        assert(pongs <= H2ServerConnection.PingBudget + 2, s"too many PONGs: $pongs")
      }

      assertEquals(h2cGetStatus(handle.address, "/after-floods"), Some("200"))
      sleepMillis(200)
      handle.shutdown()
      sleepMillis(300)
      val after = ResourceSnapshot.capture()
      assertResourceBounds(baseline, after, "h2c settings and ping floods")
    } finally handle.shutdown()
  }

  test("h2c RST_STREAM flood across active request streams trips the reset budget with GOAWAY(ENHANCE_YOUR_CALM)") {
    requireHostileMode()

    val pulls = new java.util.concurrent.atomic.AtomicInteger(0)
    val handler: RequestHandler = _ =>
      Eru.succeed(
        Response.ok(
          Body.Stream(
            Eru.succeed(
              ChunkStream.eval(
                Eru.effectTotal { pulls.incrementAndGet(): Unit }.map(_ => ChunkStream.fromString("x"))
              )
            ),
            None
          )
        )
      )

    val handle = startH2cServer(handler, _.withGracefulShutdownTimeout(1.second))
    val streamCount = H2ServerConnection.ResetBudget + 5
    val streamIds = (0 until streamCount).map(i => 2 * i + 1).toList
    try {
      withRawH2c(handle.address, clientSettings = List((4, 0))) { (_, out, in) =>
        streamIds.foreach(id => sendRequest(out, id, handle.address, path = "/stream"))
        out.flush()

        val seenHeaders = scala.collection.mutable.Set.empty[Int]
        val opening = ListBuffer.empty[RawFrame]
        while seenHeaders.size < streamCount && opening.length < 1024 do {
          val frame = readFrame(in)
          opening += frame
          if frame.frameType == FrameHeaders && streamIds.contains(frame.streamId) then {
            assertEquals(statusOf(List(frame), frame.streamId), Some("200"))
            seenHeaders += frame.streamId
          }
          assert(
            frame.frameType != FrameGoAway && frame.frameType != FrameRstStream,
            s"opening streams must not fail; frames: ${describe(opening.toList)}"
          )
        }
        assertEquals(seenHeaders.size, streamCount, "all streaming streams must receive HEADERS")
        waitUntil(3000, pulls.get() == streamCount)

        streamIds.take(H2ServerConnection.ResetBudget).foreach { id =>
          writeFrame(out, FrameRstStream, 0, id, Array[Byte](0, 0, 0, H2ErrorCode.Cancel.value.toByte))
        }
        out.flush()

        val (frames, closed) = readUntilGoawayAndClose(in)
        val goaways = frames.filter(_.frameType == FrameGoAway)
        assertEquals(goaways.length, 1, s"expected one GOAWAY; frames: ${describe(frames)}")
        assertEquals(goaways.head.goAwayErrorCode, Some(H2ErrorCode.EnhanceYourCalm.value))
        assert(closed, "RST flood connection must close")
        assert(
          !frames.exists(f => f.frameType == FrameRstStream),
          s"server must not send RST_STREAM in reply to peer RST_STREAM; frames: ${describe(frames)}"
        )
      }
    } finally handle.shutdown()
  }

  test("h2c frame-size, header-list, and stream-exhaustion rejections keep existing HTTP/2 errors") {
    requireHostileMode()

    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val handler: RequestHandler = req =>
      if req.uri.path == "/hold" then gate.await.eru.map(_ => Response.ok(Body.Text("ok")))
      else Eru.succeed(Response.ok(Body.Text("ok")))

    val handle = startH2cServer(handler)
    try {
      withRawH2c(handle.address) { (_, out, in) =>
        val oversized = new Array[Byte](20000)
        writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, 1, oversized)
        out.flush()
        val (frames, closed) = readUntilGoawayAndClose(in)
        val goaway = frames.find(_.frameType == FrameGoAway)
        assert(goaway.isDefined, s"expected GOAWAY on oversized frame; frames: ${describe(frames)}")
        assertEquals(goaway.flatMap(_.goAwayErrorCode), Some(H2ErrorCode.FrameSizeError.value))
        assert(closed, "oversized frame connection must close")
      }

      withRawH2c(handle.address) { (_, out, in) =>
        writeFrame(out, FrameHeaders, FlagEndStream, 1, new Array[Byte](16384))
        (1 to 4).foreach(_ => writeFrame(out, 0x9, 0, 1, new Array[Byte](16384)))
        out.flush()
        val (frames, closed) = readUntilGoawayAndClose(in)
        val goaway = frames.find(_.frameType == FrameGoAway)
        assert(goaway.isDefined, s"expected GOAWAY on header-list overflow; frames: ${describe(frames)}")
        assertEquals(goaway.flatMap(_.goAwayErrorCode), Some(H2ErrorCode.CompressionError.value))
        assert(closed, "header-list overflow connection must close")
      }

      withRawH2c(handle.address) { (_, out, in) =>
        val streamIds = (1 to 130).map(i => 2 * i - 1).toList
        streamIds.foreach(id => sendRequest(out, id, handle.address, path = "/hold"))
        out.flush()
        val frames = ListBuffer.empty[RawFrame]
        var refused = 0
        while refused < 2 && frames.length < 400 do {
          val frame =
            try readFrame(in)
            catch { case _: EOFException => fail("connection closed before stream-exhaustion refusals") }
          frames += frame
          if frame.frameType == FrameRstStream && frame.rstErrorCode.contains(H2ErrorCode.RefusedStream.value) then
            refused += 1
        }
        assert(
          refused >= 2,
          s"expected RST_STREAM(REFUSED_STREAM) beyond maxConcurrentStreams; frames: ${describe(frames.toList)}"
        )
        gate.succeed(()).eru.assertSuccess
      }
    } finally handle.shutdown()
  }

  test("h2c malformed trailers and request-size caps keep existing rejection shapes; slow consumers recover") {
    requireHostileMode()

    val handler: RequestHandler = req =>
      req.body match {
        case stream: Body.Stream => stream.asString().attempt.map(_ => Response.ok(Body.Empty))
        case _ => Eru.succeed(Response.ok(Body.Empty))
      }

    val handle = startH2cServer(handler, _.withMaxRequestSize(64))
    try {
      withRawH2c(handle.address) { (_, out, in) =>
        sendRequest(out, 1, handle.address, method = "POST", path = "/trailers", endStream = false)
        writeFrame(out, FrameData, 0, 1, "body".getBytes(UTF_8))
        val blockedTrailer = literalHeader("content-length", "5")
        writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, 1, blockedTrailer)
        out.flush()
        val first = readFramesUntil(in, maxFrames = 64)(f =>
          f.streamId == 1 && (f.frameType == FrameRstStream || f.frameType == FrameHeaders) || f.frameType == FrameGoAway
        )
        val rst = first.find(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assert(rst.isDefined, s"expected RST_STREAM for malformed trailers; frames: ${describe(first)}")
        assertEquals(rst.flatMap(_.rstErrorCode), Some(H2ErrorCode.ProtocolError.value))
        assert(
          !first.exists(f => f.streamId == 1 && f.frameType == FrameHeaders),
          s"malformed trailers must not deliver a response; frames: ${describe(first)}"
        )

        sendRequest(out, 3, handle.address, method = "POST", path = "/cap", endStream = false)
        writeFrame(out, FrameData, 0, 3, new Array[Byte](100))
        out.flush()
        val second = readFramesUntil(in, maxFrames = 64)(f =>
          f.streamId == 3 && (f.frameType == FrameRstStream || f.frameType == FrameHeaders) || f.frameType == FrameGoAway
        )
        val capRst = second.find(f => f.streamId == 3 && f.frameType == FrameRstStream)
        assert(capRst.isDefined, s"expected RST_STREAM on request cap; frames: ${describe(second)}")
        assertEquals(capRst.flatMap(_.rstErrorCode), Some(H2ErrorCode.EnhanceYourCalm.value))
        assert(
          !second.exists(f => f.streamId == 3 && f.frameType == FrameHeaders),
          s"over-cap request must not receive response HEADERS; frames: ${describe(second)}"
        )
      }
    } finally handle.shutdown()

    val slowHandler: RequestHandler = req =>
      if req.uri.path == "/stream" then
        Eru.succeed(
          Response.ok(
            Body
              .Stream(Eru.succeed(ChunkStream.fromString("first") ++ endlessChunks(Chunk.fromString("p" * 4096))), None)
          )
        )
      else Eru.succeed(Response.ok(Body.Text("ok")))

    val slowHandle =
      startH2cServer(slowHandler, _.withResponseWriteTimeout(300.millis).withGracefulShutdownTimeout(1.second))
    try {
      assertEquals(h2cGetStatus(slowHandle.address, "/warm"), Some("200"))
      sleepMillis(200)
      val baseline = ResourceSnapshot.capture()

      withRawH2c(slowHandle.address, clientSettings = List((4, 0))) { (_, out, in) =>
        sendRequest(out, 1, slowHandle.address, path = "/stream")
        out.flush()
        val (frames, closed) = readUntilGoawayAndClose(in)
        val goaway = frames.find(_.frameType == FrameGoAway)
        assert(goaway.isDefined, s"expected GOAWAY on slow-consumer timeout; frames: ${describe(frames)}")
        assertEquals(goaway.flatMap(_.goAwayErrorCode), Some(H2ErrorCode.NoError.value))
        assert(closed, "slow-consumer connection must close")
      }

      assertEquals(h2cGetStatus(slowHandle.address, "/fresh"), Some("200"), "fresh h2c connection must succeed")
      sleepMillis(200)
      slowHandle.shutdown()
      sleepMillis(300)
      val after = ResourceSnapshot.capture()
      assertResourceBounds(baseline, after, "h2c slow consumer timeout")
    } finally slowHandle.shutdown()
  }

  test("h2c upgrade-smuggling attempts never switch protocols and never desynchronize pipelined HTTP/1.1") {
    requireHostileMode()

    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val handler: RequestHandler = req =>
      req.body match {
        case stream: Body.Stream =>
          stream
            .asString()
            .map(body => Response.ok(Body.Text(s"${req.method.value}:${req.uri.path}:$body")))
        case Body.Empty =>
          Eru.effectTotal { calls.incrementAndGet(): Unit }
            .map(_ => Response.ok(Body.Text(s"${req.method.value}:${req.uri.path}:")))
        case t: Body.Text =>
          Eru.effectTotal { calls.incrementAndGet(): Unit }
            .map(_ => Response.ok(Body.Text(s"${req.method.value}:${req.uri.path}:${t.value}")))
        case b: Body.Binary =>
          Eru.effectTotal { calls.incrementAndGet(): Unit }
            .map(_ => Response.ok(Body.Text(s"${req.method.value}:${req.uri.path}:${b.asString().length}")))
        case _ =>
          Eru.effectTotal { calls.incrementAndGet(): Unit }
            .map(_ => Response.ok(Body.Text(s"${req.method.value}:${req.uri.path}:")))
      }

    val handle = startH2cServer(handler)
    try {
      def readPipelined(socket: Socket): (String, String) = {
        val in = socket.getInputStream
        val firstStatus = readHttp1Response(in)
        val secondStatus = readHttp1Response(in)
        (firstStatus, secondStatus)
      }

      (1 to 3).foreach { round =>
        val socket = new Socket(handle.address.host, handle.address.port)
        try {
          socket.setSoTimeout(4000)
          val out = socket.getOutputStream
          out.write(
            (
              "GET /upgrade HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Connection: Upgrade, HTTP2-Settings\r\n" +
                "Upgrade: h2c\r\n" +
                "HTTP2-Settings: AAMAAABkAAQAAP__\r\n" +
                "\r\n" +
                "GET /after HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
            ).getBytes("ISO-8859-1")
          )
          out.flush()
          val (first, second) = readPipelined(socket)
          assert(first.startsWith("HTTP/1.1 200"), s"round $round first response: $first")
          assert(second.startsWith("HTTP/1.1 200"), s"round $round follow-up response: $second")
          assert(!first.contains("101"), s"round $round must not emit 101: $first")
        } finally Try(socket.close()): Unit

        val binarySocket = new Socket(handle.address.host, handle.address.port)
        try {
          binarySocket.setSoTimeout(4000)
          val out = binarySocket.getOutputStream
          out.write(
            (
              "POST /upgrade HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Connection: Upgrade, HTTP2-Settings\r\n" +
                "Upgrade: h2c\r\n" +
                "HTTP2-Settings: AAMAAABkAAQAAP__\r\n" +
                "Content-Length: 9\r\n" +
                "\r\n"
            ).getBytes("ISO-8859-1")
          )
          out.write(frameBytes(FrameSettings, 0, 0, Array.emptyByteArray))
          out.write("GET /after HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("ISO-8859-1"))
          out.flush()
          val (first, second) = readPipelined(binarySocket)
          assert(first.startsWith("HTTP/1.1 200"), s"round $round binary first response: $first")
          assert(second.startsWith("HTTP/1.1 200"), s"round $round binary follow-up response: $second")
        } finally Try(binarySocket.close()): Unit

        val before = calls.get()
        val smuggling = new Socket(handle.address.host, handle.address.port)
        try {
          smuggling.setSoTimeout(4000)
          val out = smuggling.getOutputStream
          out.write(
            (
              "POST /smuggle HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Connection: Upgrade, HTTP2-Settings\r\n" +
                "Upgrade: h2c\r\n" +
                "HTTP2-Settings: AAMAAABkAAQAAP__\r\n" +
                "Content-Length: 5\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n" +
                "5\r\nHELLO\r\n0\r\n\r\n" +
                "GET /after HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
            ).getBytes("ISO-8859-1")
          )
          out.flush()
          val response = new String(readAllUntilEof(smuggling), "ISO-8859-1")
          assert(response.startsWith("HTTP/1.1 400"), s"round $round smuggling response: ${response.take(120)}")
          assert(!response.contains("HTTP/1.1 200"), s"round $round follow-up must not be served: $response")
          assert(!response.contains("101 Switching Protocols"), s"round $round must not switch protocols")
        } finally Try(smuggling.close()): Unit
        assertEquals(calls.get(), before, s"round $round smuggling must not reach the handler")
      }
    } finally handle.shutdown()
  }
}
