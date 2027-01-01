package org.ardaproject.melian.router

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.{Body, BodyDecoder, BodyEncoder, DecodeError, EncodeError, Headers, MediaType}
import org.ardaproject.melian.RequestError
import org.ardaproject.rumil.core.Result as RumilResult
import org.ardaproject.rumil.parsers.json.parseJson
import org.ardaproject.sarati.Result as SaratiResult
import org.ardaproject.sarati.ast.json.{JsonValue, compactFormat, formatJson}
import org.ardaproject.sarati.codec.{Decoder, Encoder}

/** Bridges Sarati's AST codecs to eru-http's BodyEncoder/BodyDecoder.
  *
  * Two levels of integration:
  *   - BodyEncoder/BodyDecoder: standard eru-http givens for simple encode/decode
  *   - decodeJsonBody: richer function preserving partial-success warnings from Rumil and Sarati,
  *     surfaced to Endpoint handlers through RequestContext.warnings
  */
object SaratiBridge {

  /** Maximum JSON container nesting depth accepted by [[decodeJsonBody]]; shared with XML, YAML,
    * and WebSocket inbound decoding through [[DepthGuard.MaxDepth]].
    */
  val MaxJsonDepth: Int = DepthGuard.MaxDepth

  final case class DecodeResult[A](value: A, warnings: List[String]) derives CanEqual

  // --- BodyEncoder: A → JsonValue → JSON string → Body ---

  given jsonBodyEncoder[A](using sarati: Encoder[A, JsonValue]): BodyEncoder[A] with {
    def encode(value: A, mediaType: Option[MediaType] = None): Eru[EncodeError, Body] = {
      val jsonStr = formatJson(sarati.encode(value), compactFormat)
      Eru.succeed(Body.text(jsonStr, mediaType.getOrElse(defaultMediaType)))
    }
    def defaultMediaType: MediaType = MediaType.applicationJson
  }

  // --- BodyDecoder: Body → String → JsonValue → A (standard eru-http, drops warnings) ---

  given jsonBodyDecoder[A](using sarati: Decoder[JsonValue, A]): BodyDecoder[A] with {
    def decode(body: Body): Eru[DecodeError, A] =
      decodeJsonBody(body).map(_.value)

    def supportedMediaTypes: List[MediaType] = List(MediaType.applicationJson)
  }

  // --- Content-Type validation ---

  /** Validates that the request declares `application/json`, mapping the shared validator's 415/400
    * outcomes to a [[DecodeError]]. Kept for source compatibility; body extraction uses
    * [[ContentTypeValidation.require]] so 415 stays a [[RequestError.UnsupportedMediaType]].
    */
  def validateContentType(headers: Headers): Eru[DecodeError, Unit] =
    ContentTypeValidation
      .require(headers, List(MediaType.applicationJson))
      .mapError {
        case RequestError.UnsupportedMediaType(expected, None) =>
          DecodeError(s"Unsupported Content-Type: missing. Expected ${expected.mkString(", ")}.", None)
        case RequestError.UnsupportedMediaType(expected, Some(actual)) =>
          DecodeError(s"Unsupported Content-Type: $actual. Expected ${expected.mkString(", ")}.", None)
        case RequestError.DecodeFailed(errors) =>
          DecodeError(errors.headOption.getOrElse("Invalid Content-Type header"), None)
        case other =>
          DecodeError(other.toString, None)
      }
      .map(_ => ())

  // --- Richer decode preserving warnings (Girdle pipeline) ---

  /** Decodes a JSON body.
    *
    * Resilient mode (default): a syntax error recovered at a structural boundary, or a Sarati
    * partial decode, becomes a warning on the returned [[DecodeResult]]. Strict mode: any
    * non-`Success` from either stage fails the request instead.
    */
  def decodeJsonBody[A](body: Body, strict: Boolean = false)(using
    sarati: Decoder[JsonValue, A]
  ): Eru[DecodeError, DecodeResult[A]] =
    CodedBody.readText(body).flatMap { text =>
      parseJson(text) match {
        case RumilResult.Success(json, _) =>
          guardDepth(json).flatMap(j => decodeSarati(j, Nil, strict))
        case RumilResult.Partial(json, parseErrors, _) =>
          val warnings = parseErrors.map(e => s"parse warning: $e")
          if strict then Eru.fail(DecodeError(s"JSON parse failed: ${parseErrors.mkString("; ")}", None))
          else guardDepth(json).flatMap(j => decodeSarati(j, warnings, strict))
        case RumilResult.Failure(errors, _) =>
          Eru.fail(DecodeError(s"JSON parse failed: ${errors.mkString("; ")}", None))
      }
    }

  // --- JSON depth guard (security: prevents stack overflow from nested payloads) ---

  // Runs after the stack-safe Rumil parser and stops as soon as the AST exceeds the shared
  // 64-level limit, before Sarati decode.
  private def guardDepth(json: JsonValue): Eru[DecodeError, JsonValue] =
    if DepthGuard.exceedsJson(json) then
      Eru.fail(DecodeError(s"JSON nesting depth exceeds limit of $MaxJsonDepth", None))
    else Eru.succeed(json)

  // --- Sarati decode with warning accumulation ---

  private def decodeSarati[A](json: JsonValue, priorWarnings: List[String], strict: Boolean)(using
    sarati: Decoder[JsonValue, A]
  ): Eru[DecodeError, DecodeResult[A]] =
    sarati.decode(json) match {
      case SaratiResult.Success(value, _) =>
        Eru.succeed(DecodeResult(value, priorWarnings))
      case SaratiResult.Partial(value, decodeErrors, _) =>
        if strict then Eru.fail(DecodeError(s"Decode failed: ${decodeErrors.mkString("; ")}", None))
        else {
          val decodeWarnings = decodeErrors.map(e => s"decode warning: $e")
          Eru.succeed(DecodeResult(value, priorWarnings ++ decodeWarnings))
        }
      case SaratiResult.Failure(errors, _) =>
        Eru.fail(DecodeError(s"Decode failed: ${errors.mkString("; ")}", None))
    }
}
