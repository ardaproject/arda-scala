package org.ardaproject.eru.http

import java.util.Locale

import org.ardaproject.eru.*

/** Limits applied to a trailer field section.
  *
  * `maxFields` caps the number of trailer field lines. `maxBytes` caps the sum over fields of the
  * UTF-8 byte length of the field name, the UTF-8 byte length of the trimmed field value, and 32
  * bytes per field, matching the HTTP/2 header-list sizing convention. The default accepts 64
  * normal-size fields within 8 KiB while rejecting a few huge fields or a trailer flood.
  *
  * @param maxFields
  *   maximum number of trailer fields
  * @param maxBytes
  *   maximum total sized trailer bytes
  */
final case class TrailerLimits(
  maxFields: Int = 64,
  maxBytes: Int = 8 * 1024
)

object TrailerLimits {

  /** Default trailer limits: 64 fields and 8192 total sized bytes. */
  val default: TrailerLimits = TrailerLimits()
}

/** Shared validation for HTTP trailer fields (RFC 9110 Section 6.5.1 and RFC 9112 Section 7.1.2).
  *
  * Trailer fields are rejected when they are prohibited by RFC 9110 Section 6.5.1 or are
  * connection-specific: framing, routing, authentication, request modifiers, response controls,
  * content format fields, and pseudo-header fields. Each field name and value is validated through
  * [[HeaderName]] and [[HeaderValue]]; the returned list preserves the input order and carries the
  * validated (trimmed) values.
  */
object Trailers {

  /** Validation failure carried between the shared validator and protocol boundaries. */
  final case class Violation(reason: String, rfc: String) {
    def message: String = s"$reason ($rfc)"
  }

  /** RFC 9110 Section 6.5.1 and connection-specific fields that MUST NOT appear in trailers.
    * Lower-cased for case-insensitive matching.
    */
  private val ForbiddenFields: Set[String] = Set(
    "content-length",
    "transfer-encoding",
    "trailer",
    "host",
    "connection",
    "keep-alive",
    "proxy-connection",
    "upgrade",
    "cache-control",
    "expect",
    "max-forwards",
    "pragma",
    "range",
    "te",
    "authorization",
    "proxy-authenticate",
    "proxy-authorization",
    "www-authenticate",
    "cookie",
    "set-cookie",
    "age",
    "expires",
    "date",
    "location",
    "retry-after",
    "vary",
    "warning",
    "content-encoding",
    "content-type",
    "content-range"
  )

  private def utf8Length(s: String): Int =
    Bytes.fromString(s, Charset.UTF8).length

  /** Validates a trailer field list and returns the validated fields in input order.
    *
    * Rejects too many fields, invalid field names or values, pseudo-header fields, and fields
    * prohibited by RFC 9110 Section 6.5.1. A field name is validated before the forbidden check so
    * invalid tokens and CR/LF never reach the field map.
    */
  def validate(
    fields: List[(String, String)],
    limits: TrailerLimits = TrailerLimits.default
  ): Either[Violation, List[(String, String)]] = {
    if fields.size > limits.maxFields then
      Left(
        Violation(
          s"Chunked trailer section exceeds ${limits.maxFields} fields",
          "RFC 9112 Section 7.1.2"
        )
      )
    else {
      def loop(
        remaining: List[(String, String)],
        accepted: List[(String, String)],
        usedBytes: Long
      ): Eru[Violation, List[(String, String)]] =
        remaining match {
          case Nil => Eru.succeed(accepted.reverse)
          case (name, rawValue) :: tail =>
            HeaderName
              .parse(name)
              .mapError(e => Violation(s"Invalid trailer field name '${e.value}': ${e.reason}", e.rfc))
              .flatMap { _ =>
                val lower = name.toLowerCase(Locale.ROOT)
                if ForbiddenFields.contains(lower) then
                  Eru.fail(
                    Violation(
                      s"Trailer field '$lower' is forbidden in the trailer section",
                      "RFC 9112 Section 7.1.3"
                    )
                  )
                else
                  HeaderValue
                    .parse(rawValue)
                    .mapError(e => Violation(s"Invalid trailer field value '${e.value}': ${e.reason}", e.rfc))
                    .flatMap { value =>
                      val fieldBytes = utf8Length(name).toLong + utf8Length(value.value).toLong + 32L
                      val totalBytes = usedBytes + fieldBytes
                      if totalBytes > limits.maxBytes.toLong then
                        Eru.fail(
                          Violation(
                            s"Chunked trailer section exceeds ${limits.maxBytes} bytes",
                            "RFC 9112 Section 7.1.2"
                          )
                        )
                      else loop(tail, (name, value.value) :: accepted, totalBytes)
                    }
              }
        }

      loop(fields, Nil, 0L).attempt.unsafeRunSync() match {
        case Result.Success(validated) => Right(validated)
        case Result.Failure(violation) => Left(violation)
      }
    }
  }
}
