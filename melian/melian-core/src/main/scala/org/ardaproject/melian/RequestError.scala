package org.ardaproject.melian

import org.ardaproject.eru.http.MediaType

/** Unified error type for the inbound Girdle pipeline (RFC 9457 Problem Details).
  *
  * All pipeline errors coexist in a single response. Extraction errors from path, query, and header
  * are collected in parallel, and body errors accumulate across Rumil, Sarati, and Valar stages.
  * Extraction and body errors are carried together in [[RequestError.Composite]]; single-group
  * failures stay on their individual cases.
  *
  * The status rule is 400 when any extraction, parse, decode, or body-missing error exists, and 422
  * only when the body parsed and decoded and every failure is a validation error.
  */
enum RequestError derives CanEqual {
  case ExtractionFailed(errors: Vector[ExtractionError])
  case ParseFailed(errors: List[String])
  case DecodeFailed(errors: List[String])
  case ValidationFailed(errors: Vector[FieldError])
  case BodyMissing
  case UnsupportedMediaType(expected: List[MediaType], actual: Option[MediaType])
  case NotAcceptable(supported: List[MediaType], acceptHeader: String)

  /** Accumulated failures from more than one group: extraction errors collected from path, query,
    * and header parameters, and body-stage errors collected in pipeline order.
    *
    * `body` carries [[ParseFailed]], [[DecodeFailed]], [[ValidationFailed]], [[BodyMissing]], and
    * [[UnsupportedMediaType]] entries. It does not nest another `Composite`;
    * [[RequestError.combine]] flattens any nested composite it receives.
    */
  case Composite(extraction: Vector[ExtractionError], body: Vector[RequestError])
}

/** Companion helpers for [[RequestError]]. */
object RequestError {

  /** Combines collected pipeline failures into one error value.
    *
    * Extraction entries from every [[ExtractionFailed]] and any nested [[Composite]] are flattened
    * into the extraction vector; remaining errors stay in input order as body errors. A failure set
    * with only extraction errors returns [[ExtractionFailed]], a set with exactly one body error
    * and no extraction errors returns that body error unchanged, and every other case returns
    * [[Composite]]. The input is expected to be non-empty.
    */
  def combine(errors: Vector[RequestError]): RequestError = {
    val (extraction, body) = errors.foldLeft((Vector.empty[ExtractionError], Vector.empty[RequestError])) {
      case ((extractionAcc, bodyAcc), error) =>
        error match {
          case ExtractionFailed(errors) => (extractionAcc ++ errors, bodyAcc)
          case Composite(entryExtraction, entryBody) =>
            (extractionAcc ++ entryExtraction, bodyAcc ++ entryBody)
          case other => (extractionAcc, bodyAcc :+ other)
        }
    }
    (extraction, body) match {
      case (entries, Vector()) if entries.nonEmpty => ExtractionFailed(entries)
      case (Vector(), Vector(single)) => single
      case _ => Composite(extraction, body)
    }
  }
}

/** Where an extraction error originated. */
enum ExtractionSource derives CanEqual {
  case Path
  case Query
  case Header
}

/** A structured extraction error with source, field, and diagnostic metadata. */
final case class ExtractionError(
  source: ExtractionSource,
  field: String,
  message: String,
  expected: Option[String] = None,
  actual: Option[String] = None
) derives CanEqual

/** A field-level validation or constraint violation from Valar. */
final case class FieldError(
  path: String,
  message: String,
  code: Option[String] = None
) derives CanEqual
