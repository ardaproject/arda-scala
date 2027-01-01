package org.ardaproject.melian.extraction

import org.ardaproject.eru.Eru
import org.ardaproject.melian.{ExtractionError, ExtractionSource}

/** Parse an HTTP header value into a typed value.
  *
  * Also carries the header name, since the mapping from Scala type to HTTP header name is part of
  * the typeclass (e.g., BearerToken -> "Authorization").
  */
trait FromHeader[A] {
  def headerName: String
  def parse(value: String): Eru[ExtractionError, A]
}

object FromHeader {

  def apply[A](using ev: FromHeader[A]): FromHeader[A] = ev

  final case class Authorization(value: String) derives CanEqual

  given FromHeader[Authorization] with {
    def headerName: String = "Authorization"
    def parse(value: String): Eru[ExtractionError, Authorization] =
      Eru.succeed(Authorization(value))
  }

  /** A parsed bearer token from the `Authorization` header.
    *
    * A value that is not prefixed with `Bearer ` fails with the fixed format hint
    * `expected = Some("Bearer <token>")` and `actual = None`; the client-supplied Authorization
    * value never appears in the error, under either sanitizer mode.
    */
  final case class BearerToken(token: String) derives CanEqual

  given FromHeader[BearerToken] with {
    def headerName: String = "Authorization"
    def parse(value: String): Eru[ExtractionError, BearerToken] =
      value match {
        case s"Bearer $token" => Eru.succeed(BearerToken(token))
        case _ =>
          Eru.fail(
            ExtractionError(
              ExtractionSource.Header,
              "Authorization",
              "expected Bearer token",
              Some("Bearer <token>"),
              None
            )
          )
      }
  }

  final case class Accept(value: String) derives CanEqual

  given FromHeader[Accept] with {
    def headerName: String = "Accept"
    def parse(value: String): Eru[ExtractionError, Accept] =
      Eru.succeed(Accept(value))
  }

  final case class ContentType(value: String) derives CanEqual

  given FromHeader[ContentType] with {
    def headerName: String = "Content-Type"
    def parse(value: String): Eru[ExtractionError, ContentType] =
      Eru.succeed(ContentType(value))
  }
}
