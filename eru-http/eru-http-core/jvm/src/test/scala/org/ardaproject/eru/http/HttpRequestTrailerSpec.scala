package org.ardaproject.eru.http

import munit.FunSuite

import java.nio.ByteBuffer
import java.nio.channels.ReadableByteChannel

import org.ardaproject.eru.*
import org.ardaproject.eru.http.TestHelpers.*

/** HTTP/1.1 request-trailer surfacing through `HttpParser.parseRequest` and `Request.trailers`. */
class HttpRequestTrailerSpec extends FunSuite {

  private class MockChannel(data: Array[Byte]) extends ReadableByteChannel {
    private var offset = 0
    override def read(dst: ByteBuffer): Int = {
      if offset >= data.length then -1
      else {
        val toRead = math.min(dst.remaining, data.length - offset)
        dst.put(data, offset, toRead)
        offset += toRead
        toRead
      }
    }
    override def isOpen: Boolean = true
    override def close(): Unit = ()
  }

  private def parseRequest(raw: String, maxBodySize: Int = Int.MaxValue): Request[Body] = {
    val reader = new BufferedSocketReader(new MockChannel(raw.getBytes("UTF-8")))
    HttpParser.parseRequest(reader, maxBodySize).assertSuccess
  }

  private def chunkedRequest(trailerLines: String, chunks: String = "5\r\nhello\r\n"): String =
    "POST /upload HTTP/1.1\r\n" +
      "Host: x\r\n" +
      "Transfer-Encoding: chunked\r\n" +
      "\r\n" +
      chunks +
      "0\r\n" +
      trailerLines +
      "\r\n"

  private def streamBody(request: Request[Body]): Body.Stream = request.body match {
    case stream: Body.Stream => stream
    case other => fail(s"expected Body.Stream, got $other")
  }

  private def stateOf(request: Request[Body]): InboundTrailers.State =
    request.trailers.read.assertSuccess

  test("valid chunked request trailers stay Unavailable until the stream reaches clean None") {
    val request = parseRequest(
      chunkedRequest("X-A:  one  \r\nX-B: two\r\n", chunks = "3\r\nabc\r\n3\r\ndef\r\n")
    )
    assertEquals(stateOf(request), InboundTrailers.State.Unavailable)

    val stream = streamBody(request).chunks.assertSuccess
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")
    assertEquals(stateOf(request), InboundTrailers.State.Unavailable)

    val (second, rest2) = rest.pull.assertSuccess.getOrElse(fail("expected second chunk"))
    assertEquals(second.asString(Charset.UTF8), "def")
    assertEquals(stateOf(request), InboundTrailers.State.Unavailable)

    assertEquals(rest2.pull.assertSuccess, None)
    assertEquals(stateOf(request), InboundTrailers.State.Available(List("X-A" -> "one", "X-B" -> "two")))
  }

  test("chunked request without trailers reports Available(Nil) after clean end") {
    val request = parseRequest(chunkedRequest(""))
    assertEquals(stateOf(request), InboundTrailers.State.Unavailable)
    assertEquals(streamBody(request).asString().assertSuccess, "hello")
    assertEquals(stateOf(request), InboundTrailers.State.Available(Nil))
  }

  test("invalid chunked request trailers fail the pull and publish Failed with the same error") {
    val sixtyFive = (1 to 65).map(i => s"X-T$i: v\r\n").mkString
    val cases = List(
      (
        "forbidden",
        "Content-Length: 5\r\n",
        "Trailer field 'content-length' is forbidden in the trailer section",
        "RFC 9112 Section 7.1.3"
      ),
      ("oversized", s"X: ${"a" * 8160}\r\n", "Chunked trailer section exceeds 8192 bytes", "RFC 9112 Section 7.1.2"),
      ("pseudo-header", ":path: /evil\r\n", "Malformed trailer line: :path: /evil", "RFC 9112 Section 7.1.2"),
      ("malformed", "BadTrailer\r\n", "Malformed trailer line: BadTrailer", "RFC 9112 Section 7.1.2"),
      ("65 fields", sixtyFive, "Chunked trailer section exceeds 64 fields", "RFC 9112 Section 7.1.2")
    )

    cases.foreach { case (label, trailerLines, expectedReason, expectedRfc) =>
      val request = parseRequest(chunkedRequest(trailerLines))
      assertEquals(stateOf(request), InboundTrailers.State.Unavailable, label)

      val error = streamBody(request).asString().assertFailure
      error match {
        case HttpError.InvalidRequest(invalid) =>
          assertEquals(invalid.reason, expectedReason, label)
          assertEquals(invalid.rfc, expectedRfc, label)
        case other => fail(s"$label: expected HttpError.InvalidRequest, got $other")
      }
      assertEquals(stateOf(request), InboundTrailers.State.Failed(error), label)
    }
  }

  test("unconsumed and partially consumed chunked bodies leave trailers Unavailable") {
    val raw = chunkedRequest("X-A: one\r\n", chunks = "3\r\nabc\r\n3\r\ndef\r\n")

    val untouched = parseRequest(raw)
    assertEquals(stateOf(untouched), InboundTrailers.State.Unavailable)

    val partial = parseRequest(raw)
    val stream = streamBody(partial).chunks.assertSuccess
    val (_, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(stateOf(partial), InboundTrailers.State.Unavailable)

    val (second, rest2) = rest.pull.assertSuccess.getOrElse(fail("expected second chunk"))
    assertEquals(second.asString(Charset.UTF8), "def")
    assertEquals(stateOf(partial), InboundTrailers.State.Unavailable)
    assertEquals(rest2.pull.assertSuccess, None)
    assertEquals(stateOf(partial), InboundTrailers.State.Available(List("X-A" -> "one")))
  }

  test("fixed Content-Length and empty request bodies report Available(Nil)") {
    val fixed = parseRequest("POST /x HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhello")
    fixed.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.asString(Charset.UTF8), "hello")
      case other => fail(s"expected Body.Binary, got $other")
    }
    assertEquals(stateOf(fixed), InboundTrailers.State.Available(Nil))

    val empty = parseRequest("GET / HTTP/1.1\r\nHost: x\r\n\r\n")
    assertEquals(empty.body, Body.Empty)
    assertEquals(stateOf(empty), InboundTrailers.State.Available(Nil))

    val zeroLength = parseRequest("POST /x HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n")
    assertEquals(zeroLength.body, Body.Empty)
    assertEquals(stateOf(zeroLength), InboundTrailers.State.Available(Nil))
  }

  test("exact trailer boundaries are surfaced and one past each boundary is rejected") {
    val maxValueLength = TrailerLimits.default.maxBytes - 32 - 1
    val exactFields = List("X" -> ("a" * maxValueLength))
    val exact = parseRequest(chunkedRequest(s"X: ${"a" * maxValueLength}\r\n"))
    assertEquals(streamBody(exact).asString().assertSuccess, "hello")
    assertEquals(stateOf(exact), InboundTrailers.State.Available(exactFields))

    val over = parseRequest(chunkedRequest(s"X: ${"a" * (maxValueLength + 1)}\r\n"))
    val overError = streamBody(over).asString().assertFailure
    overError match {
      case HttpError.InvalidRequest(invalid) =>
        assertEquals(invalid.reason, "Chunked trailer section exceeds 8192 bytes")
        assertEquals(invalid.rfc, "RFC 9112 Section 7.1.2")
      case other => fail(s"expected InvalidRequest, got $other")
    }
    assertEquals(stateOf(over), InboundTrailers.State.Failed(overError))

    val sixtyFourFields = (1 to 64).toList.map(i => s"X-T$i" -> "v")
    val sixtyFour = parseRequest(chunkedRequest(sixtyFourFields.map { case (n, v) => s"$n: $v\r\n" }.mkString))
    assertEquals(streamBody(sixtyFour).asString().assertSuccess, "hello")
    assertEquals(stateOf(sixtyFour), InboundTrailers.State.Available(sixtyFourFields))

    val sixtyFiveFields = (1 to 65).toList.map(i => s"X-T$i: v\r\n").mkString
    val sixtyFive = parseRequest(chunkedRequest(sixtyFiveFields))
    val sixtyFiveError = streamBody(sixtyFive).asString().assertFailure
    sixtyFiveError match {
      case HttpError.InvalidRequest(invalid) =>
        assertEquals(invalid.reason, "Chunked trailer section exceeds 64 fields")
        assertEquals(invalid.rfc, "RFC 9112 Section 7.1.2")
      case other => fail(s"expected InvalidRequest, got $other")
    }
    assertEquals(stateOf(sixtyFive), InboundTrailers.State.Failed(sixtyFiveError))
  }
}
