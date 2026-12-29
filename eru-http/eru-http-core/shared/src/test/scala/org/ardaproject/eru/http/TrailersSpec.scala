package org.ardaproject.eru.http

import munit.FunSuite

class TrailersSpec extends FunSuite {

  private def validate(fields: List[(String, String)]): Either[Trailers.Violation, List[(String, String)]] =
    Trailers.validate(fields, TrailerLimits.default)

  test("TrailerLimits.default is 64 fields and 8192 bytes") {
    assertEquals(TrailerLimits.default.maxFields, 64)
    assertEquals(TrailerLimits.default.maxBytes, 8192)
  }

  test("validator accepts 64 fields and rejects 65 fields") {
    val sixtyFour = (1 to 64).toList.map(i => s"X-T$i" -> "v")
    validate(sixtyFour) match {
      case Right(validated) => assertEquals(validated, sixtyFour)
      case Left(violation) => fail(s"expected 64 fields to pass, got $violation")
    }

    val sixtyFive = (1 to 65).toList.map(i => s"X-T$i" -> "v")
    validate(sixtyFive) match {
      case Left(violation) =>
        assertEquals(violation.reason, "Chunked trailer section exceeds 64 fields")
        assertEquals(violation.rfc, "RFC 9112 Section 7.1.2")
      case Right(_) => fail("expected 65 fields to fail")
    }
  }

  test("validator accepts exactly 8192 sized bytes and rejects 8193") {
    val maxValueLength = TrailerLimits.default.maxBytes - 32 - 1
    val exact = List("X" -> ("a" * maxValueLength))
    validate(exact) match {
      case Right(validated) => assertEquals(validated, exact)
      case Left(violation) => fail(s"expected exact byte limit to pass, got $violation")
    }

    val over = List("X" -> ("a" * (maxValueLength + 1)))
    validate(over) match {
      case Left(violation) =>
        assertEquals(violation.reason, "Chunked trailer section exceeds 8192 bytes")
        assertEquals(violation.rfc, "RFC 9112 Section 7.1.2")
      case Right(_) => fail("expected over-limit field to fail")
    }
  }

  test("each forbidden trailer field is rejected case-insensitively") {
    val forbidden = List(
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

    forbidden.foreach { name =>
      val display = name.split("-").map(part => s"${part.head.toUpper}${part.tail}").mkString("-")
      validate(List(display -> "v")) match {
        case Left(violation) =>
          assertEquals(violation.reason, s"Trailer field '$name' is forbidden in the trailer section")
          assertEquals(violation.rfc, "RFC 9112 Section 7.1.3")
        case Right(_) => fail(s"expected forbidden field $display to be rejected")
      }
    }
  }

  test("duplicate forbidden fields are rejected") {
    validate(List("Content-Length" -> "5", "content-length" -> "6")) match {
      case Left(violation) =>
        assertEquals(violation.reason, "Trailer field 'content-length' is forbidden in the trailer section")
      case Right(_) => fail("expected duplicate Content-Length trailers to be rejected")
    }
  }

  test("invalid trailer field names and values are rejected") {
    val invalidFields = List(
      "X Bad" -> "v",
      "" -> "v",
      ":path" -> "/evil",
      "X-Test" -> "line\r\ninjected: x",
      "X-Test" -> "con\u0007trol",
      "X-Test" -> "surrogate\uD800"
    )

    invalidFields.foreach { field =>
      validate(List(field)) match {
        case Left(violation) =>
          assert(
            violation.reason.startsWith("Invalid trailer field name") ||
              violation.reason.startsWith("Invalid trailer field value"),
            s"unexpected violation for $field: $violation"
          )
        case Right(_) => fail(s"expected invalid trailer field $field to be rejected")
      }
    }
  }

  test("valid fields preserve order and return validated trimmed values") {
    val fields = List(
      "X-B" -> "2",
      "X-A" -> " 1 ",
      "x-c" -> "three"
    )
    validate(fields) match {
      case Right(validated) =>
        assertEquals(validated, List("X-B" -> "2", "X-A" -> "1", "x-c" -> "three"))
      case Left(violation) => fail(s"expected valid fields to pass, got $violation")
    }
  }
}
