package org.ardaproject.melian.router

import java.util.Locale

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.{Body, MediaType}
import org.ardaproject.melian.RequestError
import org.ardaproject.sarati.ast.json.{JsonValue, compactFormat, formatJson}
import org.ardaproject.sarati.ast.xml.{XmlNode, formatXml}
import org.ardaproject.sarati.ast.yaml.{YamlValue, formatYaml}
import org.ardaproject.sarati.codec.Encoder

/** Response-side content negotiation for endpoints that declare a `Header[Accept]` parameter.
  *
  * The macro builds a [[ResponseNegotiator]] from the encoders that exist for the body type:
  * `Encoder[A, JsonValue]` is the baseline, `Encoder[A, XmlNode]` and `Encoder[A, YamlValue]` are
  * opt-in. Endpoints without an `Accept` parameter never construct one -- zero overhead.
  *
  * Selection follows RFC 9110 Section 12.5.1 and Section 12.5.2: for each offered media type, the
  * most specific matching media range determines its effective quality, so an exact `q=0` range
  * makes that type unacceptable even when a wildcard range has a positive quality. Offered types
  * with effective quality above zero are ranked by effective quality, then by the specificity of
  * the determining range (an exact `type/subtype` beats a type wildcard, which beats a full
  * wildcard), then by the server's preference order (JSON, XML, YAML). A missing or empty Accept
  * header defaults to JSON. No acceptable offered type answers [[RequestError.NotAcceptable]]
  * (406).
  */
final case class ResponseNegotiator[A](
  json: Encoder[A, JsonValue],
  xml: Option[Encoder[A, XmlNode]],
  yaml: Option[Encoder[A, YamlValue]]
) {

  /** The media types this negotiator can produce, in server preference order. */
  val supportedMediaTypes: List[MediaType] = {
    val base = List(MediaType.applicationJson)
    val withXml = if xml.isDefined then base :+ MediaType.applicationXml else base
    val withYaml = if yaml.isDefined then withXml :+ MediaType("application", "yaml") else withXml
    withYaml
  }

  /** Encodes `value` as the best acceptable media type for the request's Accept header.
    *
    * The error channel is the Girdle's [[RequestError]]: a 406 rides the same `recoverWith` path in
    * [[Router]] as extraction and validation failures.
    */
  def encode(value: A, acceptHeader: Option[String]): Eru[RequestError, Body] = {
    val selected = ResponseNegotiation.select(acceptHeader, supportedMediaTypes)
    selected match {
      case None =>
        Eru.fail(
          RequestError.NotAcceptable(
            supportedMediaTypes,
            acceptHeader.getOrElse("")
          )
        )
      case Some(mediaType) =>
        val bodyText =
          if mediaType.mainType == "application" && mediaType.subType == "xml" then formatXml(xml.get.encode(value))
          else if mediaType.mainType == "application" && mediaType.subType == "yaml" then
            formatYaml(yaml.get.encode(value))
          else formatJson(json.encode(value), compactFormat)
        Eru.succeed(Body.text(bodyText, mediaType))
    }
  }
}

object ResponseNegotiation {

  /** One `type/subtype` (wildcards allowed) with its quality value. */
  final case class AcceptEntry(pattern: MediaType, quality: Double)

  /** Picks the best supported media type for an Accept header.
    *
    * A missing, empty, or whitespace-only header accepts anything, so the server's first preference
    * (JSON) wins. For each supported type, the matching range with the highest specificity (RFC
    * 9110 Section 12.5.2: an exact `type/subtype` beats a type wildcard, which beats a full
    * wildcard) determines that type's effective quality. Equally specific matching ranges resolve
    * to the highest q-value among them. Ranges with q=0 remain in the matching pool, so an exact
    * `application/json;q=0` makes JSON unacceptable even when a full wildcard with q=0.5 is
    * present.
    *
    * Among supported types with effective quality above zero, selection takes the highest effective
    * quality, then the highest specificity of the determining range, then the server's preference
    * order (position in `supported`). If no supported type has effective quality above zero,
    * returns `None`.
    */
  def select(acceptHeader: Option[String], supported: List[MediaType]): Option[MediaType] = {
    val header = acceptHeader.map(_.trim).filter(_.nonEmpty)
    header match {
      case None => supported.headOption
      case Some(value) =>
        val entries = parseAccept(value)
        val ranked = supported.map { s =>
          val matching = entries.filter(entry => s.matches(entry.pattern))
          if matching.isEmpty then (s, None)
          else {
            val bestSpecificity = matching.map(entry => specificity(entry.pattern)).max
            val mostSpecific = matching.filter(entry => specificity(entry.pattern) == bestSpecificity)
            val effectiveQuality = mostSpecific.map(_.quality).max
            (s, Some((effectiveQuality, bestSpecificity)))
          }
        }
        val acceptable = ranked.collect { case (s, Some((quality, spec))) if quality > 0.0 => (s, quality, spec) }
        if acceptable.isEmpty then None
        else {
          val bestQuality = acceptable.map(_._2).max
          val topQuality = acceptable.filter(_._2 == bestQuality)
          val bestSpecificity = topQuality.map(_._3).max
          topQuality.filter(_._3 == bestSpecificity).headOption.map(_._1)
        }
    }
  }

  /** Media-range specificity per RFC 9110 Section 12.5.2: `type/subtype` (2) beats `type/*` (1)
    * beats `*/*` (0).
    */
  private def specificity(pattern: MediaType): Int =
    if pattern.mainType == "*" && pattern.subType == "*" then 0
    else if pattern.subType == "*" then 1
    else 2

  /** Parses an Accept header into entries ordered by descending q (stable for equal q).
    *
    * Malformed entries are skipped; `q` outside 0..1 is clamped.
    */
  def parseAccept(header: String): List[AcceptEntry] =
    header
      .split(",")
      .toList
      .flatMap { raw =>
        raw.trim match {
          case "" => None
          case part =>
            val segments = part.split(";").toList.map(_.trim)
            segments.headOption.flatMap { typeSegment =>
              parseTypeSegment(typeSegment).map { pattern =>
                val q = segments.tail.collectFirst {
                  case s if s.toLowerCase(Locale.ROOT).startsWith("q=") =>
                    s.drop(2).trim.toDoubleOption.getOrElse(0.0)
                }.getOrElse(1.0)
                AcceptEntry(pattern, q.min(1.0).max(0.0))
              }
            }
        }
      }
      .sortBy(-_.quality)

  private def parseTypeSegment(segment: String): Option[MediaType] = {
    val parts = segment.split("/").toList.map(_.trim.toLowerCase(Locale.ROOT))
    parts match {
      case main :: sub :: Nil if main.nonEmpty && sub.nonEmpty => Some(MediaType(main, sub))
      case _ => None
    }
  }
}
