package org.ardaproject.melian.server

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*
import org.ardaproject.melian.ResponseContentType

/** Cross-site request forgery protection via the double-submit cookie pattern.
  *
  * Safe requests (GET, HEAD, OPTIONS, TRACE, QUERY) pass through; if the browser has no CSRF cookie
  * yet, one is issued and attached to the response. When `tokenResponseHeader` is set, safe
  * responses carry the current or newly issued token in that header. State-changing requests (POST,
  * PUT, PATCH, DELETE) must present the token twice -- in the cookie and in the configured header
  * -- and the two copies must match; anything else answers 403 Forbidden.
  *
  * The comparison is constant-time, so timing cannot be used to recover the token.
  */
object Csrf {

  final case class Config(
    cookieName: String = "__csrf",
    headerName: String = "X-CSRF-Token",
    secureCookie: Boolean = true,
    sameSite: SameSite = SameSite.Strict,
    path: String = "/",
    httpOnly: Boolean = true,
    tokenResponseHeader: Option[String] = Some("X-CSRF-Token")
  )

  private val secureRandom = new SecureRandom()

  private def newToken: String = {
    val bytes = new Array[Byte](32)
    secureRandom.nextBytes(bytes)
    Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)
  }

  private def readCookieToken(request: Request[Body], config: Config): Option[String] =
    request.headers.getFirst(HeaderNames.Cookie).flatMap { cookieHeader =>
      Cookie.parseCookie(cookieHeader.value).attempt.unsafeRunSync() match {
        case org.ardaproject.eru.Result.Success(cookies) =>
          cookies.find(_.name == config.cookieName).map(_.value)
        case org.ardaproject.eru.Result.Failure(_) => None
      }
    }

  /** Constant-time token comparison. */
  private def tokensMatch(a: String, b: String): Boolean =
    MessageDigest.isEqual(
      a.getBytes(java.nio.charset.StandardCharsets.UTF_8),
      b.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    )

  private def forbidden: Response[Body] =
    ResponseContentType.ensureSync(
      Response(StatusCode.Forbidden, Headers.empty, Body.text("CSRF token missing or invalid"))
    )

  private def issueCookie(value: String, config: Config): Eru[HttpError, Cookie] =
    Cookie
      .of(
        name = config.cookieName,
        value = value,
        path = Some(config.path),
        secure = config.secureCookie,
        httpOnly = config.httpOnly,
        sameSite = Some(config.sameSite)
      )
      .mapError(err => HttpError.InvalidResponse(InvalidResponse(err.message, "Set-Cookie header")))

  private def setTokenHeader(
    response: Response[Body],
    token: String,
    config: Config
  ): Eru[HttpError, Response[Body]] =
    config.tokenResponseHeader match {
      case Some(name) =>
        response
          .setHeader(name, token)
          .mapError { case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
            HttpError.InvalidResponse(InvalidResponse(err.toString, "CSRF token response header"))
          }
      case None => Eru.succeed(response)
    }

  def middleware(config: Config = Config())(
    inner: Request[Body] => Eru[HttpError, Response[Body]]
  ): Request[Body] => Eru[HttpError, Response[Body]] = { (request: Request[Body]) =>
    val cookieToken = readCookieToken(request, config)

    if request.method.isSafe then
      inner(request).flatMap { response =>
        cookieToken match {
          case Some(existing) => setTokenHeader(response, existing, config)
          case None =>
            val token = newToken
            // addCookie (eru-http 1.0.0-alpha.2) appends to Set-Cookie — the one field RFC 9110
            // Section 5.5 exempts from list combination — so other cookie-issuing middleware
            // (e.g. Session) may add its own cookie to the same response.
            issueCookie(token, config).flatMap { cookie =>
              response
                .addCookie(cookie)
                .mapError { case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
                  HttpError.InvalidResponse(InvalidResponse(err.toString, "Set-Cookie header"))
                }
                .flatMap(updated => setTokenHeader(updated, token, config))
            }
        }
      }
    else {
      val headerToken = request.headers.getFirst(config.headerName).map(_.value)
      (cookieToken, headerToken) match {
        case (Some(cookie), Some(headerValue)) if tokensMatch(cookie, headerValue) => inner(request)
        case _ => Eru.succeed(forbidden)
      }
    }
  }
}
