package org.ardaproject.melian.server

import munit.FunSuite

import java.io.EOFException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.{H2ErrorCode, H2Frame}
import org.ardaproject.eru.http.server.{HttpServerConfig, ServerAddress}
import org.ardaproject.eru.{Eru, EruRuntime, Result as EruResult}
import org.ardaproject.melian.*
import org.ardaproject.melian.router.Router
import org.ardaproject.melian.server.ProtocolTestSupport.*

/** Live HTTP/2 over TLS, plaintext h2c, and TLS ALPN protocol tests for M23 increment 3.
  *
  * M23: melian-closeout-goal.md objective 4; melian-closeout-decisions-2026-12-30.md M23;
  * melian-audit-findings-v2-2026-12-30.md M23. The spec starts Melian servers from a compiled
  * `Router` and uses the test-local raw socket/frame helper plus a single JDK `keytool` keystore.
  */
class Http2ProtocolLiveSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def munitTimeout: Duration = 30.seconds

  private val keystore: (Path, String) = generateSelfSignedKeystore()

  override def afterAll(): Unit = {
    deleteKeystore(keystore)
    super.afterAll()
  }

  private val plainConfig: HttpServerConfig =
    HttpServerConfig.localhost.withPort(0).copy(acceptorThreads = 1)

  private val tlsConfig: HttpServerConfig =
    HttpServerConfig.localhost
      .withPort(0)
      .withTls(
        TlsConfig.default.copy(
          keyStorePath = Some(keystore._1.toString),
          keyStorePassword = Some(keystore._2)
        )
      )
      .copy(acceptorThreads = 1)

  private val okHandler: () => Eru[Nothing, Ok[String]] =
    () => Eru.succeed(Ok("ok"))

  private val sseHandler: () => Eru[Nothing, EventStream[ServerSentEvent]] =
    () =>
      Eru.succeed(
        EventStream(
          EventSource.fromServerSentEvents(List(ServerSentEvent.data("one"), ServerSentEvent.data("two")))
        )
      )

  private val streamHandler: () => Eru[Nothing, StreamResponse] =
    () =>
      Eru.succeed(
        StreamResponse(
          Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("hello"), Chunk.fromString(" world"))),
          Some(MediaType.textPlain)
        )
      )

  private val trailersHandler: () => Eru[Nothing, StreamResponse] =
    () =>
      Eru.succeed(
        StreamResponse(
          Eru.succeed(ChunkStream.fromString("body")),
          Some(MediaType.textPlain),
          contentLength = None,
          trailers = Some(Eru.succeed(List("x-check" -> "one", "x-second" -> "two")))
        )
      )

  private def consume(body: BodyStream): Eru[HttpError, String] =
    body.chunks.flatMap { initial =>
      def loop(current: ChunkStream, acc: StringBuilder): Eru[HttpError, String] =
        current.pull.flatMap {
          case None => Eru.succeed(acc.toString)
          case Some((chunk, rest)) => loop(rest, acc.append(chunk.asString(Charset.UTF8)))
        }
      loop(initial, new StringBuilder)
    }

  private def renderTrailerState(state: InboundTrailers.State): String = state match {
    case InboundTrailers.State.Unavailable => "Unavailable"
    case InboundTrailers.State.Available(fields) =>
      "Available(" + fields.map { case (name, value) => s"$name:$value" }.mkString(",") + ")"
    case InboundTrailers.State.Failed(error) => s"Failed(${error.message})"
  }

  private val uploadHandler: BodyStream => Eru[HttpError, Ok[String]] =
    (body: BodyStream) => consume(body).map(text => Ok(text))

  private val uploadTrailersHandler: BodyStream => Eru[HttpError, Ok[String]] =
    (body: BodyStream) => consume(body).flatMap(_ => body.trailers.read.map(state => Ok(renderTrailerState(state))))

  private val protocolRouter: Router = Router.builder
    .get("/ok", okHandler)
    .get("/events", sseHandler)
    .get("/stream", streamHandler)
    .get("/trailers", trailersHandler)
    .post("/upload", uploadHandler)
    .post("/upload-trailers", uploadTrailersHandler)
    .build
    .getOrElse(sys.error("router build failed"))

  private def withServer[A](config: HttpServerConfig, router: Router)(body: ServerAddress => A): A = {
    val running = MelianServer.start(config, router, ShutdownConfig(gracePeriod = 1.second)).unsafeRunSync()
    try body(running.address)
    finally Try(running.stop.attempt.unsafeRunSync()): Unit
  }

  private def headerFrames(frames: List[RawFrame], streamId: Int): List[RawFrame] =
    frames.filter(f => f.streamId == streamId && f.frameType == FrameHeaders)

  private def field(headers: List[(String, String)], name: String): Option[String] =
    headers.collectFirst { case (fieldName, value) if fieldName == name => value }

  private def decodeStatus(client: RawH2Client, frame: RawFrame): (List[(String, String)], Option[String]) = {
    val headers = client.decodeHeaders(frame)
    (headers, field(headers, ":status"))
  }

  private def endlessChunks(pulls: AtomicInteger, chunk: Chunk): ChunkStream = {
    def loop(): ChunkStream =
      ChunkStream.eval(
        Eru.effect { pulls.incrementAndGet(): Unit }.attempt.map(_ => ChunkStream.single(chunk) ++ loop())
      )
    loop()
  }

  private def expectEof(client: RawH2Client): Boolean =
    try {
      val _ = client.readNextFrame()
      false
    } catch {
      case _: EOFException => true
      case _: java.net.SocketException => true
    }

  test("live HTTP/2 over TLS streams EventStream SSE") {
    withServer(tlsConfig, protocolRouter) { address =>
      val client = openH2Tls(address)
      try {
        client.sendRequest(1, "https", authority(address), path = "/events")
        client.flush()
        val frames = client.readFramesForStream(1)
        val headersFrames = headerFrames(frames, 1)
        assertEquals(headersFrames.length, 1, s"Expected one HEADERS frame: ${describe(frames)}")
        val (headers, status) = decodeStatus(client, headersFrames.head)
        assertEquals(status, Some("200"), s"Headers: $headers")
        assert(
          field(headers, "content-type").exists(_.toLowerCase(java.util.Locale.ROOT).startsWith("text/event-stream")),
          s"Missing event-stream Content-Type: $headers"
        )
        val body = dataText(frames, 1)
        assert(body.contains("data: one"), s"Missing first SSE event: $body")
        assert(body.contains("data: two"), s"Missing second SSE event: $body")
        assert(
          frames.exists(f =>
            f.streamId == 1 && (f.frameType == FrameData || f.frameType == FrameHeaders) && f.isEndStream
          ),
          s"SSE stream must end with END_STREAM: ${describe(frames)}"
        )
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"Clean SSE stream must not reset or go away: ${describe(frames)}"
        )
      } finally client.close()
    }
  }

  test("live HTTP/2 over TLS streams StreamResponse chunks with media type") {
    withServer(tlsConfig, protocolRouter) { address =>
      val client = openH2Tls(address)
      try {
        client.sendRequest(1, "https", authority(address), path = "/stream")
        client.flush()
        val frames = client.readFramesForStream(1)
        val headersFrames = headerFrames(frames, 1)
        assertEquals(headersFrames.length, 1, s"Expected one HEADERS frame: ${describe(frames)}")
        val (headers, status) = decodeStatus(client, headersFrames.head)
        assertEquals(status, Some("200"), s"Headers: $headers")
        assert(
          field(headers, "content-type").exists(_.toLowerCase(java.util.Locale.ROOT).startsWith("text/plain")),
          s"Missing text/plain Content-Type: $headers"
        )
        assertEquals(dataText(frames, 1), "hello world")
        assert(
          frames.exists(f =>
            f.streamId == 1 && (f.frameType == FrameData || f.frameType == FrameHeaders) && f.isEndStream
          ),
          s"StreamResponse must end with END_STREAM: ${describe(frames)}"
        )
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"Clean StreamResponse must not reset or go away: ${describe(frames)}"
        )
      } finally client.close()
    }
  }

  test("live HTTP/2 over TLS writes StreamResponse trailers as trailing HEADERS with END_STREAM") {
    withServer(tlsConfig, protocolRouter) { address =>
      val client = openH2Tls(address)
      try {
        client.sendRequest(1, "https", authority(address), path = "/trailers")
        client.flush()
        val frames = client.readFramesForStream(1)
        val headersFrames = headerFrames(frames, 1)
        assertEquals(headersFrames.length, 2, s"Expected initial and trailing HEADERS: ${describe(frames)}")
        val (initialHeaders, status) = decodeStatus(client, headersFrames(0))
        val trailingHeaders = client.decodeHeaders(headersFrames(1))
        assertEquals(status, Some("200"), s"Initial headers: $initialHeaders")
        assertEquals(dataText(frames, 1), "body")
        assert(
          trailingHeaders.contains("x-check" -> "one"),
          s"Missing first trailer: $trailingHeaders"
        )
        assert(
          trailingHeaders.contains("x-second" -> "two"),
          s"Missing second trailer: $trailingHeaders"
        )
        assert(
          headersFrames(1).isEndStream,
          s"Trailing HEADERS must carry END_STREAM: ${describe(frames)}"
        )
        val lastDataIndex = frames.lastIndexWhere(f => f.streamId == 1 && f.frameType == FrameData)
        val trailerIndex = frames.indexWhere(f => f.streamId == 1 && f.frameType == FrameHeaders && f.isEndStream)
        assert(
          lastDataIndex >= 0 && trailerIndex > lastDataIndex,
          s"Trailing HEADERS must follow DATA: ${describe(frames)}"
        )
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"Clean trailer response must not reset or go away: ${describe(frames)}"
        )
      } finally client.close()
    }
  }

  test("live HTTP/2 over TLS extracts a BodyStream request and echoes streamed DATA") {
    withServer(tlsConfig, protocolRouter) { address =>
      val client = openH2Tls(address)
      try {
        client.sendRequest(1, "https", authority(address), method = "POST", path = "/upload", endStream = false)
        client.sendData(1, "hello ".getBytes(StandardCharsets.UTF_8), endStream = false)
        client.sendData(1, "world".getBytes(StandardCharsets.UTF_8), endStream = true)
        client.flush()
        val frames = client.readFramesForStream(1)
        val headersFrames = headerFrames(frames, 1)
        assertEquals(headersFrames.length, 1, s"Expected one HEADERS frame: ${describe(frames)}")
        val (headers, status) = decodeStatus(client, headersFrames.head)
        assertEquals(status, Some("200"), s"Headers: $headers")
        assertEquals(dataText(frames, 1), "hello world")
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"Clean streaming request must not reset or go away: ${describe(frames)}"
        )
      } finally client.close()
    }
  }

  test("live HTTP/2 over TLS surfaces validated request trailers through BodyStream.trailers") {
    withServer(tlsConfig, protocolRouter) { address =>
      val client = openH2Tls(address)
      try {
        client.sendRequest(
          1,
          "https",
          authority(address),
          method = "POST",
          path = "/upload-trailers",
          endStream = false
        )
        client.sendData(1, "hello".getBytes(StandardCharsets.UTF_8), endStream = false)
        client.sendHeaders(1, List("x-req" -> "one"), endStream = true)
        client.flush()
        val frames = client.readFramesForStream(1)
        val headersFrames = headerFrames(frames, 1)
        assertEquals(headersFrames.length, 1, s"Expected one HEADERS frame: ${describe(frames)}")
        val (headers, status) = decodeStatus(client, headersFrames.head)
        assertEquals(status, Some("200"), s"Headers: $headers")
        val body = dataText(frames, 1)
        assert(body.contains("Available("), s"Expected Available trailer state: $body")
        assert(body.contains("x-req:one"), s"Missing request trailer field: $body")
        assert(
          !frames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"Valid request trailers must not reset or go away: ${describe(frames)}"
        )
      } finally client.close()
    }
  }

  test(
    "live HTTP/2 responseWriteTimeout closes a zero-window stream with GOAWAY(NoError) and a fresh connection succeeds"
  ) {
    val pulls = new AtomicInteger(0)
    val chunk = Chunk.fromString("p" * 4096)
    val stalledHandler: () => Eru[Nothing, StreamResponse] =
      () => Eru.succeed(StreamResponse(Eru.succeed(endlessChunks(pulls, chunk)), Some(MediaType.textPlain)))
    val router = Router.builder
      .get("/stalled", stalledHandler)
      .get("/ok", okHandler)
      .build
      .getOrElse(sys.error("router build failed"))
    val config = tlsConfig.withResponseWriteTimeout(300.millis)

    withServer(config, router) { address =>
      val started = System.nanoTime()
      val client = openH2Tls(address, clientSettings = List((H2Frame.SettingsParam.InitialWindowSize, 0)))
      try {
        client.sendRequest(1, "https", authority(address), path = "/stalled")
        client.flush()
        val frames = client.readFramesUntil(64)(_.frameType == FrameGoAway)
        val goaway = frames.find(_.frameType == FrameGoAway)
        assert(goaway.isDefined, s"Expected GOAWAY on send-window timeout: ${describe(frames)}")
        assertEquals(goaway.flatMap(_.goAwayErrorCode), Some(H2ErrorCode.NoError.value))
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameData && f.isEndStream),
          s"Timed-out stream must not end successfully: ${describe(frames)}"
        )
        assert(expectEof(client), "Connection must close after timeout GOAWAY")
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
        val pullsAtClose = pulls.get()
        assert(pullsAtClose <= 2, s"Unexpected pulls before wait timeout: $pullsAtClose")
        println(s"h2-response-write-timeout elapsed=${elapsedMillis}ms pulls=${pullsAtClose}")
      } finally client.close()

      val fresh = openH2Tls(address)
      try {
        fresh.sendRequest(1, "https", authority(address), path = "/ok")
        fresh.flush()
        val frames = fresh.readFramesForStream(1)
        val headersFrames = headerFrames(frames, 1)
        assertEquals(headersFrames.length, 1, s"Expected one HEADERS frame: ${describe(frames)}")
        val (_, status) = decodeStatus(fresh, headersFrames.head)
        assertEquals(status, Some("200"))
        assertEquals(dataText(frames, 1), "ok")
      } finally fresh.close()
    }
  }

  test("live HTTP/2 over TLS enforces maxRequestSize on a streaming request and accepts the at-cap control") {
    val consumingHandler: BodyStream => Eru[Nothing, Ok[String]] = (body: BodyStream) =>
      consume(body).attempt.map {
        case EruResult.Success(text) => Ok(text)
        case EruResult.Failure(_) => Ok("failed")
      }
    val router = Router.builder
      .post("/upload", consumingHandler)
      .build
      .getOrElse(sys.error("router build failed"))
    val config = tlsConfig.withMaxRequestSize(64)

    withServer(config, router) { address =>
      val overCap = openH2Tls(address)
      try {
        overCap.sendRequest(1, "https", authority(address), method = "POST", path = "/upload", endStream = false)
        overCap.sendData(1, new Array[Byte](100), endStream = false)
        overCap.flush()
        val frames = overCap.readFramesUntil(64)(f =>
          (f.streamId == 1 && (f.frameType == FrameRstStream || f.frameType == FrameHeaders)) ||
            f.frameType == FrameGoAway
        )
        val rst = frames.find(f => f.streamId == 1 && f.frameType == FrameRstStream)
        assert(rst.isDefined, s"Expected RST_STREAM on request cap: ${describe(frames)}")
        assertEquals(rst.flatMap(_.rstErrorCode), Some(H2ErrorCode.EnhanceYourCalm.value))
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameHeaders),
          s"Over-cap request must not receive response HEADERS: ${describe(frames)}"
        )
      } finally overCap.close()

      val atCap = openH2Tls(address)
      try {
        val body = "a" * 64
        atCap.sendRequest(1, "https", authority(address), method = "POST", path = "/upload", endStream = false)
        atCap.sendData(1, body.getBytes(StandardCharsets.UTF_8), endStream = true)
        atCap.flush()
        val frames = atCap.readFramesForStream(1)
        val headersFrames = headerFrames(frames, 1)
        assertEquals(headersFrames.length, 1, s"Expected one HEADERS frame: ${describe(frames)}")
        val (_, status) = decodeStatus(atCap, headersFrames.head)
        assertEquals(status, Some("200"))
        assertEquals(dataText(frames, 1), body)
      } finally atCap.close()
    }
  }

  test("plaintext listener serves prior-knowledge h2c, ordinary HTTP/1.1, and keeps Upgrade: h2c on HTTP/1.1") {
    withServer(plainConfig, protocolRouter) { address =>
      val client = openH2c(address)
      try {
        client.sendRequest(1, "http", authority(address), path = "/events")
        client.flush()
        val eventFrames = client.readFramesForStream(1)
        val eventHeadersFrames = headerFrames(eventFrames, 1)
        assertEquals(eventHeadersFrames.length, 1, s"Expected one HEADERS frame: ${describe(eventFrames)}")
        val (eventHeaders, eventStatus) = decodeStatus(client, eventHeadersFrames.head)
        assertEquals(eventStatus, Some("200"), s"Headers: $eventHeaders")
        assert(
          field(eventHeaders, "content-type")
            .exists(_.toLowerCase(java.util.Locale.ROOT).startsWith("text/event-stream")),
          s"Missing event-stream Content-Type: $eventHeaders"
        )
        val eventBody = dataText(eventFrames, 1)
        assert(eventBody.contains("data: one"), s"Missing first SSE event: $eventBody")
        assert(
          !eventFrames.exists(f => f.frameType == FrameRstStream || f.frameType == FrameGoAway),
          s"h2c SSE must not reset or go away: ${describe(eventFrames)}"
        )

        client.sendRequest(3, "http", authority(address), path = "/trailers")
        client.flush()
        val trailerFrames = client.readFramesForStream(3)
        val trailerHeadersFrames = headerFrames(trailerFrames, 3)
        assertEquals(
          trailerHeadersFrames.length,
          2,
          s"Expected initial and trailing HEADERS: ${describe(trailerFrames)}"
        )
        val (initialHeaders, initialStatus) = decodeStatus(client, trailerHeadersFrames(0))
        val trailingHeaders = client.decodeHeaders(trailerHeadersFrames(1))
        assertEquals(initialStatus, Some("200"), s"Headers: $initialHeaders")
        assertEquals(dataText(trailerFrames, 3), "body")
        assert(trailingHeaders.contains("x-check" -> "one"), s"Missing trailer: $trailingHeaders")
        assert(
          trailerHeadersFrames(1).isEndStream,
          s"Trailing HEADERS must carry END_STREAM: ${describe(trailerFrames)}"
        )
      } finally client.close()

      val h1 = sendHttp1(address, "GET /ok HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
      assertEquals(h1.status, 200)
      assertEquals(h1.body, "ok")

      val upgradeRequest =
        "GET /ok HTTP/1.1\r\n" +
          "Host: x\r\n" +
          "Connection: Upgrade, HTTP2-Settings\r\n" +
          "Upgrade: h2c\r\n" +
          "HTTP2-Settings: AAMAAABkAAQAAP__\r\n" +
          "\r\n"
      val upgraded = sendHttp1(address, upgradeRequest)
      assertEquals(upgraded.status, 200, s"Upgrade: h2c must stay HTTP/1.1: ${upgraded.statusLine}")
      assert(!upgraded.statusLine.contains(" 101 "), s"Upgrade: h2c must not answer 101: ${upgraded.statusLine}")
      assert(!upgraded.statusLine.startsWith("PRI"), s"No HTTP/2 frames expected: ${upgraded.statusLine}")
      assertEquals(upgraded.body, "ok")
    }
  }

  test("plaintext listener with enableHttp2 = false rejects the h2c preface and keeps HTTP/1.1") {
    withServer(plainConfig.withHttp2(false), protocolRouter) { address =>
      val socket = openPlainSocket(address, timeoutMillis = 3000)
      try {
        val out = socket.getOutputStream
        out.write(requestBytes(address, "http"))
        out.flush()
        val response = new String(readAllUntilEof(socket), StandardCharsets.ISO_8859_1)
        assert(response.startsWith("HTTP/1.1 400"), s"Expected HTTP/1.1 400 rejection: ${response.take(120)}")
      } finally Try(socket.close()): Unit

      val h1 = sendHttp1(address, "GET /ok HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
      assertEquals(h1.status, 200)
      assertEquals(h1.body, "ok")
    }
  }

  test("TLS ALPN prefers h2 when offered first and falls back to http/1.1 when only HTTP/1.1 is offered") {
    withServer(tlsConfig, protocolRouter) { address =>
      val h2Tls = openTlsSocket(address, Array("h2", "http/1.1"))
      try {
        assertEquals(h2Tls.getApplicationProtocol, "h2")
        val client = RawH2Client.startOn(h2Tls)
        try {
          client.sendRequest(1, "https", authority(address), path = "/ok")
          client.flush()
          val frames = client.readFramesForStream(1)
          val headersFrames = headerFrames(frames, 1)
          assertEquals(headersFrames.length, 1, s"Expected one HEADERS frame: ${describe(frames)}")
          val (_, status) = decodeStatus(client, headersFrames.head)
          assertEquals(status, Some("200"))
          assertEquals(dataText(frames, 1), "ok")
        } finally client.close()
      } finally Try(h2Tls.close()): Unit

      val h1Tls = openTlsSocket(address, Array("http/1.1"))
      try {
        assertEquals(h1Tls.getApplicationProtocol, "http/1.1")
        val response = sendHttp1OnSocket(h1Tls, "GET /ok HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        assertEquals(response.status, 200)
        assertEquals(response.body, "ok")
      } finally Try(h1Tls.close()): Unit
    }
  }

  test("TLS listener with enableHttp2 = false negotiates http/1.1 even when h2 is offered first") {
    withServer(tlsConfig.withHttp2(false), protocolRouter) { address =>
      val tls = openTlsSocket(address, Array("h2", "http/1.1"))
      try {
        assertEquals(tls.getApplicationProtocol, "http/1.1")
        val response = sendHttp1OnSocket(tls, "GET /ok HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        assertEquals(response.status, 200)
        assertEquals(response.body, "ok")
      } finally Try(tls.close()): Unit
    }
  }
}
