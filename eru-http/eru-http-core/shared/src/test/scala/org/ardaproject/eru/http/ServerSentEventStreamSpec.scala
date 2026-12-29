package org.ardaproject.eru.http

import munit.*

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ListBuffer

import org.ardaproject.eru.*

import TestHelpers.*

class ServerSentEventStreamSpec extends FunSuite {

  private def streamOf(chunks: List[String], charset: Charset = Charset.UTF8): ChunkStream = {
    ChunkStream.fromChunks(chunks.map(chunk => Chunk.fromString(chunk, charset))*)
  }

  private def streamOfBytes(chunks: List[Array[Byte]]): ChunkStream = {
    ChunkStream.fromChunks(chunks.map(bytes => Chunk.fromBytes(Bytes.fromArray(bytes)))*)
  }

  private def collectEvents(
    stream: ChunkStream,
    charset: Charset = Charset.UTF8,
    decoding: SseDecoding = SseDecoding.Replace
  )(using loc: Location): List[ServerSentEvent] = {
    val events = ListBuffer.empty[ServerSentEvent]
    ServerSentEvent
      .parseChunks(stream, event => { events += event; true }, charset, decoding)
      .assertSuccess
    events.toList
  }

  private def assertStrictDecodeError(error: ParseError | HttpError, expectedReason: String)(using
    loc: Location
  ): ParseError = {
    error match {
      case e: ParseError =>
        assertEquals(e.value, "utf8")
        assertEquals(e.reason, expectedReason)
        assertEquals(e.rfc, "WHATWG Encoding Standard UTF-8 decode")
        assert(e.message.contains("WHATWG Encoding Standard UTF-8 decode"), e.message)
        e
      case other => fail(s"expected ParseError, got $other")
    }
  }

  private def assertOriginalHttpError(actual: ParseError | HttpError, expected: HttpError)(using
    loc: Location
  ): Unit = {
    (actual, expected) match {
      case (a: HttpError.NetworkError, e: HttpError.NetworkError) => assertEquals(a, e)
      case (a: HttpError.TimeoutError, e: HttpError.TimeoutError) => assertEquals(a, e)
      case (a: HttpError.PayloadTooLarge, e: HttpError.PayloadTooLarge) => assertEquals(a, e)
      case (a, e) => fail(s"expected original HttpError $e, got $a")
    }
  }

  test("parseStream returns the original typed HttpError on a failing stream (A4)") {
    val stream = ChunkStream.fromString("data: one\n\n") ++
      ChunkStream.fail(HttpError.NetworkError("boom"))
    val error: ParseError | HttpError = ServerSentEvent.parseStream(stream).assertFailure
    assertOriginalHttpError(error, HttpError.NetworkError("boom"))
  }

  test("parseChunks handles every two-chunk split of an LF frame") {
    val text = "event: update\ndata: line one\ndata: line two\nid: 7\n\n"
    val expected = List(
      ServerSentEvent(data = "line one\nline two", id = Some("7"), event = Some("update"))
    )
    for i <- 0 to text.length do {
      val events = collectEvents(streamOf(List(text.substring(0, i), text.substring(i))))
      assertEquals(events, expected, s"split at $i")
    }
  }

  test("parseChunks handles every two-chunk split of a CRLF frame") {
    val text = "event: update\r\ndata: line one\r\ndata: line two\r\nid: 7\r\n\r\n"
    val expected = List(
      ServerSentEvent(data = "line one\nline two", id = Some("7"), event = Some("update"))
    )
    for i <- 0 to text.length do {
      val events = collectEvents(streamOf(List(text.substring(0, i), text.substring(i))))
      assertEquals(events, expected, s"split at $i")
    }
  }

  test("parseChunks decodes UTF-8 sequences split across chunk boundaries") {
    val event = ServerSentEvent.data("Hello 世界 🌍")
    val text = event.toSSE
    val bytes = Bytes.fromString(text, Charset.UTF8).toArray
    val expected = List(event)
    assertEquals(ServerSentEvent.parse(text).assertSuccess, expected)

    for i <- 0 to bytes.length do {
      val events = collectEvents(streamOfBytes(List(bytes.slice(0, i), bytes.slice(i, bytes.length))))
      assertEquals(events, expected, s"byte split at $i")
    }

    val singleByteChunks = bytes.toList.map(byte => Array(byte))
    assertEquals(collectEvents(streamOfBytes(singleByteChunks)), expected)
  }

  test("parseChunks replaces malformed UTF-8 bytes like whole-buffer decoding") {
    val prefix = Bytes.fromString("data: ", Charset.UTF8).toArray
    val malformed = Array(0xe4.toByte, 0xb8.toByte)
    val suffix = Bytes.fromString("x\n\n", Charset.UTF8).toArray
    val bytes = prefix ++ malformed ++ suffix
    val wholeText = Bytes.fromArray(bytes).asString(Charset.UTF8)
    val expected = ServerSentEvent.parse(wholeText).assertSuccess

    val beforeSecondByte = collectEvents(
      streamOfBytes(List(bytes.slice(0, 7), bytes.slice(7, bytes.length)))
    )
    assertEquals(beforeSecondByte, expected)

    val truncated = prefix ++ malformed ++ Bytes.fromString("\n\n", Charset.UTF8).toArray
    val truncatedText = Bytes.fromArray(truncated).asString(Charset.UTF8)
    val truncatedExpected = ServerSentEvent.parse(truncatedText).assertSuccess
    val truncatedEvents = collectEvents(
      streamOfBytes(List(truncated.slice(0, 7), truncated.slice(7, truncated.length)))
    )
    assertEquals(truncatedEvents, truncatedExpected)
  }

  test("parseChunks decodes non-UTF-8 charsets across chunk boundaries") {
    List(Charset.ISO_8859_1, Charset.UTF16).foreach { charset =>
      val event = ServerSentEvent.data("café")
      val text = event.toSSE
      val bytes = Bytes.fromString(text, charset).toArray
      val decodedText = Bytes.fromArray(bytes).asString(charset)
      val expected = List(event)
      assertEquals(ServerSentEvent.parse(decodedText).assertSuccess, expected)

      for i <- 0 to bytes.length do {
        val events = collectEvents(
          streamOfBytes(List(bytes.slice(0, i), bytes.slice(i, bytes.length))),
          charset
        )
        assertEquals(events, expected, s"${charset.name} byte split at $i")
      }
    }
  }

  test("parseChunks with Strict decoding accepts valid UTF-8 including multi-byte characters (A2)") {
    val text = "data: Hello 世界 🌍\n\n"
    val expected = List(ServerSentEvent.data("Hello 世界 🌍"))
    val bytes = Bytes.fromString(text, Charset.UTF8).toArray
    assertEquals(
      collectEvents(streamOfBytes(List(bytes)), decoding = SseDecoding.Strict),
      expected
    )
    assertEquals(
      ServerSentEvent
        .parseStream(streamOfBytes(List(bytes)), Charset.UTF8, SseDecoding.Strict)
        .assertSuccess,
      expected
    )
  }

  test("parseChunks with Strict decoding accepts split multi-byte UTF-8 and split BOM (A2)") {
    val text = "data: 世界\n\n"
    val expected = List(ServerSentEvent.data("世界"))
    val bytes = Bytes.fromString(text, Charset.UTF8).toArray
    for i <- 0 to bytes.length do {
      val events = collectEvents(
        streamOfBytes(List(bytes.slice(0, i), bytes.slice(i, bytes.length))),
        decoding = SseDecoding.Strict
      )
      assertEquals(events, expected, s"byte split at $i")
    }
    val singleByteChunks = bytes.toList.map(byte => Array(byte))
    assertEquals(
      collectEvents(streamOfBytes(singleByteChunks), decoding = SseDecoding.Strict),
      expected
    )
    val bom = Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte)
    val tail = Bytes.fromString("data: x\n\n", Charset.UTF8).toArray
    val all = bom ++ tail
    val bomExpected = List(ServerSentEvent.data("x"))
    for i <- 0 to bom.length do {
      val events = collectEvents(
        streamOfBytes(List(all.slice(0, i), all.slice(i, all.length))),
        decoding = SseDecoding.Strict
      )
      assertEquals(events, bomExpected, s"BOM split at $i")
    }
    val bomSingleBytes = all.toList.map(byte => Array(byte))
    assertEquals(
      collectEvents(streamOfBytes(bomSingleBytes), decoding = SseDecoding.Strict),
      bomExpected
    )
    assertEquals(
      ServerSentEvent
        .parseStream(streamOfBytes(List(all)), Charset.UTF8, SseDecoding.Strict)
        .assertSuccess,
      bomExpected
    )
  }

  test("parseChunks with Strict decoding fails malformed UTF-8 and keeps earlier events (A2)") {
    val badChunk = Array(0x64.toByte, 0x61.toByte, 0x74.toByte, 0x61.toByte, 0x3a.toByte, 0x20.toByte) ++
      Array(0xe4.toByte, 0xb8.toByte, 0x78.toByte, 0x0a.toByte, 0x0a.toByte)
    val events = ListBuffer.empty[ServerSentEvent]
    val stream = ChunkStream.fromString("data: one\n\n") ++ streamOfBytes(List(badChunk))
    val error: ParseError | HttpError = ServerSentEvent
      .parseChunks(stream, event => { events += event; true }, decoding = SseDecoding.Strict)
      .assertFailure
    assertEquals(events.toList, List(ServerSentEvent.data("one")))
    assertStrictDecodeError(error, "malformed UTF-8 input")
    val streamError: ParseError | HttpError = ServerSentEvent
      .parseStream(streamOfBytes(List(badChunk)), Charset.UTF8, SseDecoding.Strict)
      .assertFailure
    assertStrictDecodeError(streamError, "malformed UTF-8 input")
  }

  test("parseChunks and parseStream with Strict decoding fail incomplete UTF-8 at EOF (A2)") {
    val complete = Bytes.fromString("data: x\n\n", Charset.UTF8).toArray
    val incomplete = Array(0xe4.toByte, 0xb8.toByte)
    val partialFrame = Bytes.fromString("data: x\n\ndata: ", Charset.UTF8).toArray
    val cases = List(
      (complete ++ incomplete, List(ServerSentEvent.data("x"))),
      (partialFrame ++ incomplete, List(ServerSentEvent.data("x"))),
      (incomplete, Nil)
    )
    cases.foreach { case (bytes, earlierEvents) =>
      val events = ListBuffer.empty[ServerSentEvent]
      val error: ParseError | HttpError = ServerSentEvent
        .parseChunks(streamOfBytes(List(bytes)), event => { events += event; true }, decoding = SseDecoding.Strict)
        .assertFailure
      assertEquals(events.toList, earlierEvents)
      assertStrictDecodeError(error, "incomplete UTF-8 sequence at end of input")

      val streamError: ParseError | HttpError = ServerSentEvent
        .parseStream(streamOfBytes(List(bytes)), Charset.UTF8, SseDecoding.Strict)
        .assertFailure
      assertStrictDecodeError(streamError, "incomplete UTF-8 sequence at end of input")

      assertEquals(
        collectEvents(streamOfBytes(List(bytes)), decoding = SseDecoding.Replace),
        earlierEvents
      )
      assertEquals(
        ServerSentEvent
          .parseStream(streamOfBytes(List(bytes)), Charset.UTF8, SseDecoding.Replace)
          .assertSuccess,
        earlierEvents
      )
    }
  }

  test("parseChunks distinguishes strict decode ParseError from pull HttpError (A2, A4)") {
    val malformed = Array(0x64.toByte, 0x61.toByte, 0x74.toByte, 0x61.toByte, 0x3a.toByte, 0x20.toByte) ++
      Array(0xe4.toByte, 0xb8.toByte, 0x78.toByte, 0x0a.toByte, 0x0a.toByte)
    val decodeError: ParseError | HttpError = ServerSentEvent
      .parseChunks(streamOfBytes(List(malformed)), _ => true, decoding = SseDecoding.Strict)
      .assertFailure
    assertStrictDecodeError(decodeError, "malformed UTF-8 input")

    val pullError: ParseError | HttpError = ServerSentEvent
      .parseChunks(ChunkStream.fail(HttpError.TimeoutError("read timeout")), _ => true)
      .assertFailure
    pullError match {
      case e: HttpError.TimeoutError => assertEquals(e, HttpError.TimeoutError("read timeout"))
      case other => fail(s"expected original HttpError.TimeoutError, got $other")
    }
  }

  test("parseChunks handles CRLF, LF, CR, and mixed line endings") {
    val text =
      ": comment\r\n" +
        "event: update\r\n" +
        "data: first line\r" +
        "data: second line\n" +
        "id: 7\r\n" +
        "retry: 1500\n" +
        "\r\n" +
        "data: third\r" +
        "\r" +
        "data: fourth\n\n"
    val expected = List(
      ServerSentEvent(
        data = "first line\nsecond line",
        id = Some("7"),
        event = Some("update"),
        retry = Some(1500)
      ),
      ServerSentEvent.data("third"),
      ServerSentEvent.data("fourth")
    )
    assertEquals(ServerSentEvent.parse(text).assertSuccess, expected)
    assertEquals(collectEvents(streamOf(List(text))), expected)
    assertEquals(collectEvents(streamOf(text.grouped(3).toList)), expected)
  }

  test("parseChunks ignores unknown fields, comments, malformed retries, and colonless lines") {
    val text =
      "unknown: x\n" +
        ": comment\n" +
        "data: A\n" +
        "no colon here\n" +
        "retry: nope\n" +
        "retry: -5\n" +
        "\n"
    val expected = List(ServerSentEvent.data("A"))
    assertEquals(ServerSentEvent.parse(text).assertSuccess, expected)
    assertEquals(collectEvents(streamOf(List(text))), expected)

    val validRetryText = "data: A\nretry: 42\n\n"
    val validExpected = List(ServerSentEvent(data = "A", retry = Some(42)))
    assertEquals(ServerSentEvent.parse(validRetryText).assertSuccess, validExpected)
    assertEquals(collectEvents(streamOf(List(validRetryText))), validExpected)
  }

  test("parseChunks dispatches only with data and preserves per-event field reset (WHATWG HTML §9.2.6)") {
    List("data:\n\n", "data: \n\n").foreach { text =>
      val expected = List(ServerSentEvent(data = ""))
      assertEquals(ServerSentEvent.parse(text).assertSuccess, expected, s"parse on $text")
      assertEquals(collectEvents(streamOf(List(text))), expected, s"parseChunks on $text")
    }

    List("event: notice\n\n", "retry: 250\n\n", "id: 7\n\n").foreach { text =>
      assertEquals(ServerSentEvent.parse(text).assertSuccess, Nil, s"parse on $text")
      assertEquals(collectEvents(streamOf(List(text))), Nil, s"parseChunks on $text")
    }

    val afterDataLess = "id: 7\nevent: notice\nretry: 250\n\ndata: x\n\n"
    val afterDataLessExpected = List(ServerSentEvent(data = "x"))
    assertEquals(ServerSentEvent.parse(afterDataLess).assertSuccess, afterDataLessExpected)
    assertEquals(collectEvents(streamOf(List(afterDataLess))), afterDataLessExpected)

    val resetText =
      "event: update\nid: 9\nretry: 100\ndata: first\n\ndata: second\n\n"
    val resetExpected = List(
      ServerSentEvent(data = "first", id = Some("9"), event = Some("update"), retry = Some(100)),
      ServerSentEvent.data("second")
    )
    assertEquals(ServerSentEvent.parse(resetText).assertSuccess, resetExpected)
    assertEquals(collectEvents(streamOf(List(resetText))), resetExpected)
  }

  test("parseChunks ignores ID containing null character per WHATWG HTML §9.2.6") {
    val text = "data: ok\n\nid: bad\u0000id\ndata: after\n\n"
    val expected = List(ServerSentEvent.data("ok"), ServerSentEvent.data("after"))
    assertEquals(ServerSentEvent.parse(text).assertSuccess, expected)
    assertEquals(collectEvents(streamOf(List(text))), expected)

    val retainedText = "id: good\nid: bad\u0000id\ndata: x\n\nid: later\ndata: y\n\n"
    val retainedExpected = List(
      ServerSentEvent(data = "x", id = Some("good")),
      ServerSentEvent(data = "y", id = Some("later"))
    )
    assertEquals(ServerSentEvent.parse(retainedText).assertSuccess, retainedExpected)
    assertEquals(collectEvents(streamOf(List(retainedText))), retainedExpected)
  }

  test("parseChunks delivers events before a stream failure and returns the original HttpError (A4)") {
    val events = ListBuffer.empty[ServerSentEvent]
    val stream = ChunkStream.fromString("data: one\n\n") ++
      ChunkStream.fail(HttpError.NetworkError("boom"))
    val error: ParseError | HttpError = ServerSentEvent
      .parseChunks(stream, event => { events += event; true })
      .assertFailure
    assertEquals(events.toList, List(ServerSentEvent.data("one")))
    error match {
      case e: HttpError.NetworkError => assertEquals(e, HttpError.NetworkError("boom"))
      case other => fail(s"expected original HttpError.NetworkError, got $other")
    }
  }

  test("parseChunks ignores ID containing null character and pulls the tail (WHATWG HTML §9.2.6, A4)") {
    val tailPulls = new AtomicInteger(0)
    val tail = ChunkStream.eval(Eru.effectTotal {
      tailPulls.incrementAndGet()
      ChunkStream.fail(HttpError.NetworkError("tail must not be pulled"))
    })
    val events = ListBuffer.empty[ServerSentEvent]
    val stream = ChunkStream.fromString("data: ok\n\nid: bad\u0000id\n\n") ++ tail
    val error: ParseError | HttpError = ServerSentEvent
      .parseChunks(stream, event => { events += event; true })
      .assertFailure
    assertEquals(events.toList, List(ServerSentEvent.data("ok")))
    error match {
      case e: HttpError.NetworkError =>
        assertEquals(e, HttpError.NetworkError("tail must not be pulled"))
      case other => fail(s"expected original HttpError.NetworkError, got $other")
    }
    assertEquals(tailPulls.get(), 1)
  }

  test("parseChunks returns the original typed HttpError on a failing stream (A4)") {
    val pullFailures: List[HttpError] = List(
      HttpError.NetworkError("boom"),
      HttpError.TimeoutError("read timeout"),
      HttpError.PayloadTooLarge(declaredSize = 1000L, maxSize = 10)
    )
    pullFailures.foreach { expected =>
      val events = ListBuffer.empty[ServerSentEvent]
      val error: ParseError | HttpError = ServerSentEvent
        .parseChunks(ChunkStream.fail(expected), event => { events += event; true })
        .assertFailure
      assertEquals(events.toList, Nil)
      assertOriginalHttpError(error, expected)
    }
  }

  test("parseChunks delivers earlier events and returns the original typed HttpError (A4)") {
    val pullFailures: List[HttpError] = List(
      HttpError.NetworkError("boom"),
      HttpError.TimeoutError("read timeout"),
      HttpError.PayloadTooLarge(declaredSize = 1000L, maxSize = 10)
    )
    pullFailures.foreach { expected =>
      val events = ListBuffer.empty[ServerSentEvent]
      val stream = ChunkStream.fromString("data: one\n\n") ++ ChunkStream.fail(expected)
      val error: ParseError | HttpError = ServerSentEvent
        .parseChunks(stream, event => { events += event; true })
        .assertFailure
      assertEquals(events.toList, List(ServerSentEvent.data("one")))
      assertOriginalHttpError(error, expected)
    }
  }

  test("parseStream returns the original typed HttpError without a list (A4)") {
    val pullFailures: List[HttpError] = List(
      HttpError.NetworkError("boom"),
      HttpError.TimeoutError("read timeout"),
      HttpError.PayloadTooLarge(declaredSize = 1000L, maxSize = 10)
    )
    pullFailures.foreach { expected =>
      val stream = ChunkStream.fromString("data: one\n\n") ++ ChunkStream.fail(expected)
      val error: ParseError | HttpError = ServerSentEvent.parseStream(stream).assertFailure
      assertOriginalHttpError(error, expected)
    }
  }

  test("parseChunks processes colonless lines as fields per WHATWG HTML §9.2.6") {
    val colonlessData = "data\n\n"
    val colonlessExpected = List(ServerSentEvent(data = ""))
    assertEquals(ServerSentEvent.parse(colonlessData).assertSuccess, colonlessExpected)
    assertEquals(collectEvents(streamOf(List(colonlessData))), colonlessExpected)

    val unknownColonless = "data: Test\nno colon here\n\n"
    val unknownExpected = List(ServerSentEvent(data = "Test"))
    assertEquals(ServerSentEvent.parse(unknownColonless).assertSuccess, unknownExpected)
    assertEquals(collectEvents(streamOf(List(unknownColonless))), unknownExpected)

    val commentAndColonless = ": comment\ndata\n\n"
    assertEquals(ServerSentEvent.parse(commentAndColonless).assertSuccess, colonlessExpected)
    assertEquals(collectEvents(streamOf(List(commentAndColonless))), colonlessExpected)
  }

  test("parseChunks discards pending event at EOF per WHATWG HTML §9.2.6") {
    List("data: x", "data: x\n").foreach { text =>
      val label = text.replace("\n", "\\n")
      assertEquals(ServerSentEvent.parse(text).assertSuccess, Nil, s"parse on $label")
      assertEquals(collectEvents(streamOf(List(text))), Nil, s"parseChunks on $label")
    }

    val trailing = "data: x"
    for i <- 0 to trailing.length do {
      val chunks = streamOf(List(trailing.substring(0, i), trailing.substring(i)))
      assertEquals(collectEvents(chunks), Nil, s"split at $i")
    }

    val partialSecond = "data: a\n\ndata: b"
    assertEquals(ServerSentEvent.parse(partialSecond).assertSuccess, List(ServerSentEvent.data("a")))
    assertEquals(collectEvents(streamOf(List(partialSecond))), List(ServerSentEvent.data("a")))

    val complete = "data: x\n\n"
    assertEquals(ServerSentEvent.parse(complete).assertSuccess, List(ServerSentEvent.data("x")))
    assertEquals(collectEvents(streamOf(List(complete))), List(ServerSentEvent.data("x")))
  }

  test("parseChunks strips one leading UTF-8 BOM per WHATWG Encoding Standard") {
    val bomText = "\uFEFFdata: x\n\n"
    val expected = List(ServerSentEvent(data = "x"))
    assertEquals(ServerSentEvent.parse(bomText).assertSuccess, expected)
    assertEquals(collectEvents(streamOf(List(bomText))), expected)
    assertEquals(collectEvents(streamOf(List("\uFEFF", "data: x\n\n"))), expected)
    assertEquals(collectEvents(streamOf(List("", "\uFEFF", "data: x\n\n"))), expected)

    val bom = Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte)
    val tail = Bytes.fromString("data: x\n\n", Charset.UTF8).toArray
    val all = bom ++ tail
    for i <- 0 to bom.length do {
      val split = List(all.slice(0, i), all.slice(i, all.length))
      assertEquals(collectEvents(streamOfBytes(split)), expected, s"BOM split at $i")
      val withEmpty = Array.emptyByteArray :: split
      assertEquals(collectEvents(streamOfBytes(withEmpty)), expected, s"empty leading chunk and BOM split at $i")
    }
    val singleBytes = all.toList.map(byte => Array(byte))
    assertEquals(collectEvents(streamOfBytes(singleBytes)), expected)

    val embeddedBom = "data: \uFEFFx\n\n"
    assertEquals(ServerSentEvent.parse(embeddedBom).assertSuccess, List(ServerSentEvent.data("\uFEFFx")))
    assertEquals(collectEvents(streamOf(List(embeddedBom))), List(ServerSentEvent.data("\uFEFFx")))

    val doubleBom = "\uFEFF\uFEFFdata: x\n\n"
    assertEquals(ServerSentEvent.parse(doubleBom).assertSuccess, Nil)
    assertEquals(collectEvents(streamOf(List(doubleBom))), Nil)
  }

  test("parseChunks accepts only ASCII-digit retry values per WHATWG HTML §9.2.6") {
    def assertRetry(text: String, expected: List[ServerSentEvent])(using loc: Location): Unit = {
      assertEquals(ServerSentEvent.parse(text).assertSuccess, expected, s"parse on $text")
      assertEquals(collectEvents(streamOf(List(text))), expected, s"parseChunks on $text")
    }

    assertRetry("data: x\nretry: 5000\n\n", List(ServerSentEvent(data = "x", retry = Some(5000))))
    assertRetry("data: x\nretry: 0\n\n", List(ServerSentEvent(data = "x", retry = Some(0))))
    List("+5", "-1", "-100", "５", "invalid", "", "99999999999999999999").foreach { value =>
      assertRetry(s"data: x\nretry: $value\n\n", List(ServerSentEvent(data = "x")))
    }
  }

  test("parseChunks stops immediately when the callback returns false") {
    val tailPulls = new AtomicInteger(0)
    val tail = ChunkStream.eval(Eru.effectTotal {
      tailPulls.incrementAndGet()
      ChunkStream.fail(HttpError.NetworkError("tail must not be pulled"))
    })
    val events = ListBuffer.empty[ServerSentEvent]
    val stream = ChunkStream
      .fromString("data: one\n\ndata: two\n\nid: bad\u0000id\n\n") ++ tail
    ServerSentEvent.parseChunks(stream, event => { events += event; false }).assertSuccess
    assertEquals(events.toList, List(ServerSentEvent.data("one")))
    assertEquals(tailPulls.get(), 0)
  }

  test("parseChunks early stop does not pull a latch-gated stream") {
    val events = ListBuffer.empty[ServerSentEvent]
    val tailPulls = new AtomicInteger(0)
    val timedOut = new AtomicBoolean(false)
    val release = new CountDownLatch(1)
    val tail = ChunkStream.eval(Eru.effectTotal {
      tailPulls.incrementAndGet()
      if !release.await(2, TimeUnit.SECONDS) then timedOut.set(true)
      ChunkStream.fail(HttpError.NetworkError("tail must not be pulled"))
    })
    val stream = ChunkStream.fromString("data: one\n\ndata: two\n\n") ++ tail
    ServerSentEvent.parseChunks(stream, event => { events += event; false }).assertSuccess
    assertEquals(events.toList, List(ServerSentEvent.data("one")))
    assertEquals(tailPulls.get(), 0)
    assertEquals(timedOut.get(), false)
  }

  test("parseChunks delivers an event before pulling the next chunk") {
    val events = ListBuffer.empty[ServerSentEvent]
    val secondPulls = new AtomicInteger(0)
    val timedOut = new AtomicBoolean(false)
    val releaseSecond = new CountDownLatch(1)
    val second = ChunkStream.eval(Eru.effectTotal {
      secondPulls.incrementAndGet()
      if releaseSecond.await(2, TimeUnit.SECONDS) then ChunkStream.fromString("data: two\n\n")
      else {
        timedOut.set(true)
        ChunkStream.fail(HttpError.NetworkError("second pull waited for a later event"))
      }
    })
    val stream = ChunkStream.fromString("data: one\n\n") ++ second
    val result = ServerSentEvent.parseChunks(
      stream,
      event => {
        events += event
        if event.data == "one" then releaseSecond.countDown()
        true
      }
    )
    result.assertSuccess
    assertEquals(secondPulls.get(), 1)
    assertEquals(timedOut.get(), false)
    assertEquals(
      events.toList,
      List(ServerSentEvent.data("one"), ServerSentEvent.data("two"))
    )
  }

  test("parseChunks agrees with parse(text) and parseStream on compatible inputs") {
    val inputs = List(
      "",
      "data: Hello\n\n",
      "event: update\ndata: New message\n\n",
      "data: Line 1\ndata: Line 2\ndata: Line 3\n\n",
      ": comment\ndata: Real\n\n",
      "id: 1\nretry: 1000\nevent: test\ndata: Message\n\n",
      "data: Last event",
      "event: ping\n\n",
      "id: 1\n\n",
      "data: first\r\n\r\ndata: second\r\n\r\n"
    )
    inputs.foreach { text =>
      val label = text.replace("\r", "\\r").replace("\n", "\\n")
      val expected = ServerSentEvent.parse(text).assertSuccess
      assertEquals(collectEvents(streamOf(List(text))), expected, s"parseChunks on $label")
      val streamEvents = ServerSentEvent.parseStream(ChunkStream.fromString(text)).assertSuccess
      assertEquals(streamEvents, expected, s"parseStream on $label")
    }
  }
}
