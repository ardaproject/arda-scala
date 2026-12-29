package org.ardaproject.eru.http.hostile

import munit.*

import java.util.concurrent.atomic.AtomicInteger

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*

/** Hostile tests for the bounded SSE parser.
  *
  * A hostile server can stream endless `data:` lines without a blank line or an endless line
  * without a terminator. The parser must fail at the configured character limit with a typed
  * `ParseError`, stop pulling chunks, discard its buffers, and deliver no later event.
  */
class SseParserHostileSpec extends HostileTestBase {

  private val HeapBoundBytes = 32L * 1024 * 1024
  private val SseReference = "WHATWG HTML §9.2.6"

  private def countingChunks(
    chunkText: String,
    pulls: AtomicInteger,
    maxChunks: Int
  ): ChunkStream =
    ChunkStream.eval(Eru.effectTotal {
      val n = pulls.incrementAndGet()
      if n > maxChunks then ChunkStream.fail(HttpError.NetworkError("bounded generator exhausted"))
      else
        ChunkStream.single(Chunk.fromString(chunkText, Charset.UTF8)) ++
          countingChunks(chunkText, pulls, maxChunks)
    })

  private def finalizingChunks(
    chunkText: String,
    pulls: AtomicInteger,
    finalizers: AtomicInteger,
    maxChunks: Int
  ): ChunkStream =
    ChunkStream.eval(
      Eru.effectTotal {
        val n = pulls.incrementAndGet()
        if n > maxChunks then ChunkStream.fail(HttpError.NetworkError("bounded generator exhausted"))
        else
          ChunkStream.single(Chunk.fromString(chunkText, Charset.UTF8)) ++
            finalizingChunks(chunkText, pulls, finalizers, maxChunks)
      }
        .ensure(Eru.effectTotal { finalizers.incrementAndGet(); () })
    )

  private def assertParseError(
    outcome: Result[ParseError | HttpError, Unit],
    expectedReason: String
  )(using loc: Location): Unit = outcome match {
    case Result.Success(_) => fail("expected limit ParseError, got success")
    case Result.Failure(error: ParseError) =>
      assertEquals(error.value, "limits")
      assertEquals(error.reason, expectedReason)
      assertEquals(error.rfc, SseReference)
    case Result.Failure(error) => fail(s"expected limit ParseError, got $error")
  }

  private def assertResourceBounds(
    label: String,
    delta: ResourceSnapshot,
    pulls: Int
  )(using loc: Location): Unit = {
    println(
      s"SSE hostile $label: pulls=$pulls delta=$delta " +
        s"heapBytes=${delta.heapUsedBytes} nonHeapBytes=${delta.nonHeapUsedBytes} " +
        s"fds=${delta.openFileDescriptors} threads=${delta.threadCount} peakThreads=${delta.peakThreadCount} " +
        s"heapBound=$HeapBoundBytes conditions=HOSTILE=true forked-test-jvm ResourceSnapshot.capture=2xSystem.gc+50ms"
    )
    assert(
      delta.heapUsedBytes < HeapBoundBytes,
      s"$label heap delta ${delta.heapUsedBytes} bytes exceeds $HeapBoundBytes"
    )
    assert(delta.threadCount <= 8, s"$label thread delta ${delta.threadCount}")
    if ResourceSnapshot.fdCountSupported then {
      assert(delta.openFileDescriptors <= 4, s"$label FD delta ${delta.openFileDescriptors}")
    }
  }

  test("endless data lines without a blank line hit maxEventSize in Replace and Strict") {
    requireHostileMode()

    val defaultEvent = SseParserLimits.DefaultMaxEventSize
    val expectedReason = s"SSE event exceeds maxEventSize=$defaultEvent characters"
    // Each "data: x\n" chunk adds value length 1 plus a 1-character separator after the first,
    // so pending event size is 2n - 1 after n lines. The smallest n over the limit is 131073.
    val expectedPulls = defaultEvent / 2 + 1
    val maxChunks = 200000

    for decoding <- List(SseDecoding.Replace, SseDecoding.Strict) do {
      ServerSentEvent
        .parseChunks(ChunkStream.fromString("data: x\n\n"), _ => true, Charset.UTF8, decoding)
        .attempt
        .unsafeRunSync(): Unit

      val pulls = new AtomicInteger(0)
      val events = new AtomicInteger(0)
      val before = ResourceSnapshot.capture()
      val outcome = ServerSentEvent
        .parseChunks(
          countingChunks("data: x\n", pulls, maxChunks),
          _ => { events.incrementAndGet(); true },
          Charset.UTF8,
          decoding
        )
        .attempt
        .unsafeRunSync()
      val after = ResourceSnapshot.capture()
      val delta = after.minus(before)

      assertParseError(outcome, expectedReason)
      assertEquals(pulls.get(), expectedPulls, s"$decoding pulls must stop at the event limit")
      assert(pulls.get() < maxChunks, s"$decoding generator must not be exhausted")
      assertEquals(events.get(), 0)
      assertResourceBounds(s"event-lines-$decoding", delta, pulls.get())
    }
  }

  test("oversized line without a newline hits maxLineLength in Replace and Strict") {
    requireHostileMode()

    val defaultLine = SseParserLimits.DefaultMaxLineLength
    val chunkSize = 4096
    val expectedReason = s"SSE line exceeds maxLineLength=$defaultLine characters"
    // 16 chunks reach the exact 65536-character limit; the first character of chunk 17 fails.
    val expectedPulls = defaultLine / chunkSize + 1
    val maxChunks = 1000

    for decoding <- List(SseDecoding.Replace, SseDecoding.Strict) do {
      ServerSentEvent
        .parseChunks(ChunkStream.fromString("data: ok\n\n"), _ => true, Charset.UTF8, decoding)
        .attempt
        .unsafeRunSync(): Unit

      val pulls = new AtomicInteger(0)
      val events = new AtomicInteger(0)
      val before = ResourceSnapshot.capture()
      val outcome = ServerSentEvent
        .parseChunks(
          countingChunks("x" * chunkSize, pulls, maxChunks),
          _ => { events.incrementAndGet(); true },
          Charset.UTF8,
          decoding
        )
        .attempt
        .unsafeRunSync()
      val after = ResourceSnapshot.capture()
      val delta = after.minus(before)

      assertParseError(outcome, expectedReason)
      assertEquals(pulls.get(), expectedPulls, s"$decoding pulls must stop at the line limit")
      assert(pulls.get() < maxChunks, s"$decoding generator must not be exhausted")
      assertEquals(events.get(), 0)
      assertResourceBounds(s"oversized-line-$decoding", delta, pulls.get())
    }
  }

  test("oversized single event fails at maxEventSize, stops pulling, and runs ensure finalizers") {
    requireHostileMode()

    val limits = SseParserLimits(maxLineLength = 8, maxEventSize = 16)
    val pulls = new AtomicInteger(0)
    val finalizers = new AtomicInteger(0)
    val parseFinalized = new java.util.concurrent.atomic.AtomicBoolean(false)
    val events = new AtomicInteger(0)
    val stream = finalizingChunks("data: ab\n", pulls, finalizers, maxChunks = 100)

    val before = ResourceSnapshot.capture()
    val outcome = ServerSentEvent
      .parseChunks(
        stream,
        _ => { events.incrementAndGet(); true },
        Charset.UTF8,
        SseDecoding.Strict,
        limits
      )
      .ensure(Eru.effectTotal { parseFinalized.set(true); () })
      .attempt
      .unsafeRunSync()
    val after = ResourceSnapshot.capture()
    val delta = after.minus(before)

    // Five lines reach 14 characters; the sixth line would reach 17 and fails before appending.
    assertParseError(outcome, "SSE event exceeds maxEventSize=16 characters")
    assertEquals(pulls.get(), 6)
    assertEquals(finalizers.get(), pulls.get(), "each pulled chunk's ensure finalizer must run")
    assertEquals(parseFinalized.get(), true, "parse effect ensure finalizer must run on failure")
    assertEquals(events.get(), 0)
    assertResourceBounds("single-event-finalizers", delta, pulls.get())
  }
}
