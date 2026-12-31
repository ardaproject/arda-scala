package org.ardaproject.melian.router

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.{Headers, MediaType}
import org.ardaproject.melian.RequestError

/** Shared request `Content-Type` validation for the `Json`, `Coded`, and `Form` body markers.
  *
  * The header value is parsed with [[MediaType.parse]], which trims the value and lowercases the
  * type, subtype, and parameter names with `Locale.ROOT`. Validation matches the parsed main type
  * and subtype against the marker's declared media types and ignores parameters such as
  * `charset=utf-8`.
  */
object ContentTypeValidation {

  /** Requires a parseable `Content-Type` header matching one of `expected`.
    *
    * A missing header answers 415 [[RequestError.UnsupportedMediaType]] with `actual = None`. A
    * malformed header answers 400 [[RequestError.DecodeFailed]] whose message names `Content-Type`.
    * A parsed media type outside `expected` answers 415 with `actual = Some(parsed)`. Parameters
    * are ignored while matching, so `application/json; charset=utf-8` matches `application/json`.
    *
    * @param headers
    *   the request headers to read `Content-Type` from
    * @param expected
    *   the media types the body marker accepts
    * @return
    *   the parsed media type on success, or the mapped [[RequestError]]
    */
  def require(headers: Headers, expected: List[MediaType]): Eru[RequestError, MediaType] =
    headers.contentTypeRaw match {
      case None => Eru.fail(RequestError.UnsupportedMediaType(expected, None))
      case Some(raw) =>
        MediaType
          .parse(raw)
          .mapError(err => RequestError.DecodeFailed(List(s"Invalid Content-Type header: ${err.reason}")))
          .flatMap { parsed =>
            if expected.exists(matches(parsed, _)) then Eru.succeed(parsed)
            else Eru.fail(RequestError.UnsupportedMediaType(expected, Some(parsed)))
          }
    }

  private def matches(parsed: MediaType, expected: MediaType): Boolean =
    parsed.mainType.equalsIgnoreCase(expected.mainType) && parsed.subType.equalsIgnoreCase(expected.subType)
}
