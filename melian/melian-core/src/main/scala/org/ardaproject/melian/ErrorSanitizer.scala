package org.ardaproject.melian

import org.ardaproject.eru.http.MediaType

/** Controls how much detail error responses expose to clients.
  *
  * Production is the default for routers and server entry points. It replaces extraction messages
  * with generic source messages and clears extraction `expected` and `actual` while keeping
  * `source` and `field`; replaces parse and decode details; strips validation `code` while keeping
  * `path` and `message`; replaces a present client media type in 415 responses with
  * `MediaType("unknown", "unknown")` while keeping `expected`; replaces the `Accept` header in 406
  * responses with `"[redacted]"` while keeping `supported`; and recurses into `Composite` body
  * errors. Development passes error details through unchanged and is an explicit opt-in value, not
  * an implicit given. `BearerToken` parse errors omit the client credential in both modes because
  * the extractor never puts it in the error.
  */
trait ErrorSanitizer {

  /** Transforms `error` before it is rendered to the client. */
  def sanitize(error: RequestError): RequestError
}

object ErrorSanitizer {

  /** Production mode: strips internal type names, parser state, and client-supplied values from
    * errors while preserving source, field, validation path and message, and server-side expected
    * media types.
    *
    * Redaction markers: an unsupported media type replaces a present client media type with
    * `MediaType("unknown", "unknown")` while keeping `expected`, and `actual = None` stays `None`;
    * an unacceptable `Accept` header is replaced with `"[redacted]"` while keeping `supported`.
    * `Composite` extraction and body errors are sanitized recursively.
    */
  val production: ErrorSanitizer = new ErrorSanitizer {
    def sanitize(error: RequestError): RequestError = error match {
      case RequestError.ExtractionFailed(errors) =>
        RequestError.ExtractionFailed(sanitizeExtraction(errors))
      case RequestError.ParseFailed(_) =>
        RequestError.ParseFailed(List("Malformed request body"))
      case RequestError.DecodeFailed(_) =>
        RequestError.DecodeFailed(List("Invalid request body structure"))
      case RequestError.ValidationFailed(errors) =>
        RequestError.ValidationFailed(errors.map(e => e.copy(code = None)))
      case RequestError.BodyMissing =>
        RequestError.BodyMissing
      case RequestError.UnsupportedMediaType(expected, actual) =>
        RequestError.UnsupportedMediaType(expected, actual.map(_ => redactedMediaType))
      case RequestError.NotAcceptable(supported, _) =>
        RequestError.NotAcceptable(supported, redactedAcceptHeader)
      case RequestError.Composite(extraction, body) =>
        RequestError.Composite(sanitizeExtraction(extraction), body.map(sanitize))
    }

    private val redactedMediaType: MediaType = MediaType("unknown", "unknown")
    private val redactedAcceptHeader: String = "[redacted]"

    private def sanitizeExtraction(errors: Vector[ExtractionError]): Vector[ExtractionError] =
      errors.map(e =>
        e.copy(
          message = genericMessage(e.source),
          expected = None,
          actual = None
        )
      )

    private def genericMessage(source: ExtractionSource): String = source match {
      case ExtractionSource.Path => "Invalid path parameter"
      case ExtractionSource.Query => "Invalid query parameter"
      case ExtractionSource.Header => "Invalid header value"
    }
  }

  /** Development mode: explicit opt-in that passes all error details through unchanged.
    *
    * `Header[BearerToken]` parse errors still omit the client Authorization value because the
    * extractor does not put it in the error. Pass `ErrorSanitizer.development` explicitly:
    * `Router.builder...build(using ErrorSanitizer.development)` or
    * `Router.fromRoutes(routes)(using ErrorSanitizer.development)`.
    */
  val development: ErrorSanitizer = new ErrorSanitizer {
    def sanitize(error: RequestError): RequestError = error
  }
}
