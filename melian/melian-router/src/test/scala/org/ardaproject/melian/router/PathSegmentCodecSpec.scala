package org.ardaproject.melian.router

import munit.FunSuite

import org.ardaproject.melian.ExtractionSource

class PathSegmentCodecSpec extends FunSuite {

  private def decoded(raw: String, field: String = "p"): String =
    PathSegmentCodec.decode(raw, field) match {
      case Right(value) => value
      case Left(error) => fail(s"Expected decode success, got: $error")
    }

  test("decode keeps + literal and decodes percent escapes") {
    assertEquals(decoded("a+b"), "a+b")
    assertEquals(decoded("a%2Bb"), "a+b")
    assertEquals(decoded("caf%C3%A9"), "café")
    assertEquals(decoded("%E2%82%AC"), "€")
  }

  test("decode does not double-decode percent signs") {
    assertEquals(decoded("%25"), "%")
    assertEquals(decoded("%252F"), "%2F")
  }

  test("decode rejects malformed escapes, invalid UTF-8, and encoded separators") {
    List("%ZZ", "%", "%2").foreach { raw =>
      PathSegmentCodec.decode(raw, "p") match {
        case Left(error) =>
          assertEquals(error.source, ExtractionSource.Path)
          assertEquals(error.field, "p")
          assertEquals(error.message, "Malformed percent-encoding in path parameter 'p'")
          assertEquals(error.actual, Some(raw))
        case Right(value) => fail(s"Expected malformed-escape rejection, got: $value")
      }
    }
    List("%C3%28", "%FF").foreach { raw =>
      PathSegmentCodec.decode(raw, "p") match {
        case Left(error) =>
          assertEquals(error.source, ExtractionSource.Path)
          assertEquals(error.message, "Invalid UTF-8 percent-encoding in path parameter 'p'")
        case Right(value) => fail(s"Expected UTF-8 rejection, got: $value")
      }
    }
    List("a%2Fb", "a%2fb", "a%5Cb", "a%5cb", "a\\b").foreach { raw =>
      PathSegmentCodec.decode(raw, "p") match {
        case Left(error) =>
          assertEquals(error.source, ExtractionSource.Path)
          assertEquals(error.message, "Encoded path separator in path parameter 'p'")
        case Right(value) => fail(s"Expected separator rejection, got: $value")
      }
    }
  }

  test("decodeAll accumulates errors in parameter-name order") {
    PathSegmentCodec.decodeAll(Map("name" -> "John%20Doe")) match {
      case Right(map) => assertEquals(map, Map("name" -> "John Doe"))
      case Left(errors) => fail(s"Expected decodeAll success, got: $errors")
    }
    PathSegmentCodec.decodeAll(Map("b" -> "%FG", "a" -> "%ZZ")) match {
      case Left(errors) => assertEquals(errors.map(_.field), Vector("a", "b"))
      case Right(map) => fail(s"Expected decodeAll failure, got: $map")
    }
  }

  test("encodeSegment preserves pchar and encodes other UTF-8 bytes uppercase") {
    val pchars = "AZaz09-._~!$&'()*+,;=:@"
    assertEquals(PathSegmentCodec.encodeSegment(pchars), pchars)
    assertEquals(PathSegmentCodec.encodeSegment("a b"), "a%20b")
    assertEquals(PathSegmentCodec.encodeSegment("a/b\\c?d#e%f"), "a%2Fb%5Cc%3Fd%23e%25f")
    assertEquals(PathSegmentCodec.encodeSegment("café"), "caf%C3%A9")
    assertEquals(PathSegmentCodec.encodeSegment("€"), "%E2%82%AC")
    assertEquals(PathSegmentCodec.encodeSegment("\u0001"), "%01")
  }
}
