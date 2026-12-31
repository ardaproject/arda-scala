package org.ardaproject.melian.router

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.{Body, Headers, MediaType}
import org.ardaproject.melian.extraction.FormDecoder
import org.ardaproject.melian.{FieldError, RequestError}
import org.ardaproject.valar.{ValidationResult, Validator}

/** Decodes an `application/x-www-form-urlencoded` request body for [[org.ardaproject.melian.Form]].
  *
  * The body is parsed to a flat field map, decoded with the user-supplied [[FormDecoder]], then
  * validated with Valar: the same decode-then-validate shape as JSON and Coded bodies. Form keys
  * the decoder does not declare in `FormDecoder.knownFields` surface as warnings on the returned
  * [[SaratiBridge.DecodeResult]].
  */
object FormBody {

  private val formMediaTypes: List[MediaType] =
    List(MediaType("application", "x-www-form-urlencoded"))

  def decode[A](headers: Headers, body: Body)(using
    formDecoder: FormDecoder[A],
    validator: Validator[A]
  ): Eru[RequestError, SaratiBridge.DecodeResult[A]] =
    if body.isEmpty then Eru.fail(RequestError.BodyMissing)
    else
      ContentTypeValidation
        .require(headers, formMediaTypes)
        .flatMap { _ =>
          CodedBody
            .readText(body)
            .mapError(e => RequestError.DecodeFailed(List(e.message)))
            .flatMap { text =>
              parseForm(text) match {
                case Left(err) => Eru.fail(RequestError.DecodeFailed(List(err)))
                case Right(form) =>
                  // Only decoders that declare the fields they consume participate in the unknown-key
                  // check; the empty default (hand-written decoders) must not flag every field.
                  val warnings =
                    if formDecoder.knownFields.isEmpty then Nil
                    else form.keySet.diff(formDecoder.knownFields).toList.sorted.map(k => s"unknown form field: $k")
                  formDecoder.decode(form) match {
                    case Left(fieldErrors) => Eru.fail(RequestError.ValidationFailed(fieldErrors))
                    case Right(value) =>
                      validator.validate(value) match {
                        case ValidationResult.Valid(v) => Eru.succeed(SaratiBridge.DecodeResult(v, warnings))
                        case ValidationResult.Invalid(errs) =>
                          Eru.fail(
                            RequestError.ValidationFailed(
                              errs.map(e => FieldError(e.fieldPath.mkString("."), e.message, e.code))
                            )
                          )
                      }
                  }
              }
            }
        }

  private def parseForm(text: String): Either[String, Map[String, String]] = {
    val pairs = text.split("&").toList.filter(_.nonEmpty)
    pairs.foldLeft[Either[String, Map[String, String]]](Right(Map.empty)) { (acc, pair) =>
      acc.flatMap { map =>
        val idx = pair.indexOf('=')
        val (rawKey, rawValue) = if idx < 0 then (pair, "") else (pair.substring(0, idx), pair.substring(idx + 1))
        for {
          key <- urlDecode(rawKey)
          value <- urlDecode(rawValue)
        } yield map + (key -> value)
      }
    }
  }

  private def urlDecode(raw: String): Either[String, String] =
    try Right(URLDecoder.decode(raw, StandardCharsets.UTF_8))
    catch {
      case _: IllegalArgumentException => Left(s"Invalid percent-encoding in form field: $raw")
    }
}
