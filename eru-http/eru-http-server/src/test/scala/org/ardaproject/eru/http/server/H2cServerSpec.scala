package org.ardaproject.eru.http.server

import munit.FunSuite

import java.io.{ByteArrayOutputStream, DataInputStream, EOFException, InputStream}
import java.net.{Socket, SocketTimeoutException}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.H2ErrorCode
import org.ardaproject.eru.http.server.H2StreamingTestSupport.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** Non-hostile integration tests for plaintext prior-knowledge HTTP/2 (h2c).
  *
  * Covers coexistence with HTTP/1.1 on one plaintext listener, fragmented and single-write
  * prefaces, the reserved `PRI` request-line handling, malformed and truncated preface bounds,
  * `enableHttp2 = false`, PROXY v2 composition, governance and shutdown, reuse of the existing
  * HTTP/2 stack (streaming, trailers, body streaming, HEAD/bodyless, request cap, response write
  * timeout), and non-upgrade of HTTP/1.1 `Upgrade: h2c` requests.
  */
class H2cServerSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def munitTimeout: scala.concurrent.duration.Duration = 30.seconds

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private final case class Http1Response(
    statusLine: String,
    status: Int,
    headers: Map[String, String],
    body: String
  ) {
    def connectionClose: Boolean = headers.get("connection").exists(_.equalsIgnoreCase("close"))
  }

  private def await(effect: Eru[Nothing, Unit], timeout: Duration = Duration.ofSeconds(5)): Unit =
    effect.timeout(timeout).assertSuccess

  private def sleepMillis(millis: Long): Unit = {
    val _ = Eru.effect { Thread.sleep(millis); () }.attempt.unsafeRunSync()
  }

  private def waitUntil(timeoutMillis: Long, condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
    while !condition && System.nanoTime() < deadline do Thread.sleep(2L)
    assert(condition, s"condition not reached within ${timeoutMillis}ms")
  }

  private def bodyAsString(body: Body): Eru[HttpError, String] = body match {
    case Body.Empty => Eru.succeed("")
    case t: Body.Text => Eru.succeed(t.value)
    case b: Body.Binary => Eru.succeed(b.asString())
    case s: Body.Stream => s.asString()
    case s: Body.StreamWithTrailers => s.asString()
  }

  private def readLine(in: InputStream): String = {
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

  private def readHttp1Response(in: InputStream): Http1Response = {
    val statusLine = readLine(in)
    val headerLines = scala.collection.mutable.ListBuffer.empty[String]
    var line = readLine(in)
    while line.nonEmpty do {
      headerLines += line
      line = readLine(in)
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
    val parts = statusLine.split(" ", 3)
    val status = if parts.length >= 2 then parts(1).toIntOption.getOrElse(0) else 0
    Http1Response(statusLine, status, headers, new String(bodyBytes, 0, offset, UTF_8))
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

  private def rawRequest(
    address: ServerAddress,
    bytes: Array[Byte],
    timeoutMillis: Int = 3000
  ): (String, Long) = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(timeoutMillis)
      val started = System.nanoTime()
      val out = socket.getOutputStream
      out.write(bytes)
      out.flush()
      val response = readAllUntilEof(socket)
      val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
      (new String(response, "ISO-8859-1"), elapsedMillis)
    } finally Try(socket.close()): Unit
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

  private def prefaceWithRequest(
    address: ServerAddress,
    streamId: Int,
    method: String = "GET",
    path: String = "/"
  ): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    out.write(ClientPreface)
    writeFrame(out, FrameSettings, 0, 0, settingsPayload(Nil))
    val flags = FlagEndHeaders | FlagEndStream
    writeFrame(out, FrameHeaders, flags, streamId, requestHeaderBlock(address, method, path))
    out.toByteArray
  }

  private def statusOf(frames: List[RawFrame], streamId: Int): Option[String] =
    frames
      .find(f => f.streamId == streamId && f.frameType == FrameHeaders)
      .map(decodeHeaders)
      .flatMap(_.collectFirst { case (":status", value) => value })

  private def headerValue(frames: List[RawFrame], streamId: Int, name: String): Option[String] =
    frames
      .find(f => f.streamId == streamId && f.frameType == FrameHeaders)
      .map(decodeHeaders)
      .flatMap(_.collectFirst { case (field, value) if field == name => value })

  private def h2cSimpleGet(
    address: ServerAddress,
    path: String,
    clientSettings: List[(Int, Int)] = Nil
  ): (List[RawFrame], String) =
    withRawH2c(address, clientSettings) { (_, out, in) =>
      sendRequest(out, 1, address, path = path)
      out.flush()
      val frames = readFramesForStreams(in, out, Set(1))
      (frames, dataText(frames, 1))
    }

  private def readFramesUntilEof(in: DataInputStream, maxFrames: Int = 64): List[RawFrame] = {
    val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
    var done = false
    while !done && frames.length < maxFrames do {
      try frames += readFrame(in)
      catch {
        case e: SocketTimeoutException => throw e
        case _: EOFException => done = true
        case e: java.io.IOException => throw new AssertionError(s"expected clean EOF, got: ${e.getMessage}")
      }
    }
    assert(done, s"connection did not close within $maxFrames frames; frames: ${describe(frames.toList)}")
    frames.toList
  }

  test("plaintext listener with h2c enabled serves h2c GET and POST and an ordinary HTTP/1.1 GET and POST") {
    val handler: RequestHandler = req =>
      bodyAsString(req.body).flatMap { body =>
        val text =
          if req.method == Method.POST then s"method=${req.method.value};body=$body"
          else s"method=${req.method.value};path=${req.uri.path}"
        Eru.succeed(Response.ok(Body.Text(text)))
      }

    withH2cServer(handler) { address =>
      withRawH2c(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/hello")
        out.flush()
        val getFrames = readFramesForStreams(in, out, Set(1))
        assert(
          getFrames.exists(f => f.frameType == FrameSettings && (f.flags & FlagAck) == 0),
          s"expected server SETTINGS; frames: ${describe(getFrames)}"
        )
        assert(
          getFrames.exists(f => f.frameType == FrameSettings && (f.flags & FlagAck) != 0),
          s"expected SETTINGS ACK; frames: ${describe(getFrames)}"
        )
        assertEquals(statusOf(getFrames, 1), Some("200"), s"frames: ${describe(getFrames)}")
        assertEquals(dataText(getFrames, 1), "method=GET;path=/hello")

        sendRequest(out, 3, address, method = "POST", path = "/echo", endStream = false)
        writeFrame(out, FrameData, FlagEndStream, 3, "payload".getBytes(UTF_8))
        out.flush()
        val postFrames = readFramesForStreams(in, out, Set(3))
        assertEquals(statusOf(postFrames, 3), Some("200"), s"frames: ${describe(postFrames)}")
        assertEquals(dataText(postFrames, 3), "method=POST;body=payload")
      }

      val base = s"http://${address.host}:${address.port}"
      val h1Get = SimpleHttpClient.get(s"$base/hello", connectionClose = true)
      assertEquals(h1Get.status, 200)
      assertEquals(h1Get.body, "method=GET;path=/hello")

      val h1Post = SimpleHttpClient.post(s"$base/echo", "h1-body", connectionClose = true)
      assertEquals(h1Post.status, 200)
      assertEquals(h1Post.body, "method=POST;body=h1-body")
    }
  }

  test("fragmented preface (including one-byte and 16-byte splits) and single-write preface with frames are served") {
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Text("ok")))

    withH2cServer(handler) { address =>
      val oneByteFragments = {
        val socket = new Socket(address.host, address.port)
        try {
          socket.setSoTimeout(5000)
          val out = socket.getOutputStream
          ClientPreface.foreach { byte =>
            out.write(byte.toInt)
            out.flush()
          }
          writeFrame(out, FrameSettings, 0, 0, settingsPayload(Nil))
          writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, 1, requestHeaderBlock(address))
          out.flush()
          val in = new DataInputStream(socket.getInputStream)
          val frames = readFramesForStreams(in, out, Set(1))
          assertEquals(statusOf(frames, 1), Some("200"), s"one-byte fragments: ${describe(frames)}")
          assertEquals(dataText(frames, 1), "ok")
        } finally Try(socket.close()): Unit
      }
      val _ = oneByteFragments

      val splitAfterRequestLine = {
        val socket = new Socket(address.host, address.port)
        try {
          socket.setSoTimeout(5000)
          val out = socket.getOutputStream
          out.write(ClientPreface, 0, 16)
          out.flush()
          out.write(ClientPreface, 16, ClientPreface.length - 16)
          writeFrame(out, FrameSettings, 0, 0, settingsPayload(Nil))
          writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, 1, requestHeaderBlock(address))
          out.flush()
          val in = new DataInputStream(socket.getInputStream)
          val frames = readFramesForStreams(in, out, Set(1))
          assertEquals(statusOf(frames, 1), Some("200"), s"split after 16 bytes: ${describe(frames)}")
          assertEquals(dataText(frames, 1), "ok")
        } finally Try(socket.close()): Unit
      }
      val _ = splitAfterRequestLine

      val singleWrite = {
        val socket = new Socket(address.host, address.port)
        try {
          socket.setSoTimeout(5000)
          val out = socket.getOutputStream
          out.write(prefaceWithRequest(address, 1))
          out.flush()
          val in = new DataInputStream(socket.getInputStream)
          val frames = readFramesForStreams(in, out, Set(1))
          assertEquals(statusOf(frames, 1), Some("200"), s"single write: ${describe(frames)}")
          assertEquals(dataText(frames, 1), "ok")
        } finally Try(socket.close()): Unit
      }
      val _ = singleWrite
    }
  }

  test("an ordinary HTTP/1.1 PRI method stays on HTTP/1.1 and never produces h2 frames") {
    val observedMethod = new AtomicReference[String]("")
    val handler: RequestHandler = req =>
      Eru.effectTotal { observedMethod.set(req.method.value): Unit }
        .flatMap(_ => Eru.succeed(Response.ok(Body.Text(s"method=${req.method.value}"))))

    withH2cServer(handler) { address =>
      val (response, _) = rawRequest(
        address,
        "PRI / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("US-ASCII")
      )
      assert(response.startsWith("HTTP/1.1 200"), s"expected HTTP/1.1 200, got: ${response.take(120)}")
      assert(response.contains("method=PRI"), s"handler must receive PRI; got: $response")
      assertEquals(observedMethod.get(), "PRI")
    }
  }

  test("malformed and truncated prefaces close or answer 400/408 within readHeaderTimeout and never hang") {
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Text("ok")))
    val cfg: HttpServerConfig => HttpServerConfig = _.withReadHeaderTimeout(400.millis)

    withH2cServer(handler, cfg) { address =>
      val eofSocket = new Socket(address.host, address.port)
      try {
        eofSocket.setSoTimeout(3000)
        val started = System.nanoTime()
        val out = eofSocket.getOutputStream
        out.write(ClientPreface, 0, 10)
        out.flush()
        eofSocket.shutdownOutput()
        val outcome =
          try eofSocket.getInputStream.read()
          catch { case _: java.io.IOException => -1 }
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
        assertEquals(outcome, -1, "EOF during preface prefix must close without a response")
        assert(elapsedMillis < 2500L, s"EOF close took ${elapsedMillis}ms")
      } finally Try(eofSocket.close()): Unit

      val stallSocket = new Socket(address.host, address.port)
      try {
        stallSocket.setSoTimeout(3000)
        val started = System.nanoTime()
        val out = stallSocket.getOutputStream
        out.write(ClientPreface, 0, 10)
        out.flush()
        val response = new String(readAllUntilEof(stallSocket), "ISO-8859-1")
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
        assert(
          response.startsWith("HTTP/1.1 408"),
          s"expected 408 on stalled partial preface, got: ${response.take(120)}"
        )
        assert(
          response.toLowerCase(java.util.Locale.ROOT).contains("connection: close"),
          s"expected Connection: close: $response"
        )
        assert(elapsedMillis < 2500L, s"stalled preface close took ${elapsedMillis}ms")
      } finally Try(stallSocket.close()): Unit

      val malformed = "PRI * HTTP/2.0\r\nX".getBytes("US-ASCII")
      val (malformedResponse, _) = rawRequest(address, malformed)
      assert(
        malformedResponse.startsWith("HTTP/1.1 400"),
        s"expected 400 for malformed preface, got: ${malformedResponse.take(120)}"
      )
      assert(
        malformedResponse.toLowerCase(java.util.Locale.ROOT).contains("connection: close"),
        s"expected Connection: close: $malformedResponse"
      )
      assert(!malformedResponse.contains("SM\r\n"), "malformed preface must not be routed to HTTP/2")
    }
  }

  test("full h2c preface without a SETTINGS frame closes within readHeaderTimeout and later requests succeed") {
    val calls = new AtomicInteger(0)
    val handler: RequestHandler =
      _ => Eru.effectTotal { calls.incrementAndGet(): Unit }.map(_ => Response.ok(Body.Text("ok")))

    withH2cServer(handler, _.withReadHeaderTimeout(400.millis)) { address =>
      val socket = new Socket(address.host, address.port)
      try {
        socket.setSoTimeout(3000)
        val started = System.nanoTime()
        val out = socket.getOutputStream
        out.write(ClientPreface)
        out.flush()
        val frames = readFramesUntilEof(new DataInputStream(socket.getInputStream))
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
        println(s"full-preface stall close elapsed=${elapsedMillis}ms frames=${describe(frames)}")
        assert(elapsedMillis < 2500L, s"full-preface stall close took ${elapsedMillis}ms")
        assert(
          frames.forall(f => f.frameType == FrameSettings && f.streamId == 0 && (f.flags & FlagAck) == 0),
          s"full-preface stall must not serve a request; frames: ${describe(frames)}"
        )
        assertEquals(calls.get(), 0, "no request may reach the handler without a SETTINGS frame")
      } finally Try(socket.close()): Unit

      val h1 = SimpleHttpClient.get(s"http://${address.host}:${address.port}/after-stall-h1", connectionClose = true)
      assertEquals(h1.status, 200, s"h1 after full-preface stall: ${h1.status}")
      val (frames, body) = h2cSimpleGet(address, "/after-stall-h2c")
      assertEquals(statusOf(frames, 1), Some("200"), s"h2c after full-preface stall: ${describe(frames)}")
      assertEquals(body, "ok")
    }
  }

  test("plaintext peer GOAWAY answers one GOAWAY(NoError), closes cleanly, and a fresh h2c connection succeeds") {
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Text("ok")))
    val peerCode = H2ErrorCode.ProtocolError.value

    withH2cServer(handler) { address =>
      withRawH2c(address) { (_, out, in) =>
        val goawayPayload = ByteBuffer.allocate(8).putInt(0).putInt(peerCode).array()
        writeFrame(out, FrameGoAway, 0, 0, goawayPayload)
        writeFrame(out, FramePing, 0, 0, Array[Byte]('h', '2', 'c', 'g', 'o', 'a', 'w', 'y'))
        out.flush()

        val frames = readFramesUntilEof(in)
        println(s"plaintext peer GOAWAY frames=${describe(frames)}")
        val goaways = frames.filter(_.frameType == FrameGoAway)
        assertEquals(goaways.length, 1, s"expected one server GOAWAY; frames: ${describe(frames)}")
        assertEquals(goaways.head.goAwayErrorCode, Some(H2ErrorCode.NoError.value))
        assert(
          goaways.head.goAwayErrorCode != Some(peerCode),
          s"server must not echo the peer GOAWAY code; frames: ${describe(frames)}"
        )
        assert(
          !frames.exists(_.frameType == FrameRstStream),
          s"peer GOAWAY must not produce RST_STREAM; frames: ${describe(frames)}"
        )
      }

      val (freshFrames, freshBody) = h2cSimpleGet(address, "/fresh-after-goaway")
      assertEquals(statusOf(freshFrames, 1), Some("200"), s"fresh h2c connection: ${describe(freshFrames)}")
      assertEquals(freshBody, "ok")
    }
  }

  test("unrelated garbage keeps the existing HTTP/1.1 parse-error behavior") {
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Text("ok")))
    withH2cServer(handler) { address =>
      val (response, _) =
        rawRequest(address, "GE@T / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"))
      assert(response.startsWith("HTTP/1.1 400"), s"expected HTTP/1.1 400, got: ${response.take(120)}")
      assert(
        response.toLowerCase(java.util.Locale.ROOT).contains("connection: close"),
        s"expected Connection: close: $response"
      )
    }
  }

  test("enableHttp2 = false rejects the full h2c preface with 400 and keeps HTTP/1.1 and PRI serving") {
    val handler: RequestHandler = req => Eru.succeed(Response.ok(Body.Text(s"method=${req.method.value}")))

    withH2cServer(handler, _.withHttp2(false)) { address =>
      val prefaceBytes = prefaceWithRequest(address, 1)
      val (rejection, _) = rawRequest(address, prefaceBytes)
      assert(rejection.startsWith("HTTP/1.1 400"), s"expected HTTP/1.1 400, got: ${rejection.take(120)}")
      assert(
        rejection.toLowerCase(java.util.Locale.ROOT).contains("connection: close"),
        s"expected Connection: close: $rejection"
      )
      assert(!rejection.startsWith("PRI") && !rejection.startsWith("HTTP/2"), "no h2 frames may be written")

      val h1 = SimpleHttpClient.get(s"http://${address.host}:${address.port}/h1", connectionClose = true)
      assertEquals(h1.status, 200)
      assertEquals(h1.body, "method=GET")

      val (priResponse, _) = rawRequest(
        address,
        "PRI / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("US-ASCII")
      )
      assert(
        priResponse.startsWith("HTTP/1.1 200"),
        s"PRI / HTTP/1.1 must stay HTTP/1.1; got: ${priResponse.take(120)}"
      )
      assert(priResponse.contains("method=PRI"), s"expected PRI method; got: $priResponse")
    }
  }

  test("PROXY v2 Required composes with h2c and uses the preamble client address") {
    val handler: RequestHandler = req =>
      Eru.succeed(
        Response.ok(
          Body.Text(req.clientAddress.map(a => s"${a.hostAddress}:${a.source}").getOrElse("none"))
        )
      )
    val configure: HttpServerConfig => HttpServerConfig = _.withProxyProtocolMode(ProxyProtocolMode.Required)

    withH2cServer(handler, configure) { address =>
      val socket = new Socket(address.host, address.port)
      try {
        socket.setSoTimeout(5000)
        val out = socket.getOutputStream
        out.write(buildPreamble("9.9.9.9", "10.0.0.1", 12345, address.port))
        out.write(prefaceWithRequest(address, 1, path = "/proxied"))
        out.flush()
        val in = new DataInputStream(socket.getInputStream)
        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "9.9.9.9:ProxyProtocol")
      } finally Try(socket.close()): Unit

      val noPreamble = new Socket(address.host, address.port)
      try {
        noPreamble.setSoTimeout(3000)
        val out = noPreamble.getOutputStream
        out.write(prefaceWithRequest(address, 1))
        out.flush()
        val firstByte =
          try noPreamble.getInputStream.read()
          catch { case _: java.io.IOException => -1 }
        assertEquals(firstByte, -1, "Required mode must reject preamble-less h2c without serving")
      } finally Try(noPreamble.close()): Unit
    }
  }

  test("PROXY v2 Optional replays the 12-byte seed for h2c, serves with a preamble, and rejects malformed frames") {
    val handler: RequestHandler = req =>
      Eru.succeed(
        Response.ok(
          Body.Text(req.clientAddress.map(a => s"${a.hostAddress}:${a.source}").getOrElse("none"))
        )
      )
    val configure: HttpServerConfig => HttpServerConfig = _.withProxyProtocolMode(ProxyProtocolMode.Optional)

    withH2cServer(handler, configure) { address =>
      withRawH2c(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/optional")
        out.flush()
        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"replay seed frames: ${describe(frames)}")
        assert(dataText(frames, 1).endsWith(":TcpPeer"), s"expected TCP peer source, got: ${dataText(frames, 1)}")
      }

      val socket = new Socket(address.host, address.port)
      try {
        socket.setSoTimeout(5000)
        val out = socket.getOutputStream
        out.write(buildPreamble("8.8.8.8", "10.0.0.1", 12345, address.port))
        out.write(prefaceWithRequest(address, 1, path = "/optional-proxied"))
        out.flush()
        val in = new DataInputStream(socket.getInputStream)
        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"proxied frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "8.8.8.8:ProxyProtocol")
      } finally Try(socket.close()): Unit

      val malformed = new Socket(address.host, address.port)
      try {
        malformed.setSoTimeout(3000)
        val badHeader = new Array[Byte](4)
        badHeader(0) = 0x11.toByte // version 1, invalid
        badHeader(1) = 0x11.toByte
        badHeader(2) = 0x00.toByte
        badHeader(3) = 0x00.toByte
        val out = malformed.getOutputStream
        out.write(ProxyProtocol.Signature)
        out.write(badHeader)
        out.flush()
        val firstByte =
          try malformed.getInputStream.read()
          catch { case _: java.io.IOException => -1 }
        assertEquals(firstByte, -1, "malformed PROXY frame must be rejected before h2c routing")
      } finally Try(malformed.close()): Unit
    }
  }

  test("PROXY v2 Off serves h2c and keeps PROXY-looking bytes on the HTTP/1.1 400 path") {
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Text("ok")))

    withH2cServer(handler) { address =>
      withRawH2c(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/off")
        out.flush()
        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"Off h2c frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "ok")
      }

      val socket = new Socket(address.host, address.port)
      try {
        socket.setSoTimeout(3000)
        val out = socket.getOutputStream
        out.write(buildPreamble("1.2.3.4", "10.0.0.1", 12345, address.port))
        out.write(prefaceWithRequest(address, 1))
        out.flush()
        val response = new String(readAllUntilEof(socket), "ISO-8859-1")
        assert(
          response.startsWith("HTTP/1.1 400"),
          s"Off mode must reject PROXY bytes as bad HTTP; got: ${response.take(120)}"
        )
      } finally Try(socket.close()): Unit
    }
  }

  test("per-IP request rate limit returns 429 on h2c and connection permits release on h2c close") {
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Text("ok")))
    val rateConfig: HttpServerConfig => HttpServerConfig = _.withPerIpGovernance(true)
      .withMaxConnectionsPerIp(100)
      .withAcceptRatePerIp(ratePerSec = 1000, burst = 1000)
      .withRequestRatePerIp(ratePerSec = 1, burst = 1)

    withH2cServer(handler, rateConfig) { address =>
      withRawH2c(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/first")
        out.flush()
        val first = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(first, 1), Some("200"), s"first request frames: ${describe(first)}")

        sendRequest(out, 3, address, path = "/second")
        out.flush()
        val second = readFramesForStreams(in, out, Set(3))
        assertEquals(statusOf(second, 3), Some("429"), s"second request frames: ${describe(second)}")
        assert(headerValue(second, 3, "retry-after").isDefined, s"expected Retry-After on 429: ${describe(second)}")
      }
    }

    val permitConfig: HttpServerConfig => HttpServerConfig = _.withPerIpGovernance(true)
      .copy(maxConnections = 1)
      .withMaxConnectionsPerIp(1)
      .withAcceptRatePerIp(ratePerSec = 1000, burst = 1000)
      .withRequestRatePerIp(ratePerSec = 1000, burst = 1000)

    withH2cServer(handler, permitConfig) { address =>
      val first = openRawH2c(address)
      try {
        sendRequest(first._2, 1, address, path = "/one")
        first._2.flush()
        val frames = readFramesForStreams(first._3, first._2, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"first connection frames: ${describe(frames)}")
      } finally Try(first._1.close()): Unit

      var succeeded = false
      val deadline = System.nanoTime() + 3_000_000_000L
      while !succeeded && System.nanoTime() < deadline do {
        val attempt =
          try {
            val (socket, out, in) = openRawH2c(address)
            try {
              sendRequest(out, 1, address, path = "/two")
              out.flush()
              val frames = readFramesForStreams(in, out, Set(1))
              statusOf(frames, 1) == Some("200")
            } finally Try(socket.close()): Unit
          } catch {
            case _: Exception => false
          }
        if attempt then succeeded = true
        else sleepMillis(50)
      }
      assert(succeeded, "connection permit and per-IP counter must release after an h2c connection closes")
    }
  }

  test("shutdown with an active h2c request and an idle h2c connection closes sockets and drains within bounds") {
    val pullStarted = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val gate = Promise.make[Nothing, Unit](using runtime).assertSuccess
    val finalizerRan = Promise.make[Nothing, Unit](using runtime).assertSuccess

    val blockedPull: Eru[Nothing, ChunkStream] =
      pullStarted
        .succeed(())
        .eru
        .map(_ => ())
        .flatMap(_ => gate.await.eru)
        .ensure(finalizerRan.succeed(()).eru.map(_ => ()))
        .flatMap(_ => Eru.succeed(ChunkStream.fromString("never")))

    val handler: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(ChunkStream.eval(blockedPull)), None)))

    val handle = startH2cServer(handler, _.withGracefulShutdownTimeout(2.seconds))
    val active = new Socket(handle.address.host, handle.address.port)
    val idle = new Socket(handle.address.host, handle.address.port)
    try {
      active.setSoTimeout(4000)
      idle.setSoTimeout(4000)
      val out = active.getOutputStream
      out.write(ClientPreface)
      writeFrame(out, FrameSettings, 0, 0, settingsPayload(Nil))
      sendRequest(out, 1, handle.address, path = "/stream")
      out.flush()
      await(pullStarted.await.eru)

      val idleOut = idle.getOutputStream
      idleOut.write(ClientPreface)
      writeFrame(idleOut, FrameSettings, 0, 0, settingsPayload(Nil))
      idleOut.flush()
      sleepMillis(100)

      val started = System.nanoTime()
      handle.shutdown()
      val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
      await(finalizerRan.await.eru, Duration.ofMillis(1000))
      assert(elapsedMillis < 2500L, s"shutdown took ${elapsedMillis}ms with gracefulShutdownTimeout 2s")

      val activeClosed =
        try {
          readAllUntilEof(active)
          true
        } catch {
          case _: SocketTimeoutException => false
          case _: java.io.IOException => true
        }
      val idleClosed =
        try {
          readAllUntilEof(idle)
          true
        } catch {
          case _: SocketTimeoutException => false
          case _: java.io.IOException => true
        }
      assert(activeClosed, "active h2c socket must close on shutdown")
      assert(idleClosed, "idle h2c socket must close on shutdown")
    } finally {
      Try(active.close()): Unit
      Try(idle.close()): Unit
      handle.shutdown()
    }
  }

  test("h2c reuses the HTTP/2 response stack: streaming, trailers, HEAD, and bodyless responses") {
    val handler: RequestHandler = req =>
      req.uri.path match {
        case "/stream" =>
          Eru.succeed(
            Response.ok(Body.Stream(Eru.succeed(ChunkStream.fromString("a") ++ ChunkStream.fromString("b")), None))
          )
        case "/trailers" =>
          Eru.succeed(
            Response.ok(
              Body.StreamWithTrailers(
                Eru.succeed(ChunkStream.fromString("body")),
                None,
                None,
                Eru.succeed(List("x-trailer" -> "value"))
              )
            )
          )
        case "/empty" => Eru.succeed(Response(StatusCode.NoContent, Headers.empty, Body.Empty))
        case _ => Eru.succeed(Response.ok(Body.Text("fixed")))
      }

    withH2cServer(handler) { address =>
      withRawH2c(address) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/stream")
        out.flush()
        val streamFrames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(streamFrames, 1), Some("200"), s"stream frames: ${describe(streamFrames)}")
        assertEquals(dataText(streamFrames, 1), "ab")

        sendRequest(out, 3, address, path = "/trailers")
        out.flush()
        val trailerFrames = readFramesForStreams(in, out, Set(3))
        assertEquals(statusOf(trailerFrames, 3), Some("200"), s"trailer frames: ${describe(trailerFrames)}")
        assertEquals(dataText(trailerFrames, 3), "body")
        assertEquals(trailerFields(trailerFrames, 3), List("x-trailer" -> "value"))
        assert(
          trailerHeadersFrame(trailerFrames, 3).exists(_.isEndStream),
          s"trailer HEADERS must carry END_STREAM: ${describe(trailerFrames)}"
        )

        sendRequest(out, 5, address, method = "HEAD", path = "/head")
        out.flush()
        val headFrames = readFramesForStreams(in, out, Set(5))
        assertEquals(statusOf(headFrames, 5), Some("200"), s"HEAD frames: ${describe(headFrames)}")
        assert(
          !headFrames.exists(f => f.streamId == 5 && f.frameType == FrameData),
          s"HEAD must emit no DATA: ${describe(headFrames)}"
        )
        assert(
          headFrames.exists(f => f.streamId == 5 && f.frameType == FrameHeaders && f.isEndStream),
          s"HEAD HEADERS must carry END_STREAM: ${describe(headFrames)}"
        )

        sendRequest(out, 7, address, path = "/empty")
        out.flush()
        val emptyFrames = readFramesForStreams(in, out, Set(7))
        assertEquals(statusOf(emptyFrames, 7), Some("204"), s"204 frames: ${describe(emptyFrames)}")
        assert(
          !emptyFrames.exists(f => f.streamId == 7 && f.frameType == FrameData),
          s"204 must emit no DATA: ${describe(emptyFrames)}"
        )
      }
    }
  }

  test("h2c streams request bodies and surfaces validated request trailers") {
    val handler: RequestHandler = req =>
      req.body match {
        case stream: Body.Stream =>
          stream.asString().flatMap { body =>
            req.trailers.read.map {
              case InboundTrailers.State.Available(fields) =>
                val text = fields.map { case (name, value) => s"$name:$value" }.mkString(",")
                Response.ok(Body.Text(s"body=$body;trailers=$text"))
              case other =>
                Response(StatusCode.InternalServerError, Headers.empty, Body.Text(s"trailers=$other"))
            }
          }
        case _ => Eru.succeed(Response.ok(Body.Text("no-stream")))
      }

    withH2cServer(handler) { address =>
      withRawH2c(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/upload", endStream = false)
        writeFrame(out, FrameData, 0, 1, "hello ".getBytes(UTF_8))
        writeFrame(out, FrameData, 0, 1, "world".getBytes(UTF_8))
        val trailerBlock =
          List(("x-a", "one"), ("x-b", "two")).map { case (name, value) => literalHeader(name, value) }.reduce(_ ++ _)
        writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, 1, trailerBlock)
        out.flush()

        val frames = readFramesForStreams(in, out, Set(1))
        assertEquals(statusOf(frames, 1), Some("200"), s"frames: ${describe(frames)}")
        assertEquals(dataText(frames, 1), "body=hello world;trailers=x-a:one,x-b:two")
      }
    }
  }

  test("h2c enforces maxRequestSize with RST_STREAM(ENHANCE_YOUR_CALM) and fails the body stream") {
    val failure = new AtomicReference[Option[HttpError]](None)
    val handler: RequestHandler = req =>
      req.body match {
        case stream: Body.Stream =>
          stream.asString().attempt.map {
            case Result.Success(_) => Response.ok(Body.Empty)
            case Result.Failure(error) =>
              failure.set(Some(error)): Unit
              Response.ok(Body.Empty)
          }
        case _ => Eru.succeed(Response.ok(Body.Empty))
      }

    withH2cServer(handler, _.withMaxRequestSize(64)) { address =>
      withRawH2c(address) { (_, out, in) =>
        sendRequest(out, 1, address, method = "POST", path = "/cap", endStream = false)
        writeFrame(out, FrameData, 0, 1, new Array[Byte](100))
        out.flush()
        val frames = readFramesUntil(in, maxFrames = 64)(f =>
          f.streamId == 1 && (f.frameType == FrameRstStream || f.frameType == FrameHeaders) || f.frameType == FrameGoAway
        )
        val rst = frames.find(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assert(rst.isDefined, s"expected RST_STREAM on request cap; frames: ${describe(frames)}")
        assertEquals(rst.flatMap(_.rstErrorCode), Some(H2ErrorCode.EnhanceYourCalm.value))
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameHeaders),
          s"over-cap request must not receive response HEADERS; frames: ${describe(frames)}"
        )
        waitUntil(2000, failure.get().isDefined)
        val payloadTooLarge = failure.get() match {
          case Some(_: HttpError.PayloadTooLarge) => true
          case _ => false
        }
        assert(payloadTooLarge, s"body failure: ${failure.get()}")
      }
    }
  }

  test("responseWriteTimeout closes a slow h2c consumer and a fresh h2c connection succeeds") {
    val chunk = Chunk.fromString("p" * 4096)
    val handler: RequestHandler = req =>
      if req.uri.path == "/stream" then
        Eru.succeed(
          Response.ok(Body.Stream(Eru.succeed(ChunkStream.fromString("first") ++ endlessChunks(chunk)), None))
        )
      else Eru.succeed(Response.ok(Body.Text("ok")))

    withH2cServer(handler, _.withResponseWriteTimeout(300.millis)) { address =>
      withRawH2c(address, clientSettings = List((4, 0))) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/stream")
        out.flush()
        val frames = readFramesUntil(in, maxFrames = 64)(_.frameType == FrameGoAway)
        val goaway = frames.find(_.frameType == FrameGoAway)
        assert(goaway.isDefined, s"expected GOAWAY on send-window timeout; frames: ${describe(frames)}")
        assertEquals(goaway.flatMap(_.goAwayErrorCode), Some(H2ErrorCode.NoError.value))
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameData && f.isEndStream),
          s"timed-out stream must not end successfully; frames: ${describe(frames)}"
        )
        val eof =
          try {
            readFrame(in)
            false
          } catch {
            case _: EOFException | _: java.io.IOException => true
          }
        assert(eof, "connection must close after timeout GOAWAY")
      }

      val (freshFrames, freshBody) = h2cSimpleGet(address, "/ok")
      assertEquals(statusOf(freshFrames, 1), Some("200"), s"fresh frames: ${describe(freshFrames)}")
      assertEquals(freshBody, "ok")
    }
  }

  private def endlessChunks(chunk: Chunk): ChunkStream = {
    def loop(): ChunkStream =
      ChunkStream.eval(Eru.effect { Thread.sleep(1); () }.attempt.map(_ => ChunkStream.single(chunk) ++ loop()))
    loop()
  }

  test("HTTP/1.1 Upgrade: h2c and HTTP2-Settings requests are not upgraded and stay aligned when pipelined") {
    val handlerCalls = new AtomicInteger(0)
    val handler: RequestHandler = req =>
      Eru.effectTotal { handlerCalls.incrementAndGet(): Unit }
        .flatMap(_ => bodyAsString(req.body))
        .map(body => Response.ok(Body.Text(s"${req.method.value}:${req.uri.path}:$body")))

    withH2cServer(handler) { address =>
      def readTwoPipelined(payload: String): (Http1Response, Http1Response) = {
        val socket = new Socket(address.host, address.port)
        try {
          socket.setSoTimeout(4000)
          val out = socket.getOutputStream
          out.write(payload.getBytes("ISO-8859-1"))
          out.flush()
          val in = socket.getInputStream
          (readHttp1Response(in), readHttp1Response(in))
        } finally Try(socket.close()): Unit
      }

      def assertNoH2(responseText: String): Unit = {
        assert(responseText.startsWith("HTTP/1.1 "), s"response must be HTTP/1.1, got: ${responseText.take(80)}")
        assert(!responseText.startsWith("PRI *"), s"no h2 frames expected: ${responseText.take(80)}")
      }

      val upgradeHeadersNoLength =
        "GET /upgrade HTTP/1.1\r\n" +
          "Host: x\r\n" +
          "Connection: Upgrade, HTTP2-Settings\r\n" +
          "Upgrade: h2c\r\n" +
          "HTTP2-Settings: AAMAAABkAAQAAP__\r\n" +
          "\r\n" +
          "GET /after HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
      val (first, second) = readTwoPipelined(upgradeHeadersNoLength)
      assertNoH2(first.statusLine)
      assertEquals(first.status, 200)
      assertEquals(first.body, "GET:/upgrade:")
      assertEquals(second.status, 200)
      assertEquals(second.body, "GET:/after:")

      val upgradeHeadersWithLength =
        "POST /upgrade HTTP/1.1\r\n" +
          "Host: x\r\n" +
          "Connection: Upgrade, HTTP2-Settings\r\n" +
          "Upgrade: h2c\r\n" +
          "HTTP2-Settings: AAMAAABkAAQAAP__\r\n" +
          "Content-Length: 5\r\n" +
          "\r\n" +
          "hello" +
          "GET /after HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
      val (postFirst, postSecond) = readTwoPipelined(upgradeHeadersWithLength)
      assertNoH2(postFirst.statusLine)
      assertEquals(postFirst.status, 200)
      assertEquals(postFirst.body, "POST:/upgrade:hello")
      assertEquals(postSecond.status, 200)
      assertEquals(postSecond.body, "GET:/after:")

      val malformedSettings =
        "GET /upgrade HTTP/1.1\r\n" +
          "Host: x\r\n" +
          "Connection: Upgrade, HTTP2-Settings\r\n" +
          "Upgrade: h2c\r\n" +
          "HTTP2-Settings: !!!\r\n" +
          "\r\n" +
          "GET /after HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
      val (badFirst, badSecond) = readTwoPipelined(malformedSettings)
      assertNoH2(badFirst.statusLine)
      assertEquals(badFirst.status, 200)
      assertEquals(badFirst.body, "GET:/upgrade:")
      assertEquals(badSecond.status, 200)

      val settingsFrameBody = Array[Byte](0, 0, 0, 0x04, 0, 0, 0, 0, 0)
      val binaryBody =
        "POST /upgrade HTTP/1.1\r\n" +
          "Host: x\r\n" +
          "Connection: Upgrade, HTTP2-Settings\r\n" +
          "Upgrade: h2c\r\n" +
          "HTTP2-Settings: AAMAAABkAAQAAP__\r\n" +
          "Content-Length: 9\r\n" +
          "\r\n"
      val socket = new Socket(address.host, address.port)
      try {
        socket.setSoTimeout(4000)
        val out = socket.getOutputStream
        out.write(binaryBody.getBytes("ISO-8859-1"))
        out.write(settingsFrameBody)
        out.write("GET /after HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("ISO-8859-1"))
        out.flush()
        val in = socket.getInputStream
        val binaryFirst = readHttp1Response(in)
        val binarySecond = readHttp1Response(in)
        assertNoH2(binaryFirst.statusLine)
        assertEquals(binaryFirst.status, 200)
        assertEquals(binaryFirst.body.length, "POST:/upgrade:".length + 9)
        assertEquals(binarySecond.status, 200)
        assertEquals(binarySecond.body, "GET:/after:")
      } finally Try(socket.close()): Unit

      val beforeSmuggle = handlerCalls.get()
      val (smuggleClTe, _) = rawRequest(
        address,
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
      assert(smuggleClTe.startsWith("HTTP/1.1 400"), s"CL+TE must stay on HTTP/1.1 400; got: ${smuggleClTe.take(120)}")
      assert(!smuggleClTe.contains("HTTP/1.1 200"), s"pipelined follow-up must not be served: $smuggleClTe")
      assertEquals(handlerCalls.get(), beforeSmuggle, "smuggled request and follow-up must not reach the handler")

      val (duplicateLength, _) = rawRequest(
        address,
        (
          "POST /smuggle HTTP/1.1\r\n" +
            "Host: x\r\n" +
            "Connection: Upgrade, HTTP2-Settings\r\n" +
            "Upgrade: h2c\r\n" +
            "HTTP2-Settings: AAMAAABkAAQAAP__\r\n" +
            "Content-Length: 5\r\n" +
            "Content-Length: 5\r\n" +
            "\r\n" +
            "hello" +
            "GET /after HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
        ).getBytes("ISO-8859-1")
      )
      assert(
        duplicateLength.startsWith("HTTP/1.1 400"),
        s"duplicate Content-Length must stay on HTTP/1.1 400; got: ${duplicateLength.take(120)}"
      )
      assert(!duplicateLength.contains("HTTP/1.1 200"), s"pipelined follow-up must not be served: $duplicateLength")
      assertEquals(
        handlerCalls.get(),
        beforeSmuggle,
        "duplicate-length request and follow-up must not reach the handler"
      )
    }
  }
}
