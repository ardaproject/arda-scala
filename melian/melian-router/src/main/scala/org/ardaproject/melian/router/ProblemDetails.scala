package org.ardaproject.melian.router

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.{Body, MediaType, Response, StatusCode}
import org.ardaproject.melian.{ExtractionError, ExtractionSource, FieldError, RequestError, ResponseContentType}
import org.ardaproject.sarati.ast.json.{JsonValue, compactFormat, formatJson}

/** RFC 9457 Problem Details renderer for Melian's RequestError types.
  *
  * Produces `application/problem+json` responses from extraction, parsing, decoding, and validation
  * errors accumulated by the Girdle pipeline. Extraction entries render with `in`, `field`, and
  * `detail`; body entries render with `in: "body"`, a `stage` tag, and stage-specific fields.
  *
  * The renderer does not sanitize: [[Router]] applies the configured
  * [[org.ardaproject.melian.ErrorSanitizer]] first. Production markers render through the ordinary
  * detail fields (`unknown/unknown` for a redacted media type, `[redacted]` for a redacted Accept
  * header).
  */
object ProblemDetails {

  private val problemJsonMediaType: MediaType = MediaType("application", "problem+json")

  /* 422 and 406 ship in eru-http's StatusCode registry as of 1.0.0-alpha.2. */
  private val UnprocessableContent: StatusCode = StatusCode.UnprocessableContent
  private val NotAcceptable: StatusCode = StatusCode.NotAcceptable

  /** Renders `error` as an `application/problem+json` response with its variant-specific status. */
  def render(error: RequestError): Response[Body] = {
    val (status, json) = error match {
      case RequestError.ExtractionFailed(errors) =>
        (
          StatusCode.BadRequest,
          problem(
            "Bad Request",
            s"${errors.size} extraction error(s)",
            errors.toList.map(extractionEntry)
          )
        )
      case RequestError.ParseFailed(errors) =>
        (
          StatusCode.BadRequest,
          problem(
            "Bad Request",
            "Malformed request body",
            errors.map(e => bodyEntry("parse", Map("detail" -> JsonValue.Str(e))))
          )
        )
      case RequestError.DecodeFailed(errors) =>
        (
          StatusCode.BadRequest,
          problem(
            "Bad Request",
            "Invalid request body structure",
            errors.map(e => bodyEntry("decode", Map("detail" -> JsonValue.Str(e))))
          )
        )
      case RequestError.ValidationFailed(errors) =>
        (
          UnprocessableContent,
          problem(
            "Unprocessable Entity",
            s"${errors.size} validation error(s)",
            errors.toList.map(validationEntry)
          )
        )
      case RequestError.BodyMissing =>
        (
          StatusCode.BadRequest,
          problem(
            "Bad Request",
            "Request body is required",
            List(bodyEntry("body_missing", Map("detail" -> JsonValue.Str("Request body is required"))))
          )
        )
      case RequestError.UnsupportedMediaType(expected, actual) =>
        (
          StatusCode.UnsupportedMediaType,
          problem(
            "Unsupported Media Type",
            unsupportedMediaTypeDetail(expected, actual),
            List(
              bodyEntry(
                "unsupported_media_type",
                Map("detail" -> JsonValue.Str(unsupportedMediaTypeDetail(expected, actual)))
              )
            )
          )
        )
      case RequestError.NotAcceptable(supported, acceptHeader) =>
        (
          NotAcceptable,
          simple(
            "Not Acceptable",
            s"Accept header '$acceptHeader' matches none of ${supported.mkString(", ")}"
          )
        )
      case RequestError.Composite(extraction, body) =>
        val extractionEntries = extraction.toList.map(extractionEntry)
        val bodyEntriesList = body.toList.flatMap(bodyEntries)
        val entries = extractionEntries ++ bodyEntriesList
        val validationOnly = extraction.isEmpty && body.nonEmpty && body.forall(isValidationError)
        if validationOnly then
          (
            UnprocessableContent,
            problem("Unprocessable Entity", s"${entries.size} error(s)", entries)
          )
        else (StatusCode.BadRequest, problem("Bad Request", s"${entries.size} error(s)", entries))
    }
    ResponseContentType.ensureSync(
      Response(
        status,
        org.ardaproject.eru.http.Headers.empty,
        Body.text(formatJson(json, compactFormat), problemJsonMediaType)
      )
    )
  }

  /** The built-in global error tier: renders a domain error that no `ErrorRenderer` given and no
    * builder-level renderer claimed as a generic 500 problem+json. The error value is deliberately
    * not serialized -- `toString` of an arbitrary domain error can leak internals.
    */
  def renderDomainFallback(error: Any): Eru[Nothing, Response[Body]] = {
    val _ = error
    Eru.succeed(
      ResponseContentType.ensureSync(
        Response(
          StatusCode.InternalServerError,
          org.ardaproject.eru.http.Headers.empty,
          Body.text(
            formatJson(simple("Internal Server Error", "The server failed to process the request"), compactFormat),
            problemJsonMediaType
          )
        )
      )
    )
  }

  private def simple(title: String, detail: String): JsonValue =
    JsonValue.Object(
      Map(
        "type" -> JsonValue.Str("about:blank"),
        "title" -> JsonValue.Str(title),
        "detail" -> JsonValue.Str(detail)
      )
    )

  private def problem(title: String, detail: String, errors: List[JsonValue]): JsonValue =
    JsonValue.Object(
      Map(
        "type" -> JsonValue.Str("about:blank"),
        "title" -> JsonValue.Str(title),
        "detail" -> JsonValue.Str(detail),
        "errors" -> JsonValue.Array(errors)
      )
    )

  private def extractionEntry(e: ExtractionError): JsonValue =
    JsonValue.Object(
      Map(
        "in" -> JsonValue.Str(sourceToString(e.source)),
        "field" -> JsonValue.Str(e.field),
        "detail" -> JsonValue.Str(e.message)
      ) ++ e.expected.map(v => "expected" -> JsonValue.Str(v))
        ++ e.actual.map(v => "actual" -> JsonValue.Str(v))
    )

  private def bodyEntry(stage: String, fields: Map[String, JsonValue]): JsonValue =
    JsonValue.Object(
      Map(
        "in" -> JsonValue.Str("body"),
        "stage" -> JsonValue.Str(stage)
      ) ++ fields
    )

  private def validationEntry(e: FieldError): JsonValue =
    bodyEntry(
      "validation",
      Map(
        "path" -> JsonValue.Str(e.path),
        "detail" -> JsonValue.Str(e.message)
      ) ++ e.code.map(c => "code" -> JsonValue.Str(c))
    )

  private def bodyEntries(error: RequestError): List[JsonValue] = error match {
    case RequestError.ParseFailed(errors) =>
      errors.map(e => bodyEntry("parse", Map("detail" -> JsonValue.Str(e))))
    case RequestError.DecodeFailed(errors) =>
      errors.map(e => bodyEntry("decode", Map("detail" -> JsonValue.Str(e))))
    case RequestError.ValidationFailed(errors) =>
      errors.toList.map(validationEntry)
    case RequestError.BodyMissing =>
      List(bodyEntry("body_missing", Map("detail" -> JsonValue.Str("Request body is required"))))
    case RequestError.UnsupportedMediaType(expected, actual) =>
      List(
        bodyEntry(
          "unsupported_media_type",
          Map("detail" -> JsonValue.Str(unsupportedMediaTypeDetail(expected, actual)))
        )
      )
    case RequestError.Composite(extraction, body) =>
      extraction.toList.map(extractionEntry) ++ body.toList.flatMap(bodyEntries)
    case RequestError.ExtractionFailed(errors) =>
      errors.toList.map(extractionEntry)
    case RequestError.NotAcceptable(supported, acceptHeader) =>
      List(
        bodyEntry(
          "not_acceptable",
          Map(
            "detail" -> JsonValue.Str(
              s"Accept header '$acceptHeader' matches none of ${supported.mkString(", ")}"
            )
          )
        )
      )
  }

  private def isValidationError(error: RequestError): Boolean = error match {
    case _: RequestError.ValidationFailed => true
    case _ => false
  }

  private def unsupportedMediaTypeDetail(expected: List[MediaType], actual: Option[MediaType]): String =
    actual match {
      case Some(mt) => s"Expected one of ${expected.mkString(", ")}, got $mt"
      case None => s"Expected one of ${expected.mkString(", ")}, Content-Type header missing"
    }

  private def sourceToString(source: ExtractionSource): String = source match {
    case ExtractionSource.Path => "path"
    case ExtractionSource.Query => "query"
    case ExtractionSource.Header => "header"
  }
}
