package org.ardaproject.eru.http

import org.ardaproject.eru.*

/** Decoding policy for the SSE parsers.
  *
  * `Replace` uses the charset decoder replacement contract and matches [[Bytes.asString]]. `Strict`
  * reports malformed or unmappable input and an incomplete multi-byte sequence at end of input as a
  * `ParseError` citing `WHATWG Encoding Standard UTF-8 decode`.
  */
enum SseDecoding {
  case Replace
  case Strict
}

/** A Server-Sent Event as defined in the HTML5/WHATWG EventSource specification.
  *
  * Server-Sent Events (SSE) provide a standard way to push real-time updates from server to client
  * over HTTP. The SSE format is a simple text-based protocol where events are separated by blank
  * lines.
  *
  * Each event can have the following fields:
  *   - data: The payload of the event (can span multiple lines)
  *   - event: The event type name (optional, defaults to "message")
  *   - id: A unique identifier for the event (optional, used for reconnection)
  *   - retry: Reconnection time in milliseconds (optional)
  *
  * @param data
  *   the event payload
  * @param id
  *   optional unique identifier for this event
  * @param event
  *   optional event type name
  * @param retry
  *   optional reconnection time in milliseconds
  *
  * @see
  *   [[https://html.spec.whatwg.org/multipage/server-sent-events.html WHATWG Server-Sent Events]]
  */
final case class ServerSentEvent(
  data: String,
  id: Option[String] = None,
  event: Option[String] = None,
  retry: Option[Int] = None
) {

  /** Serializes this event to SSE text format.
    *
    * The format follows the WHATWG specification:
    *   - Each field on its own line: "field: value\n"
    *   - Multi-line data is split into multiple "data:" fields (trailing empty lines kept)
    *   - Event ends with blank line "\n"
    *   - Line endings are "\n" (not "\r\n")
    *
    * Example output:
    * {{{
    * event: update
    * data: First line
    * data: Second line
    * id: 42
    * retry: 5000
    *
    * }}}
    *
    * @return
    *   the SSE-formatted string
    */
  def toSSE: String = {
    val builder = new StringBuilder

    event.foreach { e =>
      builder.append("event: ").append(e).append('\n')
    }

    if data.isEmpty then {
      builder.append("data: \n")
    } else {
      val lines = data.split("\n", -1)
      lines.foreach { line =>
        builder.append("data: ").append(line).append('\n')
      }
    }

    id.foreach { i =>
      builder.append("id: ").append(i).append('\n')
    }

    retry.foreach { r =>
      builder.append("retry: ").append(r).append('\n')
    }

    builder.append('\n')

    builder.toString
  }

  /** Converts this event to a chunk for streaming.
    *
    * @param charset
    *   the character encoding to use (defaults to UTF-8)
    * @return
    *   a Chunk containing the SSE-formatted event
    */
  def toChunk(charset: Charset = Charset.UTF8): Chunk = {
    Chunk.fromString(toSSE, charset)
  }
}

object ServerSentEvent {

  private val DecodeReference = "WHATWG Encoding Standard UTF-8 decode"

  private def decodeError(reason: String): ParseError =
    ParseError("utf8", reason, DecodeReference)

  private def decodingError(e: java.nio.charset.CharacterCodingException): ParseError = e match {
    case _: java.nio.charset.MalformedInputException => decodeError("malformed UTF-8 input")
    case _: java.nio.charset.UnmappableCharacterException => decodeError("unmappable UTF-8 input")
    case _ => decodeError("malformed UTF-8 input")
  }

  private def hasUnpairedSurrogate(text: String): Boolean = {
    var i = 0
    var found = false
    while i < text.length && !found do {
      val ch = text.charAt(i)
      if Character.isHighSurrogate(ch) then {
        if i + 1 < text.length && Character.isLowSurrogate(text.charAt(i + 1)) then i += 2
        else found = true
      } else if Character.isLowSurrogate(ch) then found = true
      else i += 1
    }
    found
  }

  /** Parses SSE events from text stream.
    *
    * This is the whole-text reference parser. [[parseChunks]] drives the same state machine over a
    * [[ChunkStream]].
    *
    * The parser implements line and field processing per WHATWG HTML §9.2.6:
    *   - Lines end with CRLF, LF, or CR
    *   - A field line is "name: value"; the value starts after the colon, skipping one optional
    *     leading space; a non-empty line without a colon is a field name with an empty value
    *   - Comments start with ":" and are ignored
    *   - Blank lines dispatch an event only when at least one "data" field was present in the
    *     block; an explicit empty "data:" still dispatches an event with empty data
    *   - Multiple "data" fields are concatenated with \n
    *   - Unknown fields are ignored
    *   - An "id" value containing U+0000 NULL is ignored and parsing continues
    *   - "retry" is processed only when its value is non-empty ASCII digits 0-9; invalid values and
    *     overflow are ignored
    *   - One leading U+FEFF is stripped at the start of the stream per the WHATWG Encoding Standard
    *     UTF-8 decode
    *   - Pending event state at end of input is discarded without dispatching
    *
    * Errors constructed in this file carry the reference `WHATWG HTML §9.2.6` for SSE syntax and
    * `WHATWG Encoding Standard UTF-8 decode` for strict decoding.
    *
    * Decoding mode: `SseDecoding.Replace` (the default) leaves a `String` unchanged.
    * `SseDecoding.Strict` validates the text for well-formed UTF-16 scalar sequences because
    * `parse` receives a `String` rather than bytes; a lone high or low surrogate fails before any
    * event is returned. Byte-level malformed, unmappable, and incomplete-sequence checks apply to
    * [[parseChunks]] and [[parseStream]].
    *
    * Compatibility decision that differs from WHATWG EventSource: `data`, `event`, `id`, and
    * `retry` reset after each blank line instead of `id`/`retry` persisting for reconnection. The
    * reset applies to data-less blocks as well.
    *
    * @param text
    *   the SSE text to parse
    * @param decoding
    *   decoding mode; `Replace` (default) keeps the input text, `Strict` rejects unpaired UTF-16
    *   surrogates
    * @return
    *   a list of parsed events or a ParseError
    */
  def parse(
    text: String,
    decoding: SseDecoding = SseDecoding.Replace
  ): Eru[ParseError, List[ServerSentEvent]] = {
    if decoding == SseDecoding.Strict && hasUnpairedSurrogate(text) then
      Eru.fail(decodeError("unpaired UTF-16 surrogate in input"))
    else {
      val events = scala.collection.mutable.ListBuffer[ServerSentEvent]()
      val parser = new SseParser(event => { events += event; true })
      val result = parser.feed(text) match {
        case FeedResult.Continue => parser.finish()
        case other => other
      }
      result match {
        case FeedResult.Continue | FeedResult.Stop => Eru.succeed(events.toList)
        case FeedResult.Failed(error) => Eru.fail(error)
      }
    }
  }

  /** Creates a simple event with just data.
    *
    * @param text
    *   the event data
    * @return
    *   a ServerSentEvent with only data field set
    */
  def data(text: String): ServerSentEvent = {
    ServerSentEvent(data = text)
  }

  /** Creates a named event with data.
    *
    * @param name
    *   the event type name
    * @param data
    *   the event data
    * @return
    *   a ServerSentEvent with event and data fields set
    */
  def event(name: String, data: String): ServerSentEvent = {
    ServerSentEvent(data = data, event = Some(name))
  }

  /** Creates an SSE comment line (used for keep-alive).
    *
    * Comments are lines starting with ":" and are ignored by clients. They're commonly used as
    * heartbeat/keep-alive messages to prevent connection timeouts.
    *
    * @param text
    *   the comment text
    * @return
    *   the formatted comment line
    */
  def comment(text: String): String = {
    s":$text\n"
  }

  /** Converts a list of events to a ChunkStream for streaming.
    *
    * Each event is serialized to SSE format and emitted as a separate chunk. This is useful for
    * creating SSE response bodies.
    *
    * @param events
    *   the events to stream
    * @param charset
    *   the character encoding (defaults to UTF-8)
    * @return
    *   a ChunkStream of SSE-formatted events
    */
  def toChunkStream(events: List[ServerSentEvent], charset: Charset = Charset.UTF8): ChunkStream = {
    events match {
      case Nil => ChunkStream.empty
      case head :: tail =>
        val headChunk = head.toChunk(charset)
        val tailStream = toChunkStream(tail, charset)
        ChunkStream.fromChunks(headChunk) ++ tailStream
    }
  }

  /** Incrementally parses SSE events from a ChunkStream.
    *
    * Pulls one chunk at a time, decodes it incrementally with `charset`, and invokes `onEvent` as
    * soon as a blank line completes an event. Only the current incomplete line and event are
    * buffered; the stream is never materialized. Decoding preserves multi-byte characters split
    * across chunks. With `SseDecoding.Replace` (the default), malformed byte sequences are replaced
    * using the charset decoder replacement contract (the same outcome as [[Bytes.asString]]). With
    * `SseDecoding.Strict`, malformed or unmappable byte sequences and an incomplete multi-byte
    * sequence at end of input fail with a `ParseError` citing `WHATWG Encoding Standard UTF-8
    * decode`. On a strict decode failure the affected chunk's decoded text is discarded, so no
    * event from that chunk is delivered, while events delivered by earlier chunks remain delivered.
    *
    * Line endings CRLF, LF, and CR are supported, including a CRLF split across chunks. One leading
    * U+FEFF is stripped at stream start, including when it is split across chunks. Field, comment,
    * ID, retry, dispatch, and end-of-input behavior matches [[parse(text)]].
    *
    * `onEvent` returns `true` to continue and `false` to stop. On `false`, parsing stops
    * immediately, discards buffered partial line and event state, does not deliver later events
    * from the current chunk, does not pull another chunk, and returns success.
    *
    * Error channel: `ParseError | HttpError`. A `ChunkStream.pull` failure is returned unchanged as
    * its original `HttpError`; SSE syntax and strict decoding errors are `ParseError`. SSE syntax
    * errors cite `WHATWG HTML §9.2.6`; strict decode errors cite `WHATWG Encoding Standard UTF-8
    * decode`. Events delivered before a failure remain delivered.
    *
    * @param stream
    *   the chunk stream to parse
    * @param onEvent
    *   callback invoked for each completed event; return `true` to continue or `false` to stop
    * @param charset
    *   the character encoding (defaults to UTF-8)
    * @param decoding
    *   decoding mode; `Replace` (default) replaces malformed sequences, `Strict` reports them
    * @return
    *   an Eru effect that succeeds on normal completion or early stop, or fails with `ParseError`
    *   or the original `HttpError` from a pull failure
    */
  def parseChunks(
    stream: ChunkStream,
    onEvent: ServerSentEvent => Boolean,
    charset: Charset = Charset.UTF8,
    decoding: SseDecoding = SseDecoding.Replace
  ): Eru[ParseError | HttpError, Unit] = {
    val parser = new SseParser(onEvent)
    val decoder = new IncrementalDecoder(charset, decoding)

    def finish(result: FeedResult): Eru[ParseError | HttpError, Unit] = result match {
      case FeedResult.Continue | FeedResult.Stop => Eru.succeed(())
      case FeedResult.Failed(error) => Eru.fail(error)
    }

    def feed(
      text: String,
      onContinue: => Eru[ParseError | HttpError, Unit]
    ): Eru[ParseError | HttpError, Unit] = {
      parser.feed(text) match {
        case FeedResult.Continue => onContinue
        case other => finish(other)
      }
    }

    def loop(current: ChunkStream): Eru[ParseError | HttpError, Unit] = {
      current.pull.flatMap {
        case None =>
          decoder.finish() match {
            case Left(error) => Eru.fail(error)
            case Right(text) => feed(text, finish(parser.finish()))
          }
        case Some((chunk, rest)) =>
          decoder.decode(chunk.bytes.unsafeArray) match {
            case Left(error) => Eru.fail(error)
            case Right(text) => feed(text, loop(rest))
          }
      }
    }

    loop(stream)
  }

  /** Parses SSE events from a ChunkStream by materializing the whole stream.
    *
    * Compatibility API that consumes the entire stream with `toBytes` and delegates to [[parse]].
    * Retained for callers that need a list; use [[parseChunks]] for incremental parsing with
    * per-event delivery and early stop.
    *
    * Error channel: `ParseError | HttpError`. A `ChunkStream.pull` failure while materializing is
    * returned unchanged as its original `HttpError`; SSE syntax and strict decoding errors are
    * `ParseError`. `SseDecoding.Replace` (the default) decodes bytes with the charset replacement
    * contract. `SseDecoding.Strict` fails malformed, unmappable, or incomplete byte input with a
    * `ParseError` citing `WHATWG Encoding Standard UTF-8 decode` before returning events. One
    * leading U+FEFF BOM, including valid UTF-8 BOM bytes, is stripped by [[parse]].
    *
    * @param stream
    *   the chunk stream to parse
    * @param charset
    *   the character encoding (defaults to UTF-8)
    * @param decoding
    *   decoding mode; `Replace` (default) replaces malformed sequences, `Strict` reports them
    * @return
    *   an Eru effect producing the list of parsed events or failing with `ParseError` or the
    *   original `HttpError` from a pull failure
    */
  def parseStream(
    stream: ChunkStream,
    charset: Charset = Charset.UTF8,
    decoding: SseDecoding = SseDecoding.Replace
  ): Eru[ParseError | HttpError, List[ServerSentEvent]] = {
    stream.toBytes.flatMap { bytes =>
      decoding match {
        case SseDecoding.Replace =>
          parse(bytes.asString(charset), SseDecoding.Replace)
        case SseDecoding.Strict =>
          val decoder = new IncrementalDecoder(charset, SseDecoding.Strict)
          decoder.decode(bytes.unsafeArray) match {
            case Left(error) => Eru.fail(error)
            case Right(text) =>
              decoder.finish() match {
                case Left(error) => Eru.fail(error)
                case Right(tail) => parse(text + tail, SseDecoding.Strict)
              }
          }
      }
    }
  }

  /** Creates a ChunkStream from a comment (for keep-alive).
    *
    * @param text
    *   the comment text
    * @param charset
    *   the character encoding (defaults to UTF-8)
    * @return
    *   a ChunkStream containing the comment
    */
  def commentStream(text: String, charset: Charset = Charset.UTF8): ChunkStream = {
    ChunkStream.single(Chunk.fromString(comment(text), charset))
  }

  private enum FeedResult {
    case Continue
    case Stop
    case Failed(error: ParseError)
  }

  private final class SseParser(onEvent: ServerSentEvent => Boolean) {
    private val currentLine = new StringBuilder
    private val currentData = scala.collection.mutable.ListBuffer[String]()
    private var currentEvent: Option[String] = None
    private var currentId: Option[String] = None
    private var currentRetry: Option[Int] = None
    private var pendingCarriageReturn = false
    private var atStreamStart = true

    def feed(chars: CharSequence): FeedResult = {
      var i = 0
      var result = FeedResult.Continue
      if atStreamStart && chars.length > 0 then {
        atStreamStart = false
        if chars.charAt(0) == '\uFEFF' then i = 1
      }
      while i < chars.length && result == FeedResult.Continue do {
        val ch = chars.charAt(i)
        if pendingCarriageReturn then {
          pendingCarriageReturn = false
          if ch != '\n' then result = handleChar(ch)
        } else {
          result = handleChar(ch)
        }
        i += 1
      }
      result
    }

    def finish(): FeedResult = {
      pendingCarriageReturn = false
      currentLine.clear()
      currentData.clear()
      currentEvent = None
      currentId = None
      currentRetry = None
      FeedResult.Continue
    }

    private def handleChar(ch: Char): FeedResult = {
      if ch == '\r' then {
        val result = finishLine()
        pendingCarriageReturn = true
        result
      } else if ch == '\n' then finishLine()
      else {
        currentLine.append(ch)
        FeedResult.Continue
      }
    }

    private def finishLine(): FeedResult = {
      val line = currentLine.toString
      currentLine.clear()
      if line.isEmpty then dispatchEvent()
      else if line.startsWith(":") then FeedResult.Continue
      else {
        val colonIndex = line.indexOf(':')
        val (fieldName, fieldValue) =
          if colonIndex < 0 then (line, "")
          else {
            val valueStart = colonIndex + 1
            val value =
              if valueStart < line.length && line.charAt(valueStart) == ' ' then line.substring(valueStart + 1)
              else if valueStart < line.length then line.substring(valueStart)
              else ""
            (line.substring(0, colonIndex), value)
          }

        fieldName match {
          case "data" =>
            currentData += fieldValue
            FeedResult.Continue

          case "event" =>
            currentEvent = Some(fieldValue)
            FeedResult.Continue

          case "id" =>
            if !fieldValue.contains('\u0000') then currentId = Some(fieldValue)
            FeedResult.Continue

          case "retry" =>
            val allAsciiDigits = fieldValue.nonEmpty && fieldValue.forall(c => c >= '0' && c <= '9')
            if allAsciiDigits then {
              try currentRetry = Some(fieldValue.toInt)
              catch {
                case _: NumberFormatException => ()
              }
            }
            FeedResult.Continue

          case _ => FeedResult.Continue
        }
      }
    }

    private def dispatchEvent(): FeedResult = {
      val event =
        if currentData.nonEmpty then
          Some(
            ServerSentEvent(
              data = currentData.mkString("\n"),
              id = currentId,
              event = currentEvent,
              retry = currentRetry
            )
          )
        else None
      currentData.clear()
      currentEvent = None
      currentId = None
      currentRetry = None
      event match {
        case Some(value) => if onEvent(value) then FeedResult.Continue else FeedResult.Stop
        case None => FeedResult.Continue
      }
    }
  }

  private final class IncrementalDecoder(charset: Charset, decoding: SseDecoding) {
    private val errorAction =
      if decoding == SseDecoding.Strict then java.nio.charset.CodingErrorAction.REPORT
      else java.nio.charset.CodingErrorAction.REPLACE
    private val decoder = java.nio.charset.Charset
      .forName(charset.name)
      .newDecoder()
      .onMalformedInput(errorAction)
      .onUnmappableCharacter(errorAction)
    private var leftover = Array.emptyByteArray

    def decode(bytes: Array[Byte]): Either[ParseError, String] = {
      val input =
        if leftover.isEmpty then java.nio.ByteBuffer.wrap(bytes)
        else {
          val combined = java.nio.ByteBuffer.allocate(leftover.length + bytes.length)
          combined.put(leftover).put(bytes).flip()
          combined
        }
      val text = new StringBuilder
      try {
        decodeAvailable(input, endOfInput = false, text)
        val remaining = input.remaining()
        leftover =
          if remaining == 0 then Array.emptyByteArray
          else {
            val rest = new Array[Byte](remaining)
            input.get(rest)
            rest
          }
        Right(text.toString)
      } catch {
        case e: java.nio.charset.CharacterCodingException => Left(decodingError(e))
      }
    }

    def finish(): Either[ParseError, String] = {
      val hadLeftover = leftover.nonEmpty
      val input = java.nio.ByteBuffer.wrap(leftover)
      leftover = Array.emptyByteArray
      val text = new StringBuilder
      try {
        decodeAvailable(input, endOfInput = true, text)
        flush(text)
        Right(text.toString)
      } catch {
        case _: java.nio.charset.MalformedInputException if hadLeftover =>
          Left(decodeError("incomplete UTF-8 sequence at end of input"))
        case e: java.nio.charset.CharacterCodingException => Left(decodingError(e))
      }
    }

    private def decodeAvailable(input: java.nio.ByteBuffer, endOfInput: Boolean, text: StringBuilder): Unit = {
      val output = java.nio.CharBuffer.allocate(math.max(16, input.remaining() + 8))
      var done = false
      while !done do {
        val result = decoder.decode(input, output, endOfInput)
        output.flip()
        text.append(output)
        output.clear()
        if result.isUnderflow then done = true
        else if result.isOverflow then ()
        else {
          result.throwException()
          done = true
        }
      }
    }

    private def flush(text: StringBuilder): Unit = {
      val output = java.nio.CharBuffer.allocate(16)
      var done = false
      while !done do {
        val result = decoder.flush(output)
        output.flip()
        text.append(output)
        output.clear()
        if result.isUnderflow then done = true
        else if result.isOverflow then ()
        else {
          result.throwException()
          done = true
        }
      }
    }
  }
}
