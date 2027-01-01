package org.ardaproject.melian.server

import munit.FunSuite

import java.io.{ByteArrayOutputStream, EOFException, InputStream}
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.server.{HttpServerConfig, Middleware}
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.{Decoder, Encoder, JsonDecoders}

import JsonDecoders.given

class StatefulMiddlewareSpec extends FunSuite {

  private def get(path: String, headerPairs: List[(String, String)] = Nil): Request[Body] = {
    val base = Request(Method.GET, Uri.http("localhost", path = path), Headers.empty, Body.empty)
    headerPairs
      .foldLeft[Eru[Any, Request[Body]]](Eru.succeed(base)) { case (acc, (name, value)) =>
        acc.flatMap(_.addHeader(name, value))
      }
      .unsafeRunSync()
  }

  private def post(path: String, body: String, headerPairs: List[(String, String)] = Nil): Request[Body] = {
    val base = Request(
      Method.POST,
      Uri.http("localhost", path = path),
      Headers.empty,
      Body.text(body, MediaType.textPlain)
    )
    headerPairs
      .foldLeft[Eru[Any, Request[Body]]](Eru.succeed(base)) { case (acc, (name, value)) =>
        acc.flatMap(_.addHeader(name, value))
      }
      .unsafeRunSync()
  }

  private def run(handler: Request[Body] => Eru[HttpError, Response[Body]], request: Request[Body]): Response[Body] =
    handler(request).unsafeRunSync()

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

  private def header(response: Response[Body], name: String): Option[String] =
    response.headers.getFirst(name).map(_.value)

  private val okHandler: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
    Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
  }

  private val drainBaseHandler: Request[Body] => Eru[HttpError, Response[Body]] = { request =>
    Eru.succeed(
      Response(StatusCode.Ok, Headers.empty, Body.text(s"base:${request.method.value}:${request.uri.path}"))
    )
  }

  // --- CSRF ---

  test("CSRF: a safe request without a cookie is issued one via Set-Cookie") {
    val handler = Csrf.middleware(Csrf.Config())(okHandler)
    val response = run(handler, get("/page"))

    assertEquals(response.status, StatusCode.Ok)
    val setCookie = header(response, "Set-Cookie")
    assert(setCookie.exists(_.startsWith("__csrf=")), s"Missing CSRF cookie: $setCookie")
    assert(setCookie.exists(_.contains("Secure")), s"Cookie must be Secure: $setCookie")
    assert(setCookie.exists(_.contains("HttpOnly")), s"Cookie must be HttpOnly: $setCookie")
  }

  test("CSRF: a state-changing request without matching token answers 403") {
    val handler = Csrf.middleware(Csrf.Config())(okHandler)

    val noToken = run(handler, post("/submit", "data"))
    assertEquals(noToken.status, StatusCode.Forbidden)
    assertEquals(header(noToken, "Content-Type"), Some("text/plain; charset=utf-8"))

    val mismatch = run(handler, post("/submit", "data", headerPairs = List("X-CSRF-Token" -> "abc")))
    assertEquals(mismatch.status, StatusCode.Forbidden)
    assertEquals(header(mismatch, "Content-Type"), Some("text/plain; charset=utf-8"))
  }

  test("CSRF: a state-changing request with matching cookie and header passes") {
    val handler = Csrf.middleware(Csrf.Config())(okHandler)
    val response = run(
      handler,
      post("/submit", "data", headerPairs = List("Cookie" -> "__csrf=tok123", "X-CSRF-Token" -> "tok123"))
    )

    assertEquals(response.status, StatusCode.Ok)
  }

  test("CSRF: a safe request with a cookie passes through unchanged") {
    val handler = Csrf.middleware(Csrf.Config())(okHandler)
    val response = run(handler, get("/page", headerPairs = List("Cookie" -> "__csrf=tok123")))

    assertEquals(response.status, StatusCode.Ok)
    assertEquals(header(response, "Set-Cookie"), None, "No new cookie should be issued")
  }

  // --- Session ---

  case class StoredUser(id: Int)

  given Encoder[StoredUser, JsonValue] = org.ardaproject.sarati.codec.Encoder.derived
  given Decoder[JsonValue, StoredUser] = org.ardaproject.sarati.codec.Decoder.derived
  given org.ardaproject.sarati.codec.Encoder[Int, JsonValue] =
    org.ardaproject.sarati.codec.JsonEncoders.given_Encoder_Int_JsonValue
  given org.ardaproject.sarati.codec.Encoder[String, JsonValue] =
    org.ardaproject.sarati.codec.JsonEncoders.given_Encoder_String_JsonValue

  test("Session: a request whose handler writes the session gets a fresh cookie") {
    val writer: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      val session = Session.current.getOrElse(fail("Session handle missing"))
      session.set("hello", "world")
      Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
    }
    val handler = Session.middleware(Session.Config(secure = false))(writer)
    val response = run(handler, get("/page"))

    val setCookie = header(response, "Set-Cookie")
    assert(setCookie.exists(_.startsWith("sid=")), s"Missing session cookie: $setCookie")
  }

  test("Session: a request that never touches the session issues no cookie") {
    val handler = Session.middleware(Session.Config())(okHandler)
    assertEquals(header(run(handler, get("/page")), "Set-Cookie"), None)
  }

  test("Session: state written in the handler is stored and read back by session id") {
    val store = new Session.InMemorySessionStore
    val config = Session.Config(secure = false, store = store)

    val writer: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      val session = Session.current.getOrElse(fail("Session handle missing"))
      session.set("user", StoredUser(42))
      Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("written")))
    }
    val handler = Session.middleware(config)(writer)

    val first = run(handler, get("/login"))
    val setCookie = header(first, "Set-Cookie").getOrElse(fail("Missing session cookie"))
    val sid = setCookie.split(";").head.stripPrefix("sid=")

    val reader: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      val session = Session.current.getOrElse(fail("Session handle missing"))
      val user = session.getAs[StoredUser]("user").getOrElse(fail("Stored user missing"))
      Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text(s"user-${user.id}")))
    }
    val second = run(Session.middleware(config)(reader), get("/me", headerPairs = List("Cookie" -> s"sid=$sid")))

    assertEquals(bodyText(second), "user-42")
  }

  test("Session: invalidate removes the store entry and expires the cookie") {
    val store = new Session.InMemorySessionStore
    val config = Session.Config(secure = false, store = store)

    val writer: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      val session = Session.current.getOrElse(fail("Session handle missing"))
      session.set("user", StoredUser(1))
      Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("written")))
    }
    val sid = {
      val first = run(Session.middleware(config)(writer), get("/login"))
      val setCookie = header(first, "Set-Cookie").getOrElse(fail("Missing session cookie"))
      setCookie.split(";").head.stripPrefix("sid=")
    }

    val logout: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      val session = Session.current.getOrElse(fail("Session handle missing"))
      session.invalidate()
      Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("bye")))
    }
    val response = run(Session.middleware(config)(logout), get("/logout", headerPairs = List("Cookie" -> s"sid=$sid")))

    val setCookie = header(response, "Set-Cookie").getOrElse(fail("Missing expiry cookie"))
    assert(setCookie.contains("Max-Age=0"), s"Cookie must expire: $setCookie")
    store.load(sid).unsafeRunSync() match {
      case None => ()
      case Some(data) => fail(s"Session should be removed, got: $data")
    }
  }

  // --- RateLimit ---

  test("RateLimit: requests within the window pass, then 429 with Retry-After") {
    val handler = RateLimit.middleware(RateLimit.Config(limit = 2, window = 10.seconds))(okHandler)

    val first = run(handler, get("/r"))
    assertEquals(first.status, StatusCode.Ok)
    val second = run(handler, get("/r"))
    assertEquals(second.status, StatusCode.Ok)
    val third = run(handler, get("/r"))
    assertEquals(third.status.value, 429)
    assert(
      header(third, "Retry-After").exists(_.forall(_.isDigit)),
      s"Retry-After must be delta-seconds: ${header(third, "Retry-After")}"
    )
    assertEquals(header(third, "Content-Type"), Some("text/plain; charset=utf-8"))
  }

  test("RateLimit: keys are independent") {
    val handler = RateLimit.middleware(
      RateLimit.Config(limit = 1, window = 10.seconds, keyExtractor = (r: Request[Body]) => r.uri.path)
    )(okHandler)

    assertEquals(run(handler, get("/a")).status, StatusCode.Ok)
    assertEquals(run(handler, get("/a")).status.value, 429)
    assertEquals(run(handler, get("/b")).status, StatusCode.Ok, "A different key must have its own window")
  }

  test("RateLimit: the window resets after it elapses") {
    // M21: melian-audit-findings-v2-2026-12-30.md; deterministic injected clock replaces
    // the timing-sensitive sleep-based version.
    val now = new AtomicLong(0L)
    val store = new RateLimit.InMemoryRateLimitStore(nanoTime = () => now.get())
    val handler = RateLimit.middleware(
      RateLimit.Config(limit = 1, window = 50.millis, store = store, keyExtractor = (r: Request[Body]) => r.uri.path)
    )(okHandler)

    assertEquals(run(handler, get("/w")).status, StatusCode.Ok)
    val limited = run(handler, get("/w"))
    assertEquals(limited.status.value, 429)
    assert(
      header(limited, "Retry-After").exists(_.forall(_.isDigit)),
      s"Retry-After must be delta-seconds: ${header(limited, "Retry-After")}"
    )

    // Advance past the 50ms window; the next request starts a new one.
    now.set(51.millis.toNanos)
    assertEquals(run(handler, get("/w")).status, StatusCode.Ok)
  }

  // --- Graceful shutdown (drain-aware health) ---

  test("RunningServer.stop flips the drain state and stops the server") {
    given org.ardaproject.eru.EruRuntime = org.ardaproject.eru.EruRuntime.shared

    val router = org.ardaproject.melian.router.Router.builder
      .get("/", okHandlerMelian)
      .get("/health", okHandlerMelian)
      .build
      .getOrElse(fail("build failed"))
    val config = HttpServerConfig.localhost.withPort(0)
    val running = MelianServer.start(config, router, ShutdownConfig(gracePeriod = 1.second)).unsafeRunSync()

    assert(running.isRunning, "The server must be running after start")
    assert(!running.isDraining, "A fresh server must not be draining")
    assert(running.address.port > 0, s"An ephemeral port must resolve to the bound port: ${running.address}")

    try {
      val health = sendAndRead(running.address, "GET /health HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
      assertEquals(health.status, 200)
      assertEquals(health.body, "ok")
    } finally running.stop.unsafeRunSync()

    assert(!running.isRunning, "The server must be stopped after stop")
    assert(running.isDraining, "Draining must be flagged once stop has begun")
  }

  test("drainAwareHandler passes health and non-health requests through while healthy") {
    // M21: melian-audit-findings-v2-2026-12-30.md; exercise the production wrapper directly.
    val handler = MelianServer.drainAwareHandler(drainBaseHandler, new AtomicBoolean(false), ShutdownConfig())

    val health = run(handler, get("/health"))
    assertEquals(health.status, StatusCode.Ok)
    assertEquals(bodyText(health), "base:GET:/health")

    val app = run(handler, get("/app"))
    assertEquals(app.status, StatusCode.Ok)
    assertEquals(bodyText(app), "base:GET:/app")
  }

  test("drainAwareHandler answers 503 on GET health only while draining") {
    // M21: melian-audit-findings-v2-2026-12-30.md; exercise the production wrapper directly.
    val draining = new AtomicBoolean(true)
    val handler = MelianServer.drainAwareHandler(drainBaseHandler, draining, ShutdownConfig())

    val health = run(handler, get("/health"))
    assertEquals(health.status, StatusCode.ServiceUnavailable)
    assertEquals(header(health, "Content-Type"), Some("text/plain; charset=utf-8"))
    assertEquals(bodyText(health), "draining")

    val app = run(handler, get("/app"))
    assertEquals(app.status, StatusCode.Ok)
    assertEquals(bodyText(app), "base:GET:/app")

    val postHealth = run(handler, post("/health", "data"))
    assertEquals(postHealth.status, StatusCode.Ok)
    assertEquals(bodyText(postHealth), "base:POST:/health")
  }

  test("drainAwareHandler leaves health to the application when healthDuringDrain is true") {
    // M21: melian-audit-findings-v2-2026-12-30.md; exercise the production wrapper directly.
    val handler = MelianServer.drainAwareHandler(
      drainBaseHandler,
      new AtomicBoolean(true),
      ShutdownConfig(healthDuringDrain = true)
    )

    val health = run(handler, get("/health"))
    assertEquals(health.status, StatusCode.Ok)
    assertEquals(bodyText(health), "base:GET:/health")
  }

  test("drainAwareHandler respects a custom healthPath") {
    // M21: melian-audit-findings-v2-2026-12-30.md; exercise the production wrapper directly.
    val handler = MelianServer.drainAwareHandler(
      drainBaseHandler,
      new AtomicBoolean(true),
      ShutdownConfig(healthPath = "/readyz")
    )

    val readyz = run(handler, get("/readyz"))
    assertEquals(readyz.status, StatusCode.ServiceUnavailable)
    assertEquals(bodyText(readyz), "draining")

    val health = run(handler, get("/health"))
    assertEquals(health.status, StatusCode.Ok)
    assertEquals(bodyText(health), "base:GET:/health")
  }

  private def okHandlerMelian: () => Eru[Nothing, org.ardaproject.melian.Ok[String]] =
    () => Eru.succeed(org.ardaproject.melian.Ok("ok"))

  private final case class RawResponse(
    statusLine: String,
    headers: List[(String, String)],
    body: String
  ) {
    def status: Int = statusLine.split(" ", 3)(1).toInt
    def header(name: String): Option[String] =
      headers.collectFirst { case (n, v) if n.equalsIgnoreCase(name) => v }
  }

  private def addResponseHeader(name: String, value: String): Middleware = handler =>
    request =>
      handler(request).flatMap { response =>
        response
          .setHeader(name, value)
          .mapError(e => HttpError.InvalidResponse(InvalidResponse(e.toString, s"$name header")): HttpError)
      }

  private def readHeaderLine(in: InputStream): String = {
    val out = new ByteArrayOutputStream()
    var line = ""
    var reading = true
    while reading do {
      val b = in.read()
      if b < 0 then throw new EOFException("EOF while reading HTTP line")
      if b == '\n' then {
        val bytes = out.toByteArray
        val len = if bytes.nonEmpty && bytes.last == '\r' then bytes.length - 1 else bytes.length
        line = new String(bytes, 0, len, StandardCharsets.ISO_8859_1)
        reading = false
      } else out.write(b)
    }
    line
  }

  private def readResponse(in: InputStream): RawResponse = {
    val statusLine = readHeaderLine(in)
    val headers = ListBuffer.empty[(String, String)]
    var line = readHeaderLine(in)
    while line.nonEmpty do {
      val colon = line.indexOf(':')
      if colon > 0 then headers += (line.substring(0, colon).trim -> line.substring(colon + 1).trim)
      line = readHeaderLine(in)
    }
    val contentLength = headers.collectFirst {
      case (name, value) if name.equalsIgnoreCase("Content-Length") => value.toInt
    }.getOrElse(0)
    val body = new Array[Byte](contentLength)
    var read = 0
    while read < contentLength do {
      val n = in.read(body, read, contentLength - read)
      if n < 0 then throw new EOFException(s"EOF at $read of $contentLength body bytes")
      read += n
    }
    RawResponse(statusLine, headers.toList, new String(body, StandardCharsets.UTF_8))
  }

  private def sendAndRead(address: org.ardaproject.eru.http.server.ServerAddress, request: String): RawResponse = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(3000)
      socket.getOutputStream.write(request.getBytes(StandardCharsets.US_ASCII))
      socket.getOutputStream.flush()
      readResponse(socket.getInputStream)
    } finally Try(socket.close()): Unit
  }

  test("MelianServer.start with middleware applies middleware and serves the route over HTTP/1.1") {
    // M23: melian-closeout-goal.md objective 4; melian-closeout-decisions-2026-12-30.md;
    // melian-audit-findings-v2-2026-12-30.md M23.
    given org.ardaproject.eru.EruRuntime = org.ardaproject.eru.EruRuntime.shared

    val router = org.ardaproject.melian.router.Router.builder
      .get("/hello", okHandlerMelian)
      .build
      .getOrElse(fail("build failed"))
    val running = MelianServer
      .start(HttpServerConfig.localhost.withPort(0), router, addResponseHeader("X-Middleware", "applied"))
      .unsafeRunSync()

    try {
      val response = sendAndRead(running.address, "GET /hello HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
      assertEquals(response.status, 200)
      assertEquals(response.header("X-Middleware"), Some("applied"))
      assertEquals(response.body, "ok")
    } finally running.stop.unsafeRunSync()
  }

  test("MelianServer.start accepts middleware with an explicit ShutdownConfig") {
    // M23: melian-closeout-goal.md objective 4; melian-closeout-decisions-2026-12-30.md;
    // melian-audit-findings-v2-2026-12-30.md M23.
    given org.ardaproject.eru.EruRuntime = org.ardaproject.eru.EruRuntime.shared

    val router = org.ardaproject.melian.router.Router.builder
      .get("/hello", okHandlerMelian)
      .build
      .getOrElse(fail("build failed"))
    val running = MelianServer
      .start(
        HttpServerConfig.localhost.withPort(0),
        router,
        addResponseHeader("X-Middleware", "explicit"),
        ShutdownConfig(gracePeriod = 1.second)
      )
      .unsafeRunSync()

    try {
      val response = sendAndRead(running.address, "GET /hello HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
      assertEquals(response.status, 200)
      assertEquals(response.header("X-Middleware"), Some("explicit"))
      assertEquals(response.body, "ok")
    } finally running.stop.unsafeRunSync()
  }

  test("Csrf and Session compose without clobbering each other's Set-Cookie") {
    val sessionWriter: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      val session = Session.current.getOrElse(fail("Session handle missing"))
      session.set("hello", "world")
      Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
    }
    val handler = Csrf.middleware(Csrf.Config())(Session.middleware(Session.Config(secure = false))(sessionWriter))
    val response = run(handler, get("/start"))

    val cookies = response.headers.get("Set-Cookie").toList.flatten.map(_.value)
    assertEquals(cookies.size, 2, s"Both middlewares must issue their cookie: $cookies")
    assert(cookies.exists(_.startsWith("sid=")), s"Missing session cookie: $cookies")
    assert(cookies.exists(_.startsWith("__csrf=")), s"Missing CSRF cookie: $cookies")
  }

  test("Session: an unknown session id is replaced with a fresh one when the session is written") {
    val config = Session.Config(secure = false)
    val writer: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      val session = Session.current.getOrElse(fail("Session handle missing"))
      session.set("seen", "yes")
      Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
    }
    val handler = Session.middleware(config)(writer)

    val response = run(handler, get("/page", headerPairs = List("Cookie" -> "sid=attacker-known")))
    val setCookie = header(response, "Set-Cookie").getOrElse(fail("Missing session cookie"))
    val freshId = setCookie.split(";").head.stripPrefix("sid=")
    assert(freshId != "attacker-known", "A client-supplied unknown id must never be reused")

    // The issued id is sticky: presenting it again resolves the same session, and a write
    // refreshes the cookie under the same id rather than minting a new one.
    val second = run(handler, get("/page", headerPairs = List("Cookie" -> s"sid=$freshId")))
    val secondCookie = header(second, "Set-Cookie").getOrElse(fail("Missing cookie"))
    val secondId = secondCookie.split(";").head.stripPrefix("sid=")
    assertEquals(secondId, freshId, "The issued id must be sticky across requests")
  }

  // Corrected under M12 (melian-closeout-decisions-2026-12-30.md; audit v2 M12): the store enforces
  // maxTrackedKeys as a hard cap and answers Limited for new keys when the cap is full.
  test("RateLimit: tracking is bounded and stale windows are evicted") {
    val now = new AtomicLong(0L)
    val store = new RateLimit.InMemoryRateLimitStore(maxTrackedKeys = 4, nanoTime = () => now.get())
    val handler = RateLimit.middleware(
      RateLimit.Config(limit = 1, window = 50.millis, store = store, keyExtractor = (r: Request[Body]) => r.uri.path)
    )(okHandler)

    (1 to 4).foreach { i =>
      assertEquals(run(handler, get(s"/k$i")).status, StatusCode.Ok)
    }
    (5 to 6).foreach { i =>
      assertEquals(run(handler, get(s"/k$i")).status.value, 429)
    }
    assertEquals(store.trackedKeys, 4)

    now.addAndGet(51.millis.toNanos)
    assertEquals(run(handler, get("/fresh")).status, StatusCode.Ok)
    assertEquals(store.trackedKeys, 1)
  }
}
