package org.ardaproject.eru.http

import munit.*

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ListBuffer

import org.ardaproject.eru.*

import TestHelpers.*

class SseParserLimitsSpec extends FunSuite {

  private val DefaultLine = 64 * 1024
  private val DefaultEvent = 256 * 1024
  private val SseReference = "WHATWG HTML §9.2.6"

  private def streamOf(chunks: List[String]): ChunkStream =
    ChunkStream.fromChunks(chunks.map(chunk => Chunk.fromString(chunk, Charset.UTF8))*)

  private def assertLimitError(error: ParseError | HttpError, expectedReason: String)(using
    loc: Location
  ): ParseError = error match {
    case e: ParseError =>
      assertEquals(e.value, "limits")
      assertEquals(e.reason, expectedReason)
      assertEquals(e.rfc, SseReference)
      assert(e.message.contains(expectedReason), e.message)
      e
    case other => fail(s"expected ParseError, got $other")
  }

  private def assertParsesTo(
    text: String,
    limits: SseParserLimits,
    expected: List[ServerSentEvent]
  )(using loc: Location): Unit = {
    for decoding <- List(SseDecoding.Replace, SseDecoding.Strict) do {
      assertEquals(
        ServerSentEvent.parse(text, decoding, limits).assertSuccess,
        expected,
        s"parse $decoding"
      )
      val events = ListBuffer.empty[ServerSentEvent]
      ServerSentEvent
        .parseChunks(
          ChunkStream.fromString(text),
          event => { events += event; true },
          Charset.UTF8,
          decoding,
          limits
        )
        .assertSuccess
      assertEquals(events.toList, expected, s"parseChunks $decoding")
      assertEquals(
        ServerSentEvent
          .parseStream(ChunkStream.fromString(text), Charset.UTF8, decoding, limits)
          .assertSuccess,
        expected,
        s"parseStream $decoding"
      )
    }
  }

  private def assertLimitFailure(
    text: String,
    limits: SseParserLimits,
    expectedReason: String
  )(using loc: Location): Unit = {
    for decoding <- List(SseDecoding.Replace, SseDecoding.Strict) do {
      assertLimitError(
        ServerSentEvent.parse(text, decoding, limits).assertFailure,
        expectedReason
      )
      val events = ListBuffer.empty[ServerSentEvent]
      assertLimitError(
        ServerSentEvent
          .parseChunks(
            ChunkStream.fromString(text),
            event => { events += event; true },
            Charset.UTF8,
            decoding,
            limits
          )
          .assertFailure,
        expectedReason
      )
      assertEquals(events.toList, Nil, s"parseChunks events $decoding")
      assertLimitError(
        ServerSentEvent
          .parseStream(ChunkStream.fromString(text), Charset.UTF8, decoding, limits)
          .assertFailure,
        expectedReason
      )
    }
  }

  private def assertEverySplitFails(
    text: String,
    limits: SseParserLimits,
    expectedEvents: List[ServerSentEvent],
    expectedReason: String
  )(using loc: Location): Unit = {
    for i <- 0 to text.length do {
      for decoding <- List(SseDecoding.Replace, SseDecoding.Strict) do {
        val events = ListBuffer.empty[ServerSentEvent]
        val error = ServerSentEvent
          .parseChunks(
            streamOf(List(text.substring(0, i), text.substring(i))),
            event => { events += event; true },
            Charset.UTF8,
            decoding,
            limits
          )
          .assertFailure
        assertLimitError(error, expectedReason)
        assertEquals(events.toList, expectedEvents, s"split at $i, $decoding")
      }
    }
  }

  private def countingTail(pulls: AtomicInteger): ChunkStream =
    ChunkStream.eval(Eru.effectTotal {
      pulls.incrementAndGet()
      ChunkStream.fail(HttpError.NetworkError("tail must not be pulled"))
    })

  test("default limits are 64 KiB line and 256 KiB event characters") {
    assertEquals(SseParserLimits.DefaultMaxLineLength, DefaultLine)
    assertEquals(SseParserLimits.DefaultMaxEventSize, DefaultEvent)
    assertEquals(SseParserLimits.default, SseParserLimits(DefaultLine, DefaultEvent))
    assertEquals(SseParserLimits().maxLineLength, DefaultLine)
    assertEquals(SseParserLimits().maxEventSize, DefaultEvent)
  }

  test("invalid SseParserLimits are rejected at construction") {
    intercept[IllegalArgumentException](SseParserLimits(maxLineLength = 0))
    intercept[IllegalArgumentException](SseParserLimits(maxLineLength = -1))
    intercept[IllegalArgumentException](SseParserLimits(maxEventSize = 0))
    intercept[IllegalArgumentException](SseParserLimits(maxEventSize = -7))
  }

  test("exact maxLineLength succeeds and one character over fails at default limits") {
    val value = "x" * (DefaultLine - 6)
    val exact = s"data: $value\n\n"
    assertParsesTo(exact, SseParserLimits.default, List(ServerSentEvent.data(value)))

    val over = s"data: ${value}y\n\n"
    assertLimitFailure(
      over,
      SseParserLimits.default,
      s"SSE line exceeds maxLineLength=$DefaultLine characters"
    )
  }

  test("exact maxEventSize succeeds and one character over fails at default limits") {
    val chunks = List(65530, 65530, 65530, 65530, 20)
    val exactText = chunks.map(n => s"data: ${"x" * n}\n").mkString + "\n"
    val exactData = chunks.map(n => "x" * n).mkString("\n")
    assertEquals(exactData.length, DefaultEvent)
    assertParsesTo(exactText, SseParserLimits.default, List(ServerSentEvent.data(exactData)))

    val overChunks = chunks.init :+ 21
    val overText = overChunks.map(n => s"data: ${"x" * n}\n").mkString + "\n"
    assertLimitFailure(
      overText,
      SseParserLimits.default,
      s"SSE event exceeds maxEventSize=$DefaultEvent characters"
    )
  }

  test("custom small limits enforce exact boundaries and count data separators") {
    val limits = SseParserLimits(maxLineLength = 8, maxEventSize = 16)

    assertParsesTo("data: ab\n\n", limits, List(ServerSentEvent.data("ab")))
    assertLimitFailure(
      "data: abc\n\n",
      limits,
      "SSE line exceeds maxLineLength=8 characters"
    )

    val exactText = ("data: ab\n" * 5) + "data: a\n\n"
    val exactData = ("ab\n" * 5) + "a"
    assertEquals(exactData.length, 16)
    assertParsesTo(exactText, limits, List(ServerSentEvent.data(exactData)))

    val overText = ("data: ab\n" * 6) + "\n"
    assertLimitFailure(
      overText,
      limits,
      "SSE event exceeds maxEventSize=16 characters"
    )
  }

  test("event state resets after dispatch so multiple in-limit events succeed") {
    val limits = SseParserLimits(maxLineLength = 8, maxEventSize = 16)
    val one = ("data: ab\n" * 5) + "data: a\n\n"
    val oneData = ("ab\n" * 5) + "a"
    val text = one + one
    assertParsesTo(
      text,
      limits,
      List(ServerSentEvent.data(oneData), ServerSentEvent.data(oneData))
    )
  }

  test("id, event, and retry values are bounded by maxLineLength only") {
    val limits = SseParserLimits(maxLineLength = 16, maxEventSize = 4)
    val text =
      "id: 1234567890\n" +
        "event: abcdefghi\n" +
        "retry: 12345\n" +
        "data: abcd\n\n"
    val expected = List(
      ServerSentEvent(
        data = "abcd",
        id = Some("1234567890"),
        event = Some("abcdefghi"),
        retry = Some(12345)
      )
    )
    assertParsesTo(text, limits, expected)

    val overId = "id: 1234567890123\ndata: abcd\n\n"
    assertLimitFailure(
      overId,
      limits,
      "SSE line exceeds maxLineLength=16 characters"
    )
  }

  test("limit failure stops at the violating character and delivers no later event") {
    val limits = SseParserLimits(maxLineLength = 8, maxEventSize = 16)
    val tailPulls = new AtomicInteger(0)
    val tail = countingTail(tailPulls)
    val stream = streamOf(
      List(
        "data: ok\n\ndata: ab",
        "c\n\ndata: later\n\n"
      )
    ) ++ tail
    val events = ListBuffer.empty[ServerSentEvent]
    val error = ServerSentEvent
      .parseChunks(
        stream,
        event => { events += event; true },
        Charset.UTF8,
        SseDecoding.Replace,
        limits
      )
      .assertFailure
    assertLimitError(error, "SSE line exceeds maxLineLength=8 characters")
    assertEquals(events.toList, List(ServerSentEvent.data("ok")))
    assertEquals(tailPulls.get(), 0)
  }

  test("event limit failure stops pulling and keeps earlier events") {
    val limits = SseParserLimits(maxLineLength = 8, maxEventSize = 16)
    val tailPulls = new AtomicInteger(0)
    val tail = countingTail(tailPulls)
    val stream = streamOf(
      List(
        "data: ok\n\n" + ("data: ab\n" * 5),
        "data: ab\n"
      )
    ) ++ tail
    val events = ListBuffer.empty[ServerSentEvent]
    val error = ServerSentEvent
      .parseChunks(
        stream,
        event => { events += event; true },
        Charset.UTF8,
        SseDecoding.Strict,
        limits
      )
      .assertFailure
    assertLimitError(error, "SSE event exceeds maxEventSize=16 characters")
    assertEquals(events.toList, List(ServerSentEvent.data("ok")))
    assertEquals(tailPulls.get(), 0)
  }

  test("every two-chunk split of an over-limit line has the same outcome and error") {
    val limits = SseParserLimits(maxLineLength = 8, maxEventSize = 16)
    for terminator <- List("\r\n", "\r", "\n") do {
      val text = s"data: ok${terminator}${terminator}data: abc${terminator}${terminator}"
      assertEverySplitFails(
        text,
        limits,
        List(ServerSentEvent.data("ok")),
        "SSE line exceeds maxLineLength=8 characters"
      )
    }
  }

  test("every two-chunk split of an over-limit event has the same outcome and error") {
    val limits = SseParserLimits(maxLineLength = 8, maxEventSize = 16)
    for terminator <- List("\r\n", "\r", "\n") do {
      val text =
        s"data: ok${terminator}${terminator}" +
          (s"data: ab${terminator}" * 6) + terminator
      assertEverySplitFails(
        text,
        limits,
        List(ServerSentEvent.data("ok")),
        "SSE event exceeds maxEventSize=16 characters"
      )
    }
  }

  test("parseStream propagates limit ParseError and keeps earlier pull HttpError unchanged") {
    val limits = SseParserLimits(maxLineLength = 8, maxEventSize = 16)
    for decoding <- List(SseDecoding.Replace, SseDecoding.Strict) do {
      val limitError = ServerSentEvent
        .parseStream(ChunkStream.fromString("data: abc\n\n"), Charset.UTF8, decoding, limits)
        .assertFailure
      assertLimitError(limitError, "SSE line exceeds maxLineLength=8 characters")

      val pulls = List[HttpError](
        HttpError.NetworkError("boom"),
        HttpError.TimeoutError("read timeout")
      )
      pulls.foreach { expected =>
        val stream = ChunkStream.fromString("data: ok\n\n") ++ ChunkStream.fail(expected)
        val error = ServerSentEvent
          .parseStream(stream, Charset.UTF8, decoding, limits)
          .assertFailure
        error match {
          case e: HttpError.NetworkError => assertEquals(e, expected)
          case e: HttpError.TimeoutError => assertEquals(e, expected)
          case other => fail(s"expected original HttpError $expected, got $other")
        }
      }
    }
  }
}
