package org.ardaproject.melian.router

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import scala.annotation.tailrec

import org.ardaproject.melian.{ExtractionError, ExtractionSource}

/** RFC 3986 percent-decoding and path-segment encoding for matched route parameters. */
private[router] object PathSegmentCodec {

  private val HexDigits: String = "0123456789ABCDEF"

  /** Decodes one raw path segment with RFC 3986 percent-encoding.
    *
    * Unescaped characters pass through literally, so `+` stays a literal plus. Percent escapes are
    * decoded as strict UTF-8, and a decoded `/` or `\` is rejected so an encoded separator cannot
    * smuggle a second path segment.
    */
  def decode(raw: String, field: String): Either[ExtractionError, String] =
    if raw.indexOf('%') < 0 then rejectSeparators(raw, field, raw)
    else {
      val out = new scala.collection.mutable.StringBuilder(raw.length)
      scan(raw, field, 0, out, new ByteArrayOutputStream()).flatMap { value =>
        rejectSeparators(raw, field, value)
      }
    }

  /** Decodes every matched path parameter, accumulating all failures in parameter-name order. */
  def decodeAll(raw: Map[String, String]): Either[Vector[ExtractionError], Map[String, String]] =
    if raw.isEmpty then Right(raw)
    else if raw.sizeIs == 1 then {
      val (name, value) = raw.head
      decode(value, name) match {
        case Left(error) => Left(Vector(error))
        case Right(decoded) => if decoded == value then Right(raw) else Right(Map(name -> decoded))
      }
    } else {
      val decoded = raw.toVector.sortBy(_._1).map { case (name, value) =>
        decode(value, name).map(name -> _)
      }
      val errors = decoded.collect { case Left(error) => error }
      if errors.nonEmpty then Left(errors)
      else Right(decoded.collect { case Right(entry) => entry }.toMap)
    }

  /** Encodes a decoded value as one RFC 3986 path segment: `pchar` characters stay literal (plus
    * stays `+`) and every other UTF-8 byte becomes uppercase `%XX`.
    */
  def encodeSegment(decoded: String): String = {
    val out = new scala.collection.mutable.StringBuilder(decoded.length)
    decoded.getBytes(StandardCharsets.UTF_8).foreach { byte =>
      val unsigned = byte & 0xff
      if isPchar(unsigned) then out.append(unsigned.toChar)
      else {
        out.append('%')
        out.append(HexDigits.charAt(unsigned >>> 4))
        out.append(HexDigits.charAt(unsigned & 0x0f))
      }
    }
    out.toString
  }

  private def rejectSeparators(
    raw: String,
    field: String,
    decoded: String
  ): Either[ExtractionError, String] =
    if decoded.indexOf('/') >= 0 || decoded.indexOf('\\') >= 0 then Left(separatorError(raw, field))
    else Right(decoded)

  @tailrec
  private def scan(
    raw: String,
    field: String,
    index: Int,
    out: scala.collection.mutable.StringBuilder,
    bytes: ByteArrayOutputStream
  ): Either[ExtractionError, String] =
    if index >= raw.length then flushAndFinish(raw, field, out, bytes)
    else if raw.charAt(index) == '%' then
      if index + 2 >= raw.length then Left(malformedError(raw, field))
      else {
        val hi = hexValue(raw.charAt(index + 1))
        val lo = hexValue(raw.charAt(index + 2))
        if hi < 0 || lo < 0 then Left(malformedError(raw, field))
        else {
          bytes.write((hi << 4) | lo)
          scan(raw, field, index + 3, out, bytes)
        }
      }
    else
      decodeBytes(raw, field, bytes) match {
        case Left(error) => Left(error)
        case Right(prefix) =>
          if prefix.nonEmpty then out.append(prefix)
          bytes.reset()
          out.append(raw.charAt(index))
          scan(raw, field, index + 1, out, bytes)
      }

  private def flushAndFinish(
    raw: String,
    field: String,
    out: scala.collection.mutable.StringBuilder,
    bytes: ByteArrayOutputStream
  ): Either[ExtractionError, String] =
    decodeBytes(raw, field, bytes).map { suffix =>
      if suffix.nonEmpty then out.append(suffix)
      out.toString
    }

  private def decodeBytes(
    raw: String,
    field: String,
    bytes: ByteArrayOutputStream
  ): Either[ExtractionError, String] =
    if bytes.size() == 0 then Right("")
    else {
      val decoder = StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
      try Right(decoder.decode(ByteBuffer.wrap(bytes.toByteArray)).toString)
      catch { case _: CharacterCodingException => Left(invalidUtf8Error(raw, field)) }
    }

  private def hexValue(c: Char): Int =
    if c >= '0' && c <= '9' then c - '0'
    else if c >= 'a' && c <= 'f' then c - 'a' + 10
    else if c >= 'A' && c <= 'F' then c - 'A' + 10
    else -1

  private def isPchar(unsigned: Int): Boolean =
    unsigned < 128 &&
      ((unsigned >= 'A' && unsigned <= 'Z') ||
        (unsigned >= 'a' && unsigned <= 'z') ||
        (unsigned >= '0' && unsigned <= '9') ||
        "-._~!$&'()*+,;=:@".indexOf(unsigned.toChar) >= 0)

  private def malformedError(raw: String, field: String): ExtractionError =
    ExtractionError(
      ExtractionSource.Path,
      field,
      s"Malformed percent-encoding in path parameter '$field'",
      Some("RFC 3986 percent-encoding"),
      Some(raw)
    )

  private def invalidUtf8Error(raw: String, field: String): ExtractionError =
    ExtractionError(
      ExtractionSource.Path,
      field,
      s"Invalid UTF-8 percent-encoding in path parameter '$field'",
      Some("UTF-8 percent-encoding"),
      Some(raw)
    )

  private def separatorError(raw: String, field: String): ExtractionError =
    ExtractionError(
      ExtractionSource.Path,
      field,
      s"Encoded path separator in path parameter '$field'",
      Some("path segment without '/' or '\\'"),
      Some(raw)
    )
}
