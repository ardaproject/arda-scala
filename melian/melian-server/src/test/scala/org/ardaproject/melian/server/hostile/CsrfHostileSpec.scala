package org.ardaproject.melian.server.hostile

import java.util.concurrent.atomic.AtomicInteger

import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.eru.{Eru, Result as EruResult}
import org.ardaproject.melian.server.Csrf

class CsrfHostileSpec extends HostileTestBase {

  private val okHandler: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
    Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
  }

  private def countingHandler(counter: AtomicInteger): Request[Body] => Eru[HttpError, Response[Body]] = { request =>
    counter.incrementAndGet(): Unit
    okHandler(request)
  }

  private def baseRequest(
    method: Method,
    path: String,
    headerPairs: List[(String, String)],
    body: Body
  ): Request[Body] = {
    val base = Request(method, Uri.http("localhost", path = path), Headers.empty, body)
    headerPairs
      .foldLeft[Eru[Any, Request[Body]]](Eru.succeed(base)) { case (acc, (name, value)) =>
        acc.flatMap(_.addHeader(name, value))
      }
      .unsafeRunSync()
  }

  private def get(path: String, headerPairs: List[(String, String)] = Nil): Request[Body] =
    baseRequest(Method.GET, path, headerPairs, Body.empty)

  private def post(path: String, headerPairs: List[(String, String)]): Request[Body] =
    baseRequest(Method.POST, path, headerPairs, Body.text("data", MediaType.textPlain))

  private def run(
    handler: Request[Body] => Eru[HttpError, Response[Body]],
    request: Request[Body]
  ): Response[Body] = handler(request).unsafeRunSync()

  private def header(response: Response[Body], name: String): Option[String] =
    response.headers.getFirst(name).map(_.value)

  private def setCookies(response: Response[Body]): List[String] =
    response.headers.get("Set-Cookie").toList.flatten.map(_.value)

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

  private def cookieToken(setCookie: String): String = {
    val pair = setCookie.takeWhile(_ != ';')
    assert(pair.startsWith("__csrf="), s"Unexpected CSRF cookie: $setCookie")
    pair.stripPrefix("__csrf=")
  }

  private def assertBounds(before: ResourceSnapshot, after: ResourceSnapshot): Unit = {
    val delta = after.minus(before)
    val heapMb = delta.heapUsedBytes / (1024 * 1024)
    assert(heapMb < 50L, s"Retained heap delta ${heapMb}MB exceeded 50MB bound: $delta")
    assert(delta.threadCount <= 8, s"Thread delta exceeded bound: $delta")
    if ResourceSnapshot.fdCountSupported then
      assert(delta.openFileDescriptors <= 8L, s"FD delta exceeded bound: $delta")
  }

  test(
    "repeated missing, mismatched, wrong-length, and invalid-character tokens answer 403 without invoking the inner handler"
  ) {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val handler = Csrf.middleware(Csrf.Config())(countingHandler(calls))

    val invalidPosts: List[(String, Request[Body])] = List(
      "missing cookie" -> post("/submit", List("X-CSRF-Token" -> "tok123")),
      "missing header" -> post("/submit", List("Cookie" -> "__csrf=tok123")),
      "mismatched pair" -> post("/submit", List("Cookie" -> "__csrf=tok123", "X-CSRF-Token" -> "other")),
      "wrong-length pair" -> post(
        "/submit",
        List("Cookie" -> "__csrf=short", "X-CSRF-Token" -> "shorter-but-different")
      ),
      "invalid cookie characters" -> post(
        "/submit",
        List("Cookie" -> "__csrf=bad value", "X-CSRF-Token" -> "bad value")
      ),
      "duplicate cookie with first mismatch" -> post(
        "/submit",
        List("Cookie" -> "__csrf=evil; __csrf=tok123", "X-CSRF-Token" -> "tok123")
      )
    )

    var iteration = 0
    while iteration < 20 do {
      invalidPosts.foreach { case (label, request) =>
        val response = run(handler, request)
        assertEquals(response.status, StatusCode.Forbidden, s"Expected 403 for $label on iteration $iteration")
        assertEquals(header(response, "Content-Type"), Some("text/plain; charset=utf-8"))
        assertEquals(bodyText(response), "CSRF token missing or invalid")
        assertEquals(header(response, "X-CSRF-Token"), None, s"403 for $label must not carry a token header")
      }
      iteration += 1
    }
    assertEquals(calls.get(), 0, "Invalid state-changing requests must not invoke the inner handler")

    val matching = run(
      handler,
      post("/submit", List("Cookie" -> "__csrf=tok123", "X-CSRF-Token" -> "tok123"))
    )
    assertEquals(matching.status, StatusCode.Ok)
    assertEquals(calls.get(), 1, "Matching cookie and header should invoke the inner handler")
  }

  test("duplicate cookie precedence and path-unbound tokens follow measured behavior (documented gaps)") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val handler = Csrf.middleware(Csrf.Config())(countingHandler(calls))

    val duplicateFirstMatches = run(
      handler,
      post("/submit", List("Cookie" -> "__csrf=tok123; __csrf=evil", "X-CSRF-Token" -> "tok123"))
    )
    assertEquals(duplicateFirstMatches.status, StatusCode.Ok)
    assertEquals(calls.get(), 1, "First matching duplicate cookie value is used and invokes the inner handler")

    val duplicateFirstMismatches = run(
      handler,
      post("/submit", List("Cookie" -> "__csrf=evil; __csrf=tok123", "X-CSRF-Token" -> "tok123"))
    )
    assertEquals(duplicateFirstMismatches.status, StatusCode.Forbidden)
    assertEquals(calls.get(), 1, "Duplicate cookie with a mismatching first value must not invoke the inner handler")

    val safeA = run(handler, get("/a/page"))
    assertEquals(safeA.status, StatusCode.Ok)
    val cookieA = header(safeA, "Set-Cookie").getOrElse(fail("Missing CSRF cookie for /a/page"))
    val tokenA = header(safeA, "X-CSRF-Token").getOrElse(fail("Missing X-CSRF-Token for /a/page"))
    assertEquals(tokenA, cookieToken(cookieA))

    val safeB = run(handler, get("/b/page"))
    assertEquals(safeB.status, StatusCode.Ok)
    val cookieB = header(safeB, "Set-Cookie").getOrElse(fail("Missing CSRF cookie for /b/page"))
    val tokenB = header(safeB, "X-CSRF-Token").getOrElse(fail("Missing X-CSRF-Token for /b/page"))
    assertEquals(tokenB, cookieToken(cookieB))
    assert(tokenA != tokenB, "Independent safe requests must issue distinct tokens")

    val callsBeforeCrossPath = calls.get()
    val crossPathMismatch = run(
      handler,
      post("/submit", List("Cookie" -> s"__csrf=$tokenA", "X-CSRF-Token" -> tokenB))
    )
    assertEquals(crossPathMismatch.status, StatusCode.Forbidden)
    assertEquals(calls.get(), callsBeforeCrossPath, "Mismatched cross-path tokens must not invoke the inner handler")

    val crossPathMatch = run(
      handler,
      post("/other/submit", List("Cookie" -> s"__csrf=$tokenA", "X-CSRF-Token" -> tokenA))
    )
    assertEquals(
      crossPathMatch.status,
      StatusCode.Ok,
      "A matching cookie+header pair issued at another path is accepted; tokens are not path-bound"
    )
    assertEquals(calls.get(), callsBeforeCrossPath + 1)
  }

  test(
    "safe requests issue HttpOnly cookie and default token header, readable opt-in omits both, and invalid header config fails at request time"
  ) {
    requireHostileMode()
    val defaultConfig = Csrf.Config()
    assertEquals(defaultConfig.httpOnly, true)
    assertEquals(defaultConfig.tokenResponseHeader, Some("X-CSRF-Token"))

    val handler = Csrf.middleware(defaultConfig)(okHandler)
    val safe = run(handler, get("/page"))
    assertEquals(safe.status, StatusCode.Ok)
    val setCookie = header(safe, "Set-Cookie").getOrElse(fail("Missing CSRF cookie"))
    assert(setCookie.startsWith("__csrf="), s"Unexpected CSRF cookie: $setCookie")
    assert(setCookie.contains("Secure"), s"Cookie must be Secure: $setCookie")
    assert(setCookie.contains("HttpOnly"), s"Cookie must be HttpOnly: $setCookie")
    assert(setCookie.contains("SameSite=Strict"), s"Cookie must be SameSite=Strict: $setCookie")
    assertEquals(header(safe, "X-CSRF-Token"), Some(cookieToken(setCookie)))
    assertEquals(bodyText(safe), "ok")

    val existing = run(handler, get("/page", List("Cookie" -> "__csrf=existing-token")))
    assertEquals(existing.status, StatusCode.Ok)
    assertEquals(setCookies(existing), Nil, "An existing CSRF cookie must not be re-issued")
    assertEquals(header(existing, "X-CSRF-Token"), Some("existing-token"))

    val readable = Csrf.middleware(Csrf.Config(httpOnly = false, tokenResponseHeader = None))(okHandler)
    val readableResponse = run(readable, get("/page"))
    assertEquals(readableResponse.status, StatusCode.Ok)
    val readableCookie = header(readableResponse, "Set-Cookie").getOrElse(fail("Missing readable CSRF cookie"))
    assert(readableCookie.startsWith("__csrf="), s"Unexpected CSRF cookie: $readableCookie")
    assert(readableCookie.contains("Secure"), s"Readable cookie must be Secure: $readableCookie")
    assert(readableCookie.contains("SameSite=Strict"), s"Readable cookie must be SameSite=Strict: $readableCookie")
    assert(!readableCookie.contains("HttpOnly"), s"Readable cookie must omit HttpOnly: $readableCookie")
    assertEquals(header(readableResponse, "X-CSRF-Token"), None)

    val readableToken = cookieToken(readableCookie)
    val readablePost = run(
      readable,
      post("/submit", List("Cookie" -> s"__csrf=$readableToken", "X-CSRF-Token" -> readableToken))
    )
    assertEquals(readablePost.status, StatusCode.Ok)

    val invalidHeader = Csrf.middleware(Csrf.Config(tokenResponseHeader = Some("Bad Header")))(okHandler)
    invalidHeader(get("/page", List("Cookie" -> "__csrf=known-token-123"))).attempt.unsafeRunSync() match {
      case EruResult.Failure(HttpError.InvalidResponse(error)) =>
        assertEquals(error.rfc, "CSRF token response header")
        assert(!error.toString.contains("known-token-123"), s"Token leaked into invalid header error: $error")
      case other => fail(s"Expected HttpError.InvalidResponse from invalid tokenResponseHeader, got: $other")
    }
  }

  test("bounded CSRF repetitions stay within ResourceSnapshot bounds") {
    requireHostileMode()
    val handler = Csrf.middleware(Csrf.Config())(okHandler)
    val requests = List(
      get("/page"),
      post("/submit", List("Cookie" -> "__csrf=tok123", "X-CSRF-Token" -> "tok123")),
      post("/submit", List("Cookie" -> "__csrf=tok123; __csrf=evil", "X-CSRF-Token" -> "tok123")),
      post("/submit", List("Cookie" -> "__csrf=evil; __csrf=tok123", "X-CSRF-Token" -> "tok123")),
      post("/submit", List("X-CSRF-Token" -> "missing-cookie")),
      post("/submit", List("Cookie" -> "__csrf=bad value", "X-CSRF-Token" -> "bad value"))
    )

    var w = 0
    while w < 20 do {
      requests.foreach { request =>
        val _ = run(handler, request)
      }
      w += 1
    }
    val before = ResourceSnapshot.capture()
    var iteration = 0
    while iteration < 100 do {
      requests.foreach { request =>
        val _ = run(handler, request)
      }
      iteration += 1
    }
    val after = ResourceSnapshot.capture()
    assertBounds(before, after)
  }
}
