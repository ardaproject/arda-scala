package org.ardaproject.melian.router.hostile

import java.io.{BufferedInputStream, ByteArrayOutputStream, EOFException, InputStream, OutputStream}
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.client.HttpClient
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.eru.http.server.{HttpServer, HttpServerConfig, ServerAddress, WebSocketServerConfig}
import org.ardaproject.eru.{Eru, EruRuntime, Result as EruResult}
import org.ardaproject.melian.*
import org.ardaproject.melian.router.Router
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.JsonDecoders
import org.ardaproject.sarati.codec.{Decoder, Encoder}
import org.ardaproject.valar.ValidationErrors.ValidationError
import org.ardaproject.valar.{ValidationResult, Validator}

enum WsOutcome derives CanEqual {
  case Text(value: String)
  case Close(code: Option[Int], reason: String)
  case Unclean(detail: String)
}

class WebSocketSseHostileSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  import JsonDecoders.given

  case class ClientMsg(text: String)

  given Decoder[JsonValue, ClientMsg] = Decoder.derived

  given Validator[ClientMsg] with {
    def validate(a: ClientMsg): ValidationResult[ClientMsg] =
      if a.text.isEmpty then
        ValidationResult.Invalid(
          Vector(ValidationError(message = "text must not be empty", fieldPath = List("text")))
        )
      else ValidationResult.Valid(a)
  }

  private val echoRoute: Path[String] => WebSocketEndpoint[ClientMsg, String] =
    (_: Path[String]) =>
      (session: WebSocketSession[ClientMsg, String]) =>
        for {
          msg <- session.receive()
          _ <- session.send(s"echo:${msg.text}")
          _ <- session.close()
        } yield ()

  private def smallRoute(
    captured: AtomicReference[String]
  ): Path[String] => WebSocketEndpoint[ClientMsg, String] =
    (_: Path[String]) =>
      (session: WebSocketSession[ClientMsg, String]) =>
        session.receive().attempt.flatMap {
          case EruResult.Success(msg) =>
            session.send(s"ok:${msg.text}").flatMap(_ => session.close())
          case EruResult.Failure(error) =>
            captured.set(error.toString)
            Eru.succeed(())
        }

  private val noWatchdogConfig: WebSocketServerConfig =
    WebSocketServerConfig(pingInterval = None, pongTimeout = None)

  private val smallConfig: WebSocketServerConfig =
    WebSocketServerConfig(maxMessageSize = 16, pingInterval = None, pongTimeout = None)

  private val adversarialPayload: String =
    "first\r\n\r\ndata: injected\r\n\r\nsecond\nthird"

  private def echoRouter(): Router =
    Router.builder
      .websocket("/ws/echo/:tag", echoRoute, noWatchdogConfig)
      .build
      .getOrElse(fail("router build failed"))

  private def smallRouter(captured: AtomicReference[String]): Router =
    Router.builder
      .websocket("/ws/small/:tag", smallRoute(captured), smallConfig)
      .build
      .getOrElse(fail("router build failed"))

  private def repeatedRouter(captured: AtomicReference[String]): Router =
    Router.builder
      .websocket("/ws/echo/:tag", echoRoute, noWatchdogConfig)
      .websocket("/ws/small/:tag", smallRoute(captured), smallConfig)
      .build
      .getOrElse(fail("router build failed"))

  private def nestedJsonArray(levels: Int): String = {
    val builder = new StringBuilder(levels * 2 + 1)
    var i = 0
    while i < levels do {
      builder.append('[')
      i += 1
    }
    builder.append('1')
    i = 0
    while i < levels do {
      builder.append(']')
      i += 1
    }
    builder.toString
  }

  // --- Raw RFC 6455 client so every test socket is closed explicitly ---

  private val random = new SecureRandom()

  private final case class ServerFrame(opcode: Int, payload: Array[Byte])

  private def nextKey(): String = {
    val bytes = new Array[Byte](16)
    random.nextBytes(bytes)
    Base64.getEncoder.encodeToString(bytes)
  }

  private def readHttpLine(in: InputStream): String = {
    val out = new ByteArrayOutputStream()
    var b = in.read()
    while b >= 0 && b != '\n' do {
      out.write(b)
      b = in.read()
    }
    if b < 0 then throw new EOFException("EOF while reading WebSocket handshake")
    val bytes = out.toByteArray
    val len = if bytes.nonEmpty && bytes.last == '\r' then bytes.length - 1 else bytes.length
    new String(bytes, 0, len, StandardCharsets.ISO_8859_1)
  }

  private def readFully(in: InputStream, length: Int): Array[Byte] = {
    val data = new Array[Byte](length)
    var read = 0
    while read < length do {
      val n = in.read(data, read, length - read)
      if n < 0 then throw new EOFException(s"EOF at $read of $length frame bytes")
      read += n
    }
    data
  }

  private def writeMaskedFrame(out: OutputStream, opcode: Int, payload: Array[Byte]): Unit = {
    val mask = new Array[Byte](4)
    random.nextBytes(mask)
    val header = new ByteArrayOutputStream()
    header.write(0x80 | opcode)
    if payload.length <= 125 then header.write(0x80 | payload.length)
    else if payload.length <= 65535 then {
      header.write(0x80 | 126)
      header.write((payload.length >>> 8) & 0xff)
      header.write(payload.length & 0xff)
    } else {
      header.write(0x80 | 127)
      var i = 7
      while i >= 0 do {
        header.write(((payload.length.toLong >>> (i * 8)) & 0xffL).toInt)
        i -= 1
      }
    }
    header.write(mask)
    val masked = new Array[Byte](payload.length)
    var i = 0
    while i < payload.length do {
      masked(i) = (payload(i) ^ mask(i & 3)).toByte
      i += 1
    }
    out.write(header.toByteArray)
    out.write(masked)
    out.flush()
  }

  private def readServerFrame(in: InputStream): ServerFrame = {
    val head = readFully(in, 2)
    val opcode = head(0) & 0x0f
    val lengthByte = head(1) & 0x7f
    val length =
      if lengthByte <= 125 then lengthByte
      else if lengthByte == 126 then {
        val ext = readFully(in, 2)
        ((ext(0) & 0xff) << 8) | (ext(1) & 0xff)
      } else {
        val ext = readFully(in, 8)
        var value = 0L
        var i = 0
        while i < 8 do {
          value = (value << 8) | (ext(i) & 0xffL)
          i += 1
        }
        if value > 10_000_000L then throw new java.io.IOException(s"frame too large: $value")
        value.toInt
      }
    val payload = if length > 0 then readFully(in, length) else Array.emptyByteArray
    ServerFrame(opcode, payload)
  }

  private def closeCode(payload: Array[Byte]): Option[Int] =
    if payload.length >= 2 then Some(((payload(0) & 0xff) << 8) | (payload(1) & 0xff))
    else None

  private def closeReason(payload: Array[Byte]): String =
    if payload.length > 2 then new String(payload.drop(2), StandardCharsets.UTF_8) else ""

  private def echoClose(out: OutputStream, payload: Array[Byte]): Unit =
    Try(writeMaskedFrame(out, 0x8, payload)): Unit

  private def wsExchange(address: ServerAddress, path: String, message: String): WsOutcome = {
    val socket = new Socket()
    try {
      socket.setSoTimeout(3000)
      socket.connect(new InetSocketAddress(address.host, address.port), 3000)
      val out = socket.getOutputStream
      val in = new BufferedInputStream(socket.getInputStream)
      val key = nextKey()
      val request =
        s"GET $path HTTP/1.1\r\n" +
          s"Host: ${address.host}:${address.port}\r\n" +
          "Upgrade: websocket\r\n" +
          "Connection: Upgrade\r\n" +
          s"Sec-WebSocket-Key: $key\r\n" +
          "Sec-WebSocket-Version: 13\r\n\r\n"
      out.write(request.getBytes(StandardCharsets.US_ASCII))
      out.flush()
      val statusLine = readHttpLine(in)
      assert(statusLine.contains(" 101 "), s"WebSocket handshake failed: $statusLine")
      var headerLine = readHttpLine(in)
      while headerLine.nonEmpty do headerLine = readHttpLine(in)

      writeMaskedFrame(out, 0x1, message.getBytes(StandardCharsets.UTF_8))
      val first = readServerFrame(in)
      if first.opcode == 0x1 then {
        val text = new String(first.payload, StandardCharsets.UTF_8)
        Try {
          val next = readServerFrame(in)
          if next.opcode == 0x8 then echoClose(out, next.payload)
        }
        WsOutcome.Text(text)
      } else if first.opcode == 0x8 then {
        echoClose(out, first.payload)
        WsOutcome.Close(closeCode(first.payload), closeReason(first.payload))
      } else WsOutcome.Unclean(s"unexpected opcode ${first.opcode}")
    } catch {
      case _: EOFException => WsOutcome.Unclean("EOF")
      case error: java.io.IOException =>
        WsOutcome.Unclean(s"${error.getClass.getSimpleName}: ${Option(error.getMessage).getOrElse("")}")
    } finally Try(socket.close()): Unit
  }

  private def assert1003(outcome: WsOutcome, expectedDetail: String): Unit =
    outcome match {
      case WsOutcome.Close(Some(1003), reason) =>
        assert(reason.contains(expectedDetail), s"Expected '$expectedDetail' in close reason, got: $reason")
      case other => fail(s"Expected a 1003 Close, got: $other")
    }

  private def textOf(outcome: WsOutcome): String =
    outcome match {
      case WsOutcome.Text(value) => value
      case other => fail(s"Expected a text frame, got: $other"); ""
    }

  private def assertBounds(before: ResourceSnapshot, after: ResourceSnapshot): Unit = {
    val delta = after.minus(before)
    val heapMb = delta.heapUsedBytes / (1024 * 1024)
    assert(heapMb < 50L, s"Retained heap delta ${heapMb}MB exceeded 50MB bound: $delta")
    assert(delta.threadCount <= 8, s"Thread delta exceeded bound: $delta")
    if ResourceSnapshot.fdCountSupported then
      assert(delta.openFileDescriptors <= 8L, s"FD delta exceeded bound: $delta")
  }

  test("live compiled WebSocket route closes 1003 on malformed JSON, validation failure, and 65-level JSON") {
    requireHostileMode()
    val router = echoRouter()

    val program = HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(router.toHandler) { server =>
      for {
        address <- server.start
        _ <- Eru.defer {
          assert1003(wsExchange(address, "/ws/echo/x", "{not json"), "parse failed")
          assert1003(wsExchange(address, "/ws/echo/x", """{"text":""}"""), "validation failed")
          assert1003(wsExchange(address, "/ws/echo/x", """{"text":""}"""), "text must not be empty")
          val deep = wsExchange(address, "/ws/echo/x", nestedJsonArray(65))
          assert1003(deep, "decode failed")
          assert1003(deep, "nesting depth exceeds limit of 64")
          val valid = wsExchange(address, "/ws/echo/x", """{"text":"hello"}""")
          assert(textOf(valid).contains("echo:hello"), s"Valid control failed: ${textOf(valid)}")
          Eru.succeed(())
        }
      } yield ()
    }

    program.attempt.unsafeRunSync() match {
      case EruResult.Success(_) => ()
      case EruResult.Failure(error) => fail(s"WebSocket 1003 test failed: $error")
    }
  }

  test("live compiled WebSocket route over maxMessageSize fails MessageTooLarge and closes without a wire close code") {
    requireHostileMode()
    val captured = new AtomicReference[String]("none")
    val router = smallRouter(captured)
    val oversized = """{"text":"""" + "a" * 36 + """"}"""
    assertEquals(oversized.getBytes(StandardCharsets.UTF_8).length, 47)

    val program = HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(router.toHandler) { server =>
      for {
        address <- server.start
        _ <- Eru.defer {
          wsExchange(address, "/ws/small/x", oversized) match {
            case WsOutcome.Unclean(detail) =>
              assert(!detail.contains("1009"), s"Unexpected 1009 close detail: $detail")
            case other => fail(s"Expected an unclean close without a close frame, got: $other")
          }
          assertEquals(captured.get(), "MessageTooLarge(47,16)")
          val valid = wsExchange(address, "/ws/small/x", """{"text":"hi"}""")
          assert(textOf(valid).contains("ok:hi"), s"Valid control after oversize failed: ${textOf(valid)}")
          Eru.succeed(())
        }
      } yield ()
    }

    program.attempt.unsafeRunSync() match {
      case EruResult.Success(_) => ()
      case EruResult.Failure(error) => fail(s"WebSocket oversize test failed: $error")
    }
  }

  test("repeated hostile and valid WebSocket connections stay within ResourceSnapshot bounds") {
    requireHostileMode()
    val captured = new AtomicReference[String]("none")
    val router = repeatedRouter(captured)
    val oversized = """{"text":"""" + "a" * 36 + """"}"""
    val deep = nestedJsonArray(65)

    def onePass(address: ServerAddress): Unit = {
      val malformed = wsExchange(address, "/ws/echo/x", "{not json")
      assert1003(malformed, "parse failed")
      assert1003(wsExchange(address, "/ws/echo/x", """{"text":""}"""), "validation failed")
      assert1003(wsExchange(address, "/ws/echo/x", deep), "decode failed")
      wsExchange(address, "/ws/small/x", oversized) match {
        case WsOutcome.Unclean(_) => ()
        case other => fail(s"Expected unclean oversize close, got: $other")
      }
      assert(textOf(wsExchange(address, "/ws/echo/x", """{"text":"ok"}""")).contains("echo:ok"))
      assert(textOf(wsExchange(address, "/ws/small/x", """{"text":"hi"}""")).contains("ok:hi"))
    }

    val program = HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(router.toHandler) { server =>
      for {
        address <- server.start
        _ <- Eru.defer {
          onePass(address)
          val before = ResourceSnapshot.capture()
          var i = 0
          while i < 8 do {
            onePass(address)
            i += 1
          }
          val after = ResourceSnapshot.capture()
          assertBounds(before, after)
          Eru.succeed(())
        }
      } yield ()
    }

    program.attempt.unsafeRunSync() match {
      case EruResult.Success(_) => ()
      case EruResult.Failure(error) => fail(s"WebSocket repetition test failed: $error")
    }
  }

  private def sseRouter(pulls: AtomicInteger, total: Int): Router = {
    val typedHandler: () => Eru[Nothing, EventStream[String]] =
      () => Eru.succeed(EventStream(EventSource.fromList(List(adversarialPayload))))
    val rawHandler: () => Eru[Nothing, EventStream[ServerSentEvent]] =
      () =>
        Eru.succeed(
          EventStream(EventSource.fromServerSentEvents(List(ServerSentEvent.data(adversarialPayload))))
        )
    val floodEvents = (0 until 1000).map(i => ServerSentEvent.data(s"e$i")).toList
    val floodHandler: () => Eru[Nothing, EventStream[ServerSentEvent]] =
      () => Eru.succeed(EventStream(EventSource.fromServerSentEvents(floodEvents)))
    val controlHandler: () => Eru[Nothing, EventStream[ServerSentEvent]] =
      () =>
        Eru.succeed(
          EventStream(EventSource.fromServerSentEvents(List(ServerSentEvent.event("control", "ok"))))
        )
    val infiniteHandler: () => Eru[Nothing, EventStream[ServerSentEvent]] =
      () =>
        Eru.succeed(
          EventStream(
            EventSource.fromPull {
              Eru.succeed {
                val index = pulls.getAndIncrement()
                if index >= total then None else Some(ServerSentEvent.data(s"e$index"))
              }
            }
          )
        )

    Router.builder
      .get("/sse/typed", typedHandler)
      .get("/sse/raw", rawHandler)
      .get("/sse/flood", floodHandler)
      .get("/sse/control", controlHandler)
      .get("/sse/infinite", infiniteHandler)
      .build
      .getOrElse(fail("SSE router build failed"))
  }

  private def getBody(
    router: Router,
    path: String
  ): Eru[HttpError, (StatusCode, Option[String], String)] =
    HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(router.toHandler) { server =>
      for {
        address <- server.start
        uri <- Uri
          .parse(s"http://${address.host}:${address.port}$path")
          .mapError(e => HttpError.InvalidUri(e): HttpError)
        response <- HttpClient.scoped { client =>
          client.send(Request.get(uri))
        }
      } yield (
        response.status,
        response.headers.getFirst(HeaderNames.ContentType).map(_.value),
        response.body.asString(Charset.UTF8)
      )
    }

  private def fetchSse(router: Router, path: String): (StatusCode, Option[String], String) =
    getBody(router, path).attempt.unsafeRunSync() match {
      case EruResult.Success(result) => result
      case EruResult.Failure(error) => fail(s"SSE GET $path failed: $error"); (StatusCode.Ok, None, "")
    }

  private def parseSse(body: String): List[ServerSentEvent] =
    ServerSentEvent.parse(body).attempt.unsafeRunSync() match {
      case EruResult.Success(events) => events
      case EruResult.Failure(error) => fail(s"SSE parse failed: $error"); Nil
    }

  private def countOccurrences(text: String, needle: String): Int = {
    var count = 0
    var index = text.indexOf(needle)
    while index >= 0 do {
      count += 1
      index = text.indexOf(needle, index + needle.length)
    }
    count
  }

  test("SSE adversarial payload is framed as data lines without event-boundary injection") {
    requireHostileMode()
    val router = sseRouter(new AtomicInteger(0), 0)

    val (typedStatus, typedContentType, typedBody) = fetchSse(router, "/sse/typed")
    assertEquals(typedStatus, StatusCode.Ok)
    assert(
      typedContentType.exists(_.toLowerCase(java.util.Locale.ROOT).startsWith("text/event-stream")),
      s"Missing event-stream Content-Type: $typedContentType"
    )
    assertEquals(countOccurrences(typedBody, "\n\n"), 1, s"Typed SSE injected an event boundary: $typedBody")
    val typedEvents = parseSse(typedBody)
    assertEquals(typedEvents.size, 1, s"Typed SSE parsed into multiple events: $typedBody")
    assert(typedEvents.head.data.contains("first"), s"Typed payload missing: ${typedEvents.head.data}")
    assert(
      typedEvents.head.data.contains("\\r\\n\\r\\n"),
      s"Typed payload should be JSON-escaped: ${typedEvents.head.data}"
    )
    assert(!typedEvents.head.data.contains("\r"), s"Typed payload contains raw CR: ${typedEvents.head.data}")

    val (rawStatus, rawContentType, rawBody) = fetchSse(router, "/sse/raw")
    assertEquals(rawStatus, StatusCode.Ok)
    assert(
      rawContentType.exists(_.toLowerCase(java.util.Locale.ROOT).startsWith("text/event-stream")),
      s"Missing raw event-stream Content-Type: $rawContentType"
    )
    assertEquals(countOccurrences(rawBody, "\n\n"), 1, s"Raw SSE injected an event boundary: $rawBody")
    val rawEvents = parseSse(rawBody)
    assertEquals(rawEvents.size, 1, s"Raw SSE parsed into multiple events: $rawBody")
    assertEquals(rawEvents.head.data, adversarialPayload.replace("\r\n", "\n"))
    assert(rawBody.contains("data: data: injected"), s"Raw injection line was not prefixed with data:: $rawBody")
  }

  test("bounded SSE event flood delivers 1,000 events in order") {
    requireHostileMode()
    val router = sseRouter(new AtomicInteger(0), 0)

    val (status, contentType, body) = fetchSse(router, "/sse/flood")
    assertEquals(status, StatusCode.Ok)
    assert(
      contentType.exists(_.toLowerCase(java.util.Locale.ROOT).startsWith("text/event-stream")),
      s"Missing event-stream Content-Type: $contentType"
    )
    val events = parseSse(body)
    assertEquals(events.size, 1000, s"Expected 1,000 events, got ${events.size}")
    assertEquals(events.map(_.data), (0 until 1000).map(i => s"e$i").toList)
  }

  private def earlyDisconnect(address: ServerAddress, path: String): Unit = {
    val socket = new Socket()
    try {
      socket.setSoTimeout(3000)
      socket.connect(new InetSocketAddress(address.host, address.port), 3000)
      socket.setSoLinger(true, 0)
      val out = socket.getOutputStream
      out.write(
        s"GET $path HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
      )
      out.flush()
      val in = socket.getInputStream
      val buffer = new Array[Byte](256)
      var read = 0
      var done = false
      while read < buffer.length && !done do {
        val n = in.read(buffer, read, buffer.length - read)
        if n < 0 then done = true else read += n
      }
      assert(read > 0, "Expected SSE response bytes before disconnect")
    } finally Try(socket.close()): Unit
  }

  test("early SSE client disconnect stops the producer and stays within ResourceSnapshot bounds") {
    requireHostileMode()
    val total = 1_000_000
    val pulls = new AtomicInteger(0)
    val router = sseRouter(pulls, total)
    val config = HttpServerConfig.localhost.withPort(0).copy(acceptorThreads = 1, gracefulShutdownTimeout = 1.second)

    def cycle(): Long = {
      val pullsBefore = pulls.get()
      val started = System.nanoTime()
      val program = HttpServer.scoped(config)(router.toHandler) { server =>
        for {
          address <- server.start
          _ <- Eru.defer {
            earlyDisconnect(address, "/sse/infinite")
            Eru.succeed(())
          }
        } yield ()
      }
      program.attempt.unsafeRunSync() match {
        case EruResult.Success(_) => ()
        case EruResult.Failure(error) => fail(s"Early disconnect cycle failed: $error")
      }
      val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
      val cyclePulls = pulls.get() - pullsBefore
      assert(cyclePulls > 0, "Producer should have been pulled before the disconnect")
      assert(
        cyclePulls < 100_000,
        s"Producer was not stopped near the disconnect: $cyclePulls pulls of $total"
      )
      assert(elapsedMillis < 5000L, s"Early disconnect cleanup took ${elapsedMillis}ms")
      elapsedMillis
    }

    val _ = cycle()

    val before = ResourceSnapshot.capture()
    var i = 0
    while i < 5 do {
      val _ = cycle()
      i += 1
    }
    val after = ResourceSnapshot.capture()
    assertBounds(before, after)

    val (controlStatus, _, controlBody) = fetchSse(router, "/sse/control")
    assertEquals(controlStatus, StatusCode.Ok)
    val controlEvents = parseSse(controlBody)
    assertEquals(controlEvents.size, 1)
    assertEquals(controlEvents.head.event, Some("control"))
    assertEquals(controlEvents.head.data, "ok")
  }
}
