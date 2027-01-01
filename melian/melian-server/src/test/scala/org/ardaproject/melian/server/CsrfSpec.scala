package org.ardaproject.melian.server

import munit.FunSuite

import org.ardaproject.eru.Eru
import org.ardaproject.eru.Result
import org.ardaproject.eru.http.*

class CsrfSpec extends FunSuite {

  private def request(
    method: Method,
    path: String,
    body: Body = Body.empty,
    headerPairs: List[(String, String)]
  ): Request[Body] = {
    val base = Request(method, Uri.http("localhost", path = path), Headers.empty, body)
    headerPairs
      .foldLeft[Eru[Any, Request[Body]]](Eru.succeed(base)) { case (acc, (name, value)) =>
        acc.flatMap(_.addHeader(name, value))
      }
      .unsafeRunSync()
  }

  private def get(path: String, headerPairs: List[(String, String)] = Nil): Request[Body] =
    request(Method.GET, path, headerPairs = headerPairs)

  private def post(path: String, headerPairs: List[(String, String)]): Request[Body] =
    request(Method.POST, path, Body.text("data", MediaType.textPlain), headerPairs)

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

  private val okHandler: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
    Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
  }

  test("CSRF: default safe GET issues an HttpOnly cookie and returns the token in X-CSRF-Token") {
    val config = Csrf.Config()
    assertEquals(config.httpOnly, true)
    assertEquals(config.tokenResponseHeader, Some("X-CSRF-Token"))

    val handler = Csrf.middleware(config)(okHandler)
    val response = run(handler, get("/page"))

    assertEquals(response.status, StatusCode.Ok)
    val setCookie = header(response, "Set-Cookie").getOrElse(fail("Missing CSRF cookie"))
    assert(setCookie.startsWith("__csrf="), s"Unexpected CSRF cookie: $setCookie")
    assert(setCookie.contains("Secure"), s"Cookie must be Secure: $setCookie")
    assert(setCookie.contains("HttpOnly"), s"Cookie must be HttpOnly: $setCookie")
    assert(setCookie.contains("SameSite=Strict"), s"Cookie must be SameSite=Strict: $setCookie")

    val headerToken = header(response, "X-CSRF-Token").getOrElse(fail("Missing X-CSRF-Token header"))
    assertEquals(headerToken, cookieToken(setCookie))
    assertEquals(bodyText(response), "ok")
  }

  test("CSRF: safe GET with an existing cookie returns the current token without issuing a cookie") {
    val handler = Csrf.middleware(Csrf.Config())(okHandler)
    val response = run(handler, get("/page", headerPairs = List("Cookie" -> "__csrf=tok123")))

    assertEquals(response.status, StatusCode.Ok)
    assertEquals(setCookies(response), Nil, "No new cookie should be issued")
    assertEquals(header(response, "X-CSRF-Token"), Some("tok123"))
  }

  test("CSRF: SPA flow delivers a token, accepts a matching POST, and rejects missing or mismatched tokens") {
    val handler = Csrf.middleware(Csrf.Config())(okHandler)

    val safe = run(handler, get("/page"))
    assertEquals(safe.status, StatusCode.Ok)
    val setCookie = header(safe, "Set-Cookie").getOrElse(fail("Missing CSRF cookie"))
    val token = header(safe, "X-CSRF-Token").getOrElse(fail("Missing X-CSRF-Token header"))
    assertEquals(token, cookieToken(setCookie))

    val accepted = run(
      handler,
      post("/submit", headerPairs = List("Cookie" -> s"__csrf=$token", "X-CSRF-Token" -> token))
    )
    assertEquals(accepted.status, StatusCode.Ok)

    val missingHeader = run(handler, post("/submit", headerPairs = List("Cookie" -> s"__csrf=$token")))
    assertEquals(missingHeader.status, StatusCode.Forbidden)
    assertEquals(header(missingHeader, "X-CSRF-Token"), None)

    val mismatchedHeader = run(
      handler,
      post("/submit", headerPairs = List("Cookie" -> s"__csrf=$token", "X-CSRF-Token" -> "wrong"))
    )
    assertEquals(mismatchedHeader.status, StatusCode.Forbidden)
    assertEquals(header(mismatchedHeader, "X-CSRF-Token"), None)

    val missingCookie = run(
      handler,
      post("/submit", headerPairs = List("X-CSRF-Token" -> token))
    )
    assertEquals(missingCookie.status, StatusCode.Forbidden)
    assertEquals(header(missingCookie, "X-CSRF-Token"), None)
  }

  test("CSRF: readable-cookie mode omits HttpOnly and the token header while POST still succeeds") {
    val config = Csrf.Config(httpOnly = false, tokenResponseHeader = None)
    val handler = Csrf.middleware(config)(okHandler)

    val response = run(handler, get("/page"))
    assertEquals(response.status, StatusCode.Ok)
    val setCookie = header(response, "Set-Cookie").getOrElse(fail("Missing CSRF cookie"))
    assert(setCookie.startsWith("__csrf="), s"Unexpected CSRF cookie: $setCookie")
    assert(setCookie.contains("Secure"), s"Cookie must be Secure: $setCookie")
    assert(setCookie.contains("SameSite=Strict"), s"Cookie must be SameSite=Strict: $setCookie")
    assert(!setCookie.contains("HttpOnly"), s"Readable cookie must omit HttpOnly: $setCookie")
    assertEquals(header(response, "X-CSRF-Token"), None)

    val token = cookieToken(setCookie)
    val accepted = run(
      handler,
      post("/submit", headerPairs = List("Cookie" -> s"__csrf=$token", "X-CSRF-Token" -> token))
    )
    assertEquals(accepted.status, StatusCode.Ok)

    val withDefaultHeader = Csrf.middleware(Csrf.Config(httpOnly = false))(okHandler)
    val defaultHeaderResponse = run(withDefaultHeader, get("/page"))
    val defaultHeaderCookie = header(defaultHeaderResponse, "Set-Cookie").getOrElse(fail("Missing CSRF cookie"))
    assert(!defaultHeaderCookie.contains("HttpOnly"), s"Readable cookie must omit HttpOnly: $defaultHeaderCookie")
    assertEquals(header(defaultHeaderResponse, "X-CSRF-Token"), Some(cookieToken(defaultHeaderCookie)))
  }

  test("CSRF: configurable token response header name is honored and None disables the header") {
    val custom = Csrf.middleware(Csrf.Config(tokenResponseHeader = Some("X-CSRF-New")))(okHandler)
    val customResponse = run(custom, get("/page"))
    val customCookie = header(customResponse, "Set-Cookie").getOrElse(fail("Missing CSRF cookie"))
    assertEquals(header(customResponse, "X-CSRF-New"), Some(cookieToken(customCookie)))
    assertEquals(header(customResponse, "X-CSRF-Token"), None)

    val disabled = Csrf.middleware(Csrf.Config(tokenResponseHeader = None))(okHandler)
    val newCookieResponse = run(disabled, get("/page"))
    assert(header(newCookieResponse, "Set-Cookie").isDefined, "A new cookie should still be issued")
    assertEquals(header(newCookieResponse, "X-CSRF-Token"), None)

    val existingCookieResponse = run(disabled, get("/page", headerPairs = List("Cookie" -> "__csrf=tok123")))
    assertEquals(setCookies(existingCookieResponse), Nil, "No new cookie should be issued")
    assertEquals(header(existingCookieResponse, "X-CSRF-Token"), None)
  }

  test("CSRF: default config keeps HttpOnly and accepts a matching cookie and header on POST") {
    val handler = Csrf.middleware(Csrf.Config())(okHandler)

    val safe = run(handler, get("/page"))
    val setCookie = header(safe, "Set-Cookie").getOrElse(fail("Missing CSRF cookie"))
    assert(setCookie.contains("HttpOnly"), s"Cookie must be HttpOnly: $setCookie")

    val accepted = run(
      handler,
      post("/submit", headerPairs = List("Cookie" -> "__csrf=tok123", "X-CSRF-Token" -> "tok123"))
    )
    assertEquals(accepted.status, StatusCode.Ok)
  }

  test("CSRF: an invalid tokenResponseHeader name maps to HttpError.InvalidResponse") {
    val handler = Csrf.middleware(Csrf.Config(tokenResponseHeader = Some("Bad Header")))(okHandler)
    handler(get("/page")).attempt.unsafeRunSync() match {
      case Result.Failure(HttpError.InvalidResponse(error)) =>
        assertEquals(error.rfc, "CSRF token response header")
      case other =>
        fail(s"Expected HttpError.InvalidResponse, got: $other")
    }
  }
}
