# eru-http API reference

The public surface of @VERSION@. Types marked opaque have validating constructors; there is no public unvalidated constructor. All I/O returns `Eru[E, A]`.

## Core (`org.ardaproject.eru.http`)

### Request model

| Type | Description |
|------|-------------|
| `Method` | Opaque HTTP method. `Method.GET`, `POST`, `PUT`, `DELETE`, `HEAD`, `OPTIONS`, `TRACE`, `CONNECT`, `PATCH`, `QUERY`; `Method.parse(String)` validates per RFC 9110 token rules. Extensions: `isSafe`, `isIdempotent`, `isCacheable`, `allowsRequestBody`. QUERY (RFC 10008) is safe, idempotent, and cacheable, and allows a body. |
| `Uri` | Opaque RFC 3986 URI. `Uri.parse(String)` returns `Eru[Uri.InvalidUri, Uri]`; `Uri.parseEither(String)` returns `Either[Uri.InvalidUri, Uri]` synchronously with no `Eru` runtime or effect execution. Both use the same parser and validation scope and return the same values, error messages, and RFC tags. Parsing validates the scheme, authority, IPv6 literal brackets, port range, and RFC 3986 path/query/fragment characters and percent-encoding; raw control characters (0x00-0x1F, 0x7F) are accepted in the path as the documented exception and rejected in the query and fragment. Accessors: `scheme`, `host`, `port`, `path`, `query`, `fragment`. Builders: `withScheme`, `withHost`, `withPath`, and `/` validate with the shared rules and return `Eru[Uri.InvalidUri, Uri]`; `withQueryParam` percent-encodes keys and values code-point-safely; `withPort` returns `Uri`; `withQuery`, `Uri.apply`, `Uri.http`, and `Uri.https` are relaxed raw constructors that do not run parser validation. `resolve(String)` resolves a relative reference per RFC 3986 Section 5.2. |
| `Request[+A]` | Method, URI, headers, body, version. `Request.get`, `post`, `put`, `delete`, `query`; header builders `withContentType`, `withAuthorization`, `withBearerToken`, `addHeader`, `setHeader`; `validate` per RFC 9110 and RFC 10008 (QUERY requires `Content-Type`). |
| `Response[+A]` | Status, headers, body, version. Factories: `ok`, `created`, `noContent`, `movedPermanently`, `badRequest`, `unauthorized`, `methodNotAllowed`, `internalServerError`, `sse`. Builders: `withContentType`, `withLocation`, `withCacheControl`, `withETag`, `withSSE`. Checks: `isSuccess`, `isClientError`, `isServerError`, `isError`. `validate` per RFC 9110. |
| `HttpVersion` | `HTTP_1_0`, `HTTP_1_1`, `HTTP_2_0`, `HTTP_3_0`. |
| `StatusCode` | Opaque 100–599. Named constants for the common codes; `apply(Int)` validates. Extensions: `statusClass`, `isInformational`/`isSuccessful`/`isRedirection`/`isClientError`/`isServerError`/`isError`, `isRetryable`, `isCacheable`, `allowsResponseBody`, `requiredHeaders`, `reasonPhrase`. |
| `StatusClass` | `Informational`, `Successful`, `Redirection`, `ClientError`, `ServerError`. |

### Headers

| Type | Description |
|------|-------------|
| `Headers` | Case-insensitive header collection with validation. `Headers.empty`, `apply(pairs*)`, `add`, `set`, `remove`, `contains`, `get`, `getFirst`, `++`, `toList`, `foreach`. Typed accessors: `contentType`, `accept`, `contentTypeRaw`. |
| `HeaderName` / `HeaderValue` | Opaque validated header names and values. CR/LF is rejected at construction. |
| `HeaderNames` | String constants for standard header names. |

### Bodies

| Type | Description |
|------|-------------|
| `Body` | Sealed: `Empty`, `Text`, `Binary`, `Stream`, `StreamWithTrailers`. Factories: `Body.text`, `Body.binary`, `Body.stream`, `Body.streamWithTrailers`, `Body.fromChunks`. `Body.StreamWithTrailers(chunks, contentLength, mediaType, trailers)` carries an `Eru[HttpError, List[(String, String)]]` trailer producer evaluated when the body completes; `isEmpty` is false. HTTP/1.1 emits chunked trailers and HTTP/2 emits a trailing HEADERS block with END_STREAM; both require `contentLength = None`. |
| `TrailerLimits` / `Trailers` | Shared trailer validation. `TrailerLimits(maxFields = 64, maxBytes = 8 * 1024)` with `TrailerLimits.default`; `maxBytes` sums UTF-8 name bytes, trimmed UTF-8 value bytes, and 32 bytes per field. `Trailers.validate(fields, limits): Either[Trailers.Violation, List[(String, String)]]` validates names and values through `HeaderName`/`HeaderValue`, rejects pseudo-headers, too many fields, oversized sections, and fields forbidden by RFC 9110 Section 6.5.1 plus connection-specific fields (framing, routing, authentication, request modifiers, response controls, content format fields), and returns valid fields in input order with trimmed values. The same validator and limits apply to HTTP/1.1 trailers, HTTP/2 server response trailers, incoming HTTP/2 request trailers, and HTTP/2 client response trailers. No `HttpServerConfig` or `HttpClientConfig` knob exists; defaults live on `TrailerLimits`. |
| `Chunk` | Immutable byte chunk. `Chunk.fromString`, `fromBytes`. |
| `ChunkStream` | Lazy chunk stream with backpressure. `fromString`, `fromBytes`, `fromChunks`, `fromIterator`, `eval`, `single`, `++`, `map`, `filter`, `take`, `drop`, `fold`, `toBytes`, `pull`, `fail`; terminal cases `Empty` and `Fail`. `pull` returns `Eru[HttpError, Option[(Chunk, ChunkStream)]]`; see "Chunk stream error contract" below. |
| `BodyEncoder[A]` / `BodyDecoder[A]` | Typeclasses with givens for `String`, `Bytes`, `Unit`, `Body`. |
| `Charset` / `Bytes` | Opaque charset and immutable byte arrays. |
| `ContentEncoding` | `Gzip`, `Deflate`, `Brotli`, `Identity`, `Compress`, `Custom`. |

### Chunk stream error contract

`ChunkStream.pull` returns `Eru.succeed(Some((chunk, rest)))` for each next chunk, `Eru.succeed(None)` at the clean end of the framed body, and `Eru.fail(httpError)` on failure. `Body.Stream.toBytes`/`asString` and `ChunkStream.fold`/`toBytes` propagate that same typed failure unchanged. A stream is consumed linearly: each successful pull returns the continuation `rest`, and callers stop at `None` or failure. A failed pull terminates that stream, and callers must not continue consuming it. `ChunkStream.Empty.pull` returns `None` repeatedly, and `ChunkStream.Fail(error).pull` returns the same failure on repeated calls. A parser-produced chunk stream caches its terminal failure per stream step, so after a failed pull, pulling that same stream value again returns the same `HttpError` without reading more bytes or producing a different error. Previously pulled chunk steps and repeated pulls after a successful chunk are not cached; the linear continuation is the contract.

Fixed-length streams produced by `ResponseReader.parseResponseStreaming` / `HttpParser.parseResponseWithReaderStreaming` and delivered by `withStreamingResponse` follow the same linear contract: `None` arrives only after exactly the declared `Content-Length` bytes, each pull allocates at most a bounded chunk of currently available bytes, a truncated body fails with `HttpError.NetworkError`, a pull timeout fails with `HttpError.TimeoutError`, and earlier delivered chunks remain delivered. A declared length above `maxBodySize` fails with `HttpError.PayloadTooLarge` before any body read or allocation. The stream never reads past the declared length, so bytes for a following response remain buffered.

Errors are observed only when the stream is pulled. A consumer that stops at a chunk or leaves an untouched `Body.Stream` never observes a later framing, cap, or timeout failure and must discard the connection or message boundary instead of reusing it. On the HTTP/1.1 server, a handler that returns without consuming a chunked request body to clean `None`, or whose request body stream fails, forces `Connection: close` and ends the keep-alive loop; a rate-limited 429 response to a chunked request with an unread body closes the same way. On the HTTP/2 server, an unconsumed or failed request body stream is cleaned up per stream with connection credit return and, after an early response with the request side still open, one `RST_STREAM(NO_ERROR)`; see the HTTP/2 server request streaming rules below. On the client scoped API, abandoning or failing a response stream removes the connection.

| Condition | `ChunkStream.pull` / `Body.Stream` error | Client scoped `withStreamingResponse` observation |
|---|---|---|
| Clean end after the terminating chunk and trailers, or after exactly the declared fixed `Content-Length` bytes | `None` (bodyless, HEAD, 204, 304, and `Content-Length: 0` responses arrive as `Body.Empty` before any pull) | Stream ends with `None`; keep-alive reuse only after clean completion |
| Cumulative request/response chunked cap exceeded (`maxRequestSize` / `maxBodySize`) | `HttpError.PayloadTooLarge(total, max)` at the pull that would cross the cap; earlier chunks remain delivered | Mapped to `HttpError.NetworkError` whose message contains `maxResponseBytes=<limit>`; connection removed |
| Fixed declared `Content-Length` over `maxBodySize` | `HttpError.PayloadTooLarge(declared, max)` before any body read or allocation | Mapped to `HttpError.NetworkError` whose message contains `maxResponseBytes=<limit>` before `use` runs; connection removed |
| Chunk-size line, payload, trailer, or fixed stream pull read timeout | `HttpError.TimeoutError` with the parser timeout message | `HttpError.TimeoutError`; connection removed |
| Malformed chunk framing: invalid chunk size, bare-LF line ending, malformed trailer line, forbidden trailer field, trailer flood or oversized trailer section | `HttpError.InvalidRequest` with the parser message and RFC; trailer validation uses `Trailers.validate` with `TrailerLimits.default` (64 fields, 8 KiB total sized bytes) | `HttpError.InvalidRequest`; connection removed |
| Truncated body or transport failure: EOF while reading a chunk-size line, chunk payload, trailer, or fixed body before the declared length, or socket/IO error | `HttpError.NetworkError` with the parser message and cause | `HttpError.NetworkError`; connection removed |
| Decompression failure or decompressed cap in the scoped client | Codings are collected from every `Content-Encoding` field value in received order, split on commas, and decoded in reverse applied order with `Identity` as a no-op; each decode stage is bounded by `maxDecompressedBytes` (per stage; aggregate output is bounded by `maxContentEncodingStages` × `maxDecompressedBytes`), and core `Compression.decompressChunks` exposes `CompressionError` on its own pull API | Mapped to `HttpError.NetworkError` containing `Decompression failed (maxDecompressedBytes=<limit>)`; raw `maxResponseBytes` cap during decompression keeps the `maxResponseBytes` shape; connection removed |
| `Content-Encoding` list longer than `maxContentEncodingStages` with `automaticDecompression = true` | Combined list is parsed from every field value in received order, including `Identity` and unsupported entries, before decode-order filtering | `HttpError.ProtocolError` naming the actual count and `maxContentEncodingStages=<limit>` with `RFC 9110 Section 8.4` before `use` and before body pull or decompressor creation; connection removed. Lists within the cap keep the unsupported-coding and malformed-list behavior; with `automaticDecompression = false` the cap is not enforced and headers/body pass through unchanged |
| Unsupported content coding with `automaticDecompression = true` | Core `Compression.decompressChunks` fails in its constructor for `Compress`, `Custom`, and runtime-unavailable `Brotli` | `HttpError.UnsupportedContentEncoding(coding)` naming the coding and `RFC 9110 Section 8.4` before `use`; connection removed. With `automaticDecompression = false`, the body and headers pass through unchanged |

The parser keeps the existing server status mapping: handler-propagated `PayloadTooLarge` answers 413, `InvalidRequest` and `BodyDecodeError` answer 400, and `TimeoutError` answers 408 where that mapping applies. The server connection-close rule for unconsumed or failed request streams changes only `Connection: close` and keep-alive reuse, not response status or body.

### Compression

`Compression` provides whole-buffer `compress`/`decompress`, whole-stream compatibility methods
`compressStream`/`decompressStream`, and incremental pull-driven `compressChunks`/`decompressChunks`.

| Type / method | Description |
|------|-------------|
| `ChunkDecompressor` / `ChunkCompressor` | Pull-driven codecs over a `ChunkStream` returned by `decompressChunks` / `compressChunks`. `pull` returns `Eru[CompressionError, Option[Chunk]]` and `close()` releases codec resources. Each instance is not thread-safe: callers serialize pulls, and no background threads are used. |
| `Compression.decompressChunks(stream, encoding)` / `decompressChunks(stream, encoding, maxBytes)` | Opens an incremental decompressor; the two-argument overload uses `DefaultMaxBytes` (64 MiB). For gzip, deflate, and brotli, each `pull` returns a non-empty chunk of at most 8192 bytes or `None` once at clean completion; later pulls return `None`. Total delivered bytes never exceed `maxBytes`, and a pull that would cross the cap fails with the existing `"<encoding> output exceeds the <limit>-byte limit"` error and hint. Output of exactly `maxBytes` is delivered in full followed by `None`. Negative `maxBytes` fails in the constructor before any source pull; `0` accepts zero-byte output. |
| `Compression.compressChunks(stream, encoding)` | Opens an incremental compressor. Each `pull` returns one non-empty compressed chunk of at most 8192 bytes; gzip, deflate, and brotli flush incrementally so output is available before the source ends, then finish the stream at source end and return `None` on the following pull. A large source chunk is consumed in bounded slices across pulls. Compression has no output cap. |

Both chunk APIs support `Gzip`, `Deflate`, `Brotli`, and `Identity`. `Compress` and custom encodings fail
in the constructor effect with `Unsupported compression/decompression encoding: <value>` before any
source pull. Brotli when unavailable fails in the constructor effect with the existing "not available
on this platform" message and `"Native library failed to load"` hint before any source pull.

For gzip, deflate, and brotli, `decompressChunks` verifies gzip RFC 1952 CRC32 and ISIZE, decodes
concatenated gzip members in order, and rejects trailing bytes after the final valid stream with a
`CompressionError` naming the encoding. Truncated or corrupt input fails naming the encoding, and empty
compressed input fails. This trailing-byte policy is stricter than the whole-body `decompress` helpers,
which keep their current behavior. `ChunkStream.pull` failures map to a `CompressionError` containing
the encoding and source error message. After a codec or source failure, later pulls fail with the same
error without pulling the source; `pull` after `close()` fails without pulling the source. Resources
are released on clean completion, on failure, and by idempotent `close()`.

`Identity` is a pass-through for both chunk APIs: chunks are returned unchanged, including empty source
chunks, and a non-negative `maxBytes` is ignored for decompression, matching
`decompress(bytes, Identity, maxBytes)`. This is the exception to the non-empty and output-bound rules
for the non-identity codecs.

`compressStream` and `decompressStream` remain available as materializing compatibility APIs that
collect the stream with `toBytes` before compression or decompression; new streaming callers use
`compressChunks`/`decompressChunks`.

### Response parsing

| Type | Description |
|------|-------------|
| `ResponseReader` | Public bounded response reader over a `ReadableByteChannel`. `ResponseReader(channel, bufferSize, maxLineLength, seedBytes)`; `parseResponse(maxBodySize, requestMethod)`; additive `parseResponseStreaming(maxBodySize, requestMethod)` for live fixed `Content-Length` bodies; `readTimeoutMillis` (per-read socket-level deadline in milliseconds, `0` disables it); `reset()`; `hasBufferedData`. Bounds the body in bytes (`Content-Length` rejected before reading, chunked cumulative cap enforced per pull), returns `Body.Stream` for chunked bodies and for non-zero fixed bodies through `parseResponseStreaming`, and maps timeout expiry to `HttpError.TimeoutError`. Parsing is raw: `Response.validate` is not called by `ResponseReader` or `HttpParser`; client-side validation runs at the `NativeHttpClient` boundary. `HttpParser.parseResponse(SocketChannel)`, `parseResponseWithReader`, and the additive `parseResponseWithReaderStreaming` remain available; `parseResponse` and `parseResponseWithReader` keep the materializing fixed-body default. |

```scala mdoc:silent
import java.nio.channels.SocketChannel
import org.ardaproject.eru._
import org.ardaproject.eru.http._

def readTwoResponses(channel: SocketChannel): Eru[HttpError, (String, String)] = {
  val reader = ResponseReader(channel)
  reader.readTimeoutMillis = 5000 // per-read deadline in ms; 0 disables it

  def nextText: Eru[HttpError, String] =
    reader
      .parseResponse(maxBodySize = 1024 * 1024, requestMethod = Some(Method.GET))
      .flatMap { response =>
        response.body match {
          case Body.Stream(chunks, _, _) =>
            chunks.flatMap(_.toBytes).map(_.asString(Charset.UTF8))
          case Body.StreamWithTrailers(chunks, _, _, _) =>
            chunks.flatMap(_.toBytes).map(_.asString(Charset.UTF8))
          case body: Body.Binary => Eru.succeed(body.asString(Charset.UTF8))
          case Body.Text(value, _, _) => Eru.succeed(value)
          case Body.Empty => Eru.succeed("")
        }
      }

  for {
    first <- nextText
    _ = reader.reset() // preserves unread bytes of the next response
    second <- nextText
  } yield (first, second)
}
```

`maxBodySize` bounds the body in bytes: a body of exactly `maxBodySize` is accepted and
`maxBodySize + 1` fails with `HttpError.PayloadTooLarge`. A `Content-Length` over the cap fails
before the body is read or allocated; a chunked body is returned as `Body.Stream` and its
cumulative cap is checked on each `ChunkStream.pull`. `parseResponseStreaming` is the additive
opt-in for fixed bodies: a non-zero `Content-Length` within the cap returns `Body.Stream` with
`contentLength = Some(declared)` and `mediaType = None` after the headers without reading the body
during parse. Each pull returns at most a bounded chunk of available bytes, the stream returns
`None` only after exactly the declared bytes, truncation fails with `HttpError.NetworkError`, a
pull timeout fails with `HttpError.TimeoutError`, terminal failures are cached per stream step, and
the stream never reads past the declared length. `parseResponse` still materializes fixed bodies as
`Body.Binary`.

`readTimeoutMillis` applies to every read through the handle: the status line, headers, a
materialized fixed body, and each later `Body.Stream.pull` read (chunk-size line, chunk payload,
trailers, or a fixed streaming pull). Expiry surfaces as `HttpError.TimeoutError`. The timeout stays
set after parsing returns, and changing `readTimeoutMillis` between pulls updates the live stream
deadline. Timeout enforcement uses socket-level timeouts for `SocketChannel` and
`SSLSocketChannel`; an arbitrary blocking `ReadableByteChannel` read cannot be interrupted.

`ResponseReader` does not close the channel. A timeout leaves the channel open, but the consumed
partial message is not at a message boundary, so callers must close or discard the connection and
must not call `reset()` or reuse the reader after a timeout. Call `reset()` only between complete
responses, after a materialized fixed body is fully read, a fixed streaming body is consumed to
clean `None`, or a chunked `Body.Stream` is fully consumed through its terminating chunk and
trailers. `reset()` preserves unread bytes of the next response, clears line state, and leaves
`readTimeoutMillis` unchanged; `hasBufferedData` reports whether unread bytes are buffered.

### Request parsing

`HttpParser.parseRequest(reader: BufferedSocketReader, maxBodySize: Int = Int.MaxValue, onHeaders: Headers => Eru[HttpError, Unit] = _ => Eru.unit, onRequestLine: Method => Eru[HttpError, Unit] = _ => Eru.unit)` parses one HTTP/1.1 request from a `BufferedSocketReader`. `maxBodySize` bounds the body in bytes; a `Content-Length` above the cap fails with `HttpError.PayloadTooLarge` before any body buffer is allocated. `onHeaders` runs after the request line and headers are parsed and framing headers are validated, before the body is read; the server uses it to emit `100 Continue`. `onRequestLine` is additive and defaults to a no-op, so existing call sites remain source compatible. It runs as soon as the request line is parsed and validated, before headers are read; `NativeHttpServer` uses it to remember the parsed method so an error response to an HTTP/1.1 HEAD request is headers-only. A failure from `onRequestLine` fails the parse with its `HttpError`. `parseRequest(socket: SocketChannel)` remains unchanged and delegates to the `BufferedSocketReader` overload with the defaults.

### Server-sent events

`ServerSentEvent.parseChunks(stream, onEvent, charset, decoding, limits)` reads a `ChunkStream`
incrementally. It pulls one chunk per step, decodes bytes with `charset` across chunk boundaries
using `decoding` (`SseDecoding.Replace` by default, or `SseDecoding.Strict`), and invokes `onEvent`
as soon as a blank line completes an event. Returning `false` stops immediately: later events in
the current chunk are not delivered and no further chunk is pulled. Returning `true` continues to
the end of the stream. The error channel is `ParseError | HttpError`: a `ChunkStream.pull` failure
is returned unchanged as its original `HttpError`, while SSE syntax, size-limit, and strict
decoding errors are `ParseError`.

`SseParserLimits(maxLineLength, maxEventSize)` bounds the parser buffers, with defaults
`SseParserLimits.default` (`maxLineLength = 64 * 1024`, `maxEventSize = 256 * 1024`). Both limits
count decoded characters (UTF-16 code units, matching `String`). `maxLineLength` bounds the current
line excluding its CR/LF terminator; a line of exactly `maxLineLength` characters succeeds and the
next non-terminator character fails before appending. `maxEventSize` bounds the pending event data:
the sum of `data` field value lengths plus one `\n` separator between consecutive `data` fields
(the eventual `data` string length); exactly `maxEventSize` succeeds and a `data` value that would
exceed it fails before appending. Event state resets after dispatch so events are bounded
independently, and `event`, `id`, and `retry` values are bounded only by `maxLineLength`. The
`limits` parameter is a trailing defaulted parameter on `parse`, `parseChunks`, and `parseStream`,
not an `HttpClientConfig` field. Construction rejects zero or negative limits with
`IllegalArgumentException`. A limit failure returns `ParseError("limits", reason, "WHATWG HTML
§9.2.6")` with `reason` naming `maxLineLength=<limit>` or `maxEventSize=<limit>`, in both `Replace`
and `Strict` modes. On a limit failure the parser stops feeding at that character, delivers no
event after the violation, keeps events delivered before it, discards parser state, and pulls no
further chunk; `parse` and `parseStream` return the `ParseError`, while an earlier `ChunkStream.pull`
`HttpError` in `parseStream` is still returned unchanged.

```scala mdoc:silent
import org.ardaproject.eru._
import org.ardaproject.eru.http._

def collectSse(
  stream: ChunkStream,
  charset: Charset = Charset.UTF8
): Eru[ParseError | HttpError, List[ServerSentEvent]] = {
  var events = List.empty[ServerSentEvent]
  ServerSentEvent
    .parseChunks(
      stream,
      event => {
        events = events :+ event
        event.event != Some("disconnect")
      },
      charset
    )
    .map(_ => events)
}
```

The parser accepts WHATWG CRLF, LF, and CR line endings, including a CRLF split across two chunks,
and preserves multi-byte characters split across chunks. Line and field processing follows WHATWG
HTML §9.2.6: a `name: value` field skips one optional leading space after the colon; a non-empty
line without a colon is a field name with the empty value; lines starting with `:` are comments and
are ignored; multiple `data` fields are joined with `\n`; unknown fields are ignored; an `id` value
containing U+0000 NULL is ignored while parsing continues; `retry` is processed only when its value
is non-empty ASCII digits, with invalid values and overflow ignored. A blank line dispatches an
event only when at least one `data` field was present in the block, so a `retry`-only, `event`-only,
or `id`-only block dispatches nothing, while an explicit empty `data:` dispatches an event with
empty data. One leading U+FEFF is stripped at stream start, including when split across chunks, and
pending event state at end of input is discarded without dispatching. `SseDecoding.Replace` (the
default) decodes malformed byte sequences with the charset replacement contract, matching
`Bytes.asString`. `SseDecoding.Strict` reports malformed or unmappable byte sequences and an
incomplete multi-byte sequence at end of input as a `ParseError` citing `WHATWG Encoding Standard
UTF-8 decode`; the affected chunk's text is discarded before any event from that chunk is
delivered, and events already delivered from earlier chunks remain delivered. `parse` with `Strict`
rejects unpaired UTF-16 surrogates. SSE syntax errors are `ParseError` values citing `WHATWG HTML
§9.2.6`. A `ChunkStream.pull` failure is returned unchanged as its original `HttpError` after any
events already delivered. The only remaining declared divergence from WHATWG EventSource is that
`data`, `event`, `id`, and `retry` reset after each blank line instead of `id`/`retry` persisting
across blocks. `parseStream(stream, charset, decoding, limits)` remains available as the whole-stream
compatibility API that materializes chunks before parsing and uses the same `ParseError | HttpError`
channel.

### Semantics (RFC 9110, 9111, 6265)

| Type | Description |
|------|-------------|
| `MediaType` | Parsed MIME type with parameters. Constants: `applicationJson`, `textPlain`, `textHtml`, `textEventStream`, `multipartFormData`, and shortcuts `json`, `xml`, `html`, `text`, `binary`. |
| `CacheControl` / `CacheDirective` | RFC 9111 directives with parse/serialize round-trips. |
| `AcceptQuery` / `QueryMediaRange` | The `Accept-Query` response field (RFC 10008 Section 3): a validated Structured Fields List (RFC 9651) of query media ranges. `parse`, `value`, `fromMediaTypes`, `accepts`; emitted with `Response.withAcceptQuery`. |
| `ETag` | Opaque strong/weak entity tag. `ETag.of(value, weak)` validates the opaque-tag; `parse`, `parseMultiple`, `fromContent`, `fromContentWeak`, `fromBytes`; extensions `value`, `weak`, `headerValue`, `matches`, `matchesAny`. |
| `HttpDate` | RFC 9110 date parsing and formatting. |
| `Cookie` / `SameSite` | Opaque RFC 6265 cookie. `Cookie.of` validates every field; `parseSetCookie` and `parseCookie` are the wire parsers; extensions `name`, `value`, `domain`, `path`, `expires`, `maxAge`, `secure`, `httpOnly`, `sameSite`, `toSetCookieHeader`, `toCookieHeader`; validated `withName`, `withValue`, `withDomain`, `withPath`; total `withExpires`, `withMaxAge`, `withSecure`, `withHttpOnly`, `withSameSite`. |
| `Multipart` / `Part` | RFC 7578 form data. `Part.formField`, `Part.file`, `Part.fileFromBytes`; `Multipart.formData`, `toBody`, `contentType`. |
| `ServerSentEvent` | Event construction (`data`, `event`, `comment`), `parse`, `parseChunks`, `parseStream`, `toSSE`, `toChunkStream`, `commentStream`, `SseDecoding` (`Replace`, `Strict`), and `SseParserLimits`. `parseChunks(stream, onEvent, charset, decoding, limits)` incrementally pulls one chunk at a time and invokes `onEvent` on each completed event; returning `false` stops immediately without pulling another chunk. Supports split frames and split multi-byte sequences, CRLF/LF/CR endings including split CRLF, WHATWG HTML §9.2.6 line and field rules (colonless fields, `id` NUL ignored, ASCII-digit-only `retry`, leading U+FEFF stripped, pending state discarded at EOF, dispatch only when the block contains at least one `data` field), and `Replace` or `Strict` decoding per `SseDecoding`. `SseParserLimits` bounds buffered characters: `maxLineLength` defaults to 64 KiB characters (excluding CR/LF) and `maxEventSize` defaults to 256 KiB characters (pending `data` length including `\n` separators), both positive and counted in decoded UTF-16 code units; a violation fails before appending with `ParseError("limits", reason, "WHATWG HTML §9.2.6")` naming the limit and configured value, clears parser state, delivers no later event, and pulls no further chunk in `parseChunks`. The error channel is `ParseError | HttpError`: pull failures are returned unchanged as their original `HttpError`, and syntax, limit, or strict decode errors are `ParseError` citing `WHATWG HTML §9.2.6` or `WHATWG Encoding Standard UTF-8 decode`. Per-block reset of `data`, `event`, `id`, and `retry` is the only declared divergence from WHATWG EventSource. `parseStream` remains the whole-stream compatibility API. |
| `SseParserLimits` | `maxLineLength` (default `64 * 1024`) and `maxEventSize` (default `256 * 1024`) characters for the SSE parser; `SseParserLimits.default` returns the defaults. Both values must be positive (zero or negative throws `IllegalArgumentException`). Passed as the trailing defaulted `limits` parameter of `ServerSentEvent.parse`, `parseChunks`, and `parseStream`; not an `HttpClientConfig` field. |
| `TlsConfig` / `TlsVersion` | TLS settings: `default`, `insecure`, `tls13Only`, `disabled`; versions `TLSv1_2`, `TLSv1_3`. |
| `Port` | Opaque 1–65535. `Port.HTTP`, `HTTPS`; `apply(Int)` validates. |
| `HttpError` | The shared error enum: `InvalidRequest`, `InvalidResponse`, `InvalidUri`, `InvalidMethod`, `InvalidStatusCode`, `InvalidMediaType`, `InvalidCookie`, `BodyEncodeError`, `BodyDecodeError`, `NetworkError`, `TimeoutError`, `ConnectionError`, `ProtocolError`, `PayloadTooLarge`, `UnsupportedContentEncoding(coding: String)`. |

## Client (`org.ardaproject.eru.http.client`)

| Type | Description |
|------|-------------|
| `HttpClient` | The client. `create`, `scoped`; `send[A](Request[A])` returns `Response[Bytes]`, `execute[A, B](Request[A])` returns a decoded `Response[B]`, `withStreamingResponse[A, B, E](Request[A])(Response[Body] => Eru[E, B]): Eru[HttpError | E, B]` exposes the final response headers and a live body inside a connection-owning scope (HTTP/1.1 chunked or fixed-length stream, or HTTP/2 pull-driven stream); `queryFormats(uri)` probes a resource's `Accept-Query` field via OPTIONS; `shutdown`; `withRequestInterceptor`, `withResponseInterceptor`. Redirect handling per RFC 9110 Section 15.4 and RFC 10008 Section 2.5: a 303 converts any method other than GET or HEAD to a bodyless GET, removes the request body and content headers (`Content-Length`, `Content-Type`, `Content-Encoding`, `Transfer-Encoding`, and content metadata fields), and preserves other headers subject to the credential policy; a 303 after GET or HEAD keeps that method without a body; 301, 302, 307, and 308 repeat the method, body, and headers. A 303 on QUERY also switches to GET without its query content, and other statuses repeat the QUERY with its content. Cross-origin redirects strip `Authorization`, `Proxy-Authorization`, and an explicit `Cookie` and regenerate `Host` from the new target URI; same-origin redirects keep credentials. Redirects to non-HTTP schemes and from `https` to `http` are refused. Parsed HTTP/1.1 and HTTP/2 responses are validated with `Response.validate`; an invalid response fails with `HttpError.InvalidResponse` and the connection is removed. |
| `HttpClientConfig` | Timeouts, pool limits, redirect policy, HTTP/2 switch, default User-Agent, cookie jar, compression, TLS, and the response caps. `connectTimeout` (default 30 seconds; must be positive and finite, so zero, negative, or infinite values throw `IllegalArgumentException` at construction) bounds TCP connect and the TLS handshake; `maxContentEncodingStages` (default 4, positive; zero or negative throws `IllegalArgumentException`) caps the combined `Content-Encoding` list when `automaticDecompression = true`; builder `withMaxContentEncodingStages`; `maxDecompressedBytes` bounds each decoding stage (aggregate decompressed output is bounded by `maxContentEncodingStages` × `maxDecompressedBytes`); `maxResponseBytes` bounds raw bytes. Presets: `default`, `lowLatency`, `highThroughput`. |
| `Interceptor` | Request and response interceptors: `addHeader`, `addHeaders`, `bearerAuth`, `basicAuth`, `userAgent`, `logRequest`, `logResponse`, `logging`, `when`. |
| `CookieJar` | RFC 6265 cookie storage. `inMemory`; `add`, `getCookies`, `remove`, `clear`. |
| `WebSocketClient` / `WebSocketConnection` | RFC 6455 client. `create`, `scoped`; `connect`, `sendText`, `sendBinary`, `sendPing`, `receive`, `close`, `isOpen`, `subprotocol`. |
| `WebSocketClientConfig` | Connect and handshake timeouts, message and frame size limits, TLS, requested subprotocols. `connectTimeout` and `handshakeTimeout` default to 30 seconds each and must be positive finite durations; zero, negative, and non-finite values throw `IllegalArgumentException` at construction. |

### Scoped streaming responses

`HttpClient.withStreamingResponse[A, B, E](request: Request[A])(use: Response[Body] => Eru[E, B]): Eru[HttpError | E, B]` owns the connection and any active decompressor until the callback and cleanup finish. The trait default delegates to `send` and calls `use` with `Body.Binary(response.body)`, so external `HttpClient` implementations keep source compatibility; `NativeHttpClient` overrides it with live HTTP/1.1 and HTTPS HTTP/2 (ALPN `h2`) paths. A typed callback failure `E` surfaces unchanged in `HttpError | E` and removes the connection; a clean callback success after consuming the stream keeps the reuse rules below, and an unconsumed success removes the connection.

Both live paths prepare requests like `send`: standard headers, validation mapped to `HttpError.InvalidRequest`, body encoding mapped to `HttpError.BodyEncodeError`, and request interceptors in FIFO order. Validation and encoding failures occur before any connection acquire and before `use` runs. In-memory `Body.Empty`, `Body.Text`, and `Body.Binary` request bodies are supported on both paths. A `Body.StreamWithTrailers` request body is rejected with `HttpError.InvalidRequest` before connection acquisition and sending on both HTTP/1.1 and HTTP/2. HTTP/1.1 uses the existing framing and request-streaming behavior is unchanged. HTTP/2 request `Body.Stream` bodies remain rejected with `HttpError.InvalidRequest` before `use`, and the acquired connection is removed.

For a chunked or fixed `Content-Length` HTTP/1.1 response, the streaming parser method returns after the status line and headers, and `use` receives `Response[Body]` with a live `Body.Stream` before body bytes are pulled. Pulling a chunked stream decodes chunked frames incrementally and follows the typed error contract above; a chunked trailer section is validated with `Trailers.validate` under `TrailerLimits.default` (64 fields, 8 KiB total sized bytes, forbidden fields rejected) and discarded. Pulling a fixed stream reads bounded chunks of available bytes, carries `contentLength = Some(declared)` and `mediaType = None`, ends with `None` only after exactly the declared bytes, fails truncation with `HttpError.NetworkError`, fails a pull timeout with `HttpError.TimeoutError`, caches the terminal failure per stream step, and never reads past the declared length. HEAD, 204, 304, and `Content-Length: 0` responses arrive as `Body.Empty`. Status, headers, and version are the final hop's values.

For an HTTP/2 response, `use` receives `Response[Body]` with `Response.version = HTTP_2_0` after the final HEADERS block, with a live `Body.Stream` and `contentLength = None` before DATA is pulled, or `Body.Empty` when final HEADERS carry END_STREAM (including bodyless HEAD, 204, and 304). 1xx informational blocks are skipped and split final HEADERS/CONTINUATION blocks are assembled. DATA streaming uses the core HTTP/2 client's pull-driven flow-control credit and cumulative `maxResponseBytes` cap. Response trailers are validated with `Trailers.validate` under `TrailerLimits.default` on both the whole-body and scoped streaming paths and are not exposed: pseudo-headers, forbidden fields, invalid names or values, sections over 64 fields or 8 KiB sized bytes, and trailer blocks without END_STREAM fail with `HttpError.ProtocolError` and remove the connection with GOAWAY. HTTP/2 response headers, status, and `Response.validate` are checked before `use`. Before `use`, a valid declared `Content-Length` above `maxResponseBytes` fails with the `maxResponseBytes=<limit>` `HttpError.NetworkError` shape, and a duplicate, non-decimal, or negative `Content-Length` fails with `HttpError.ProtocolError` (RFC 9113 Section 8.1.1).

The existing redirect policy runs before `use`. Intermediate redirect responses are not delivered to `use`: each hop's connection is removed and closed (sending GOAWAY for HTTP/2, and closing any live HTTP/2 body without pulling it), the cookie jar is updated as in `send`, and the next request follows the existing 303, credential, and content-header rules. `use` runs exactly once, for the final response. When `followRedirects` is false or `maxRedirects` is reached, the redirect response is the final response and reaches `use` (with a live stream when chunked, fixed, or HTTP/2). Redirect errors fail the scope before `use` and remove the hop connection. Response interceptors run in FIFO order on the final `Response[Body]` after parsing and decompression setup and before `use`; a failing interceptor removes the connection and skips `use`. Interceptors run inside the scope while the connection is held, and see the live `Body.Stream` on both paths.

Raw HTTP/1.1 chunked reads enforce `maxResponseBytes` through the parser's cumulative cap, and fixed `Content-Length` responses over the parser cap fail before body allocation and before `use`. HTTP/2 DATA delivery enforces the cumulative `maxResponseBytes` cap through the core target-stream pipeline, and a declared HTTP/2 `Content-Length` over the cap fails before `use`. With `automaticDecompression` enabled, the client collects every `Content-Encoding` field value in received order, splits each value on commas, counts every parsed entry including `Identity` and unsupported entries before decode-order filtering, rejects a combined list longer than `maxContentEncodingStages` with `HttpError.ProtocolError` naming the actual count and `maxContentEncodingStages=<limit>` and `RFC 9110 Section 8.4` before `use`, before body pull, before the unsupported-coding check, and before decompressor creation, and decodes the listed codings in reverse applied order, skipping `Identity` entries; each decode stage is bounded by `maxDecompressedBytes` (per stage; aggregate decompressed output is bounded by `maxContentEncodingStages` × `maxDecompressedBytes`). A supported full list in a streaming response strips `Content-Encoding` and `Content-Length` before `use` and sets the adapted body's `contentLength = None`; for materialized `Body.Text` and `Body.Binary` bodies the client updates a present `Content-Length` to the decoded byte length. When `automaticDecompression` is enabled and the list contains `Compress`, `Custom`, or runtime-unavailable `Brotli`, the request fails before `use` with `HttpError.UnsupportedContentEncoding(coding)` naming the coding and `RFC 9110 Section 8.4` and removes the connection. When `automaticDecompression` is disabled, the stage cap is not enforced and the body and headers pass through unchanged with an HTTP/1.1 fixed body's declared `contentLength` kept and HTTP/2 stream bodies reporting `contentLength = None`. Every decompressor in a chain is closed on clean completion, early return, callback failure, or stream failure, and the terminal stream failure is cached per stream step as described above. Raw cap violations surface as `HttpError.NetworkError` containing `maxResponseBytes=<limit>` (including when the raw compressed bytes exceed the cap); decompressed cap violations surface as `HttpError.NetworkError` containing `maxDecompressedBytes=<limit>` and `Decompression failed`; other decompression failures surface as `HttpError.NetworkError` with the `Decompression failed (maxDecompressedBytes=<limit>)` shape. Earlier chunks delivered before a failing pull remain delivered, and the callback observes the failure when it pulls the stream. Retrying the same failed stream continuation returns the same mapped error shape without additional source reads.

`connectTimeout` (default 30 seconds; must be positive and finite, and zero, negative, or infinite values throw `IllegalArgumentException` at construction) bounds pool acquisition and connection establishment: the TCP connect and the TLS handshake, including ALPN negotiation. A handshake that exceeds `connectTimeout` fails with `HttpError.TimeoutError` naming the host, port, and configured duration and closes the socket and connection so no pooled connection survives. HTTP/1.1 request writes use `requestTimeout`, and each live stream read is also bounded by the pooled reader's per-read `requestTimeout` deadline (clamped to `Int.MaxValue`; `0` only for a non-positive config). HTTP/2 response headers, each stream pull, and the final bounded await of the request send fiber use `requestTimeout`. Timeout during headers, a materialized fixed body, a fixed, chunked, or HTTP/2 stream pull, or a final HTTP/2 send-fiber await maps to `HttpError.TimeoutError`; expiry removes the connection. The HTTP/1.1 reader deadline is restored to `0` before a connection returns to the pool and is not touched on a removed connection.

Cleanup runs inline on every exit path, with an Eru finalizer as the interruption safety net. In both the materializing and scoped paths, an HTTP/1.1 connection is reused only when the response is keep-alive eligible under the HTTP/1.1 keep-alive rules and the outgoing request `Connection` connection-option list has no `close` token (comma-separated, case-insensitive; the header is preserved on the wire). A request with `Connection: close` removes and closes the connection after the final response (RFC 9112 Section 9.6). In the scoped path, an HTTP/1.1 connection returns to the pool only when `use` succeeds, the underlying parser stream completed cleanly to `None` (or the parser produced a bodyless or zero-length response), every decompressor in the chain completed and closed, no unread bytes remain in the reader, and no response interceptor left the underlying parser stream unconsumed. An HTTP/2 scoped connection returns to the pool only when `use` succeeds, the underlying stream completed cleanly to `None` (or the response was bodyless), every decompressor in the chain completed and closed, the request send fiber completed with the expected stream ID, the cached connection is not going away, and no connection or GOAWAY failure occurred. Every other exit, including callback failure, early return before consuming the stream (fully or after one chunk), a stream pull failure (cap, timeout, decompression, framing, protocol, RST, GOAWAY, or network error), a send-fiber failure or stream-ID mismatch, request or response `Connection: close`, a redirect hop, or an unconsumed interceptor body, removes and closes the connection (sending GOAWAY for HTTP/2) and closes every decompressor in the chain. If a cleanly completed HTTP/1.1 body leaves buffered bytes, the scope removes the connection and fails with `HttpError.ProtocolError("Unexpected bytes after the response body; the connection cannot be reused", "RFC 9112 Section 6")`.

Plain HTTP is always HTTP/1.1. HTTPS uses HTTP/2 when ALPN selects `h2` and `HttpClientConfig.enableHttp2` is true; HTTPS uses HTTP/1.1 when ALPN selects `http/1.1` or `enableHttp2` is false. Server-side HTTP/2 handler streaming is supported through TLS ALPN `h2`; no cleartext h2c path exists. See the Server section for body, framing, error, and shutdown rules.

Pooling: a connection permit is held for the whole callback duration, so long-lived streams occupy global and per-host pool slots. Redirect hops briefly acquire their own connections, and cleanup frees a permit on every exit path. A stream that is not fully consumed closes its connection instead of returning it to keep-alive or HTTP/2 reuse. A consumer that returns early never observes a later framing or cap failure from the unconsumed suffix; the connection is removed, and no stale error carries into the next request. In the materializing path, an HTTP/2 request reuses the cached connection after a clean response unless the connection is going away or was removed; the HTTP/1.1 `Connection` header and version rules do not apply to HTTP/2.

## Server (`org.ardaproject.eru.http.server`)

| Type | Description |
|------|-------------|
| `RequestHandler` | `Request[Body] => Eru[HttpError, Response[Body]]`. |
| `HttpServer` | The server. `create(config, handler)`, `scoped`; `start` returns `ServerAddress`; `shutdown`; `isRunning`. |
| `HttpServerConfig` | Host, port, backlog, connection caps, idle, header, body-read, and response-write timeouts, request size limit, HTTP/2, graceful shutdown timeout, TLS, acceptors, PROXY protocol, trusted proxies, per-IP governance, watchdog interval, server observer. Presets: `default`, `localhost`, `highThroughput`, `microservice`, `edge`. |
| `ServerAddress` | The bound `host:port`. |
| `Middleware` | Handler transforms: `logging`, `loggingSimple`, `cors`, `corsPermissive`, `auth`, `bearerAuth`, `requestId`, `errorHandler`, `errorHandlerDefault`, `compression`, `when`, `forPath`, `forMethod`, `combine`. Composition via `andThen` and `apply`. |
| `CORSConfig` / `CompressionConfig` | Configuration for the `cors` and `compression` middleware. |
| `UnauthorizedHandler` | Factory for the 401 handler used by `auth` middleware. |
| `ProxyProtocolMode` | `Off`, `Optional`, `Required` — PROXY protocol v2 handling. |
| `WebSocketServer` / `WebSocketHandler` | Upgrade handling. `create`, `upgradeHandler`; server-side connections expose `receive`, `sendText`, `sendBinary`, `close`. |
| `WebSocketServerConfig` | Message and frame size limits, ping/pong watchdog intervals, allowed subprotocols and origins. |

`HttpServerConfig.responseWriteTimeout` (default 30 seconds) bounds a stalled server response write or HTTP/2 send-window wait. The value must be positive and finite; zero, negative, or infinite values throw `IllegalArgumentException` at construction. `withResponseWriteTimeout(timeout: Duration)` returns a copy with a different value. The deadline applies per pending write rather than as a total response deadline: each successful socket write that consumes bytes, or each completed HTTP/2 frame, resets the deadline for the next attempt. A handler that is computing, a producer or trailer effect that is waiting, or an idle gap between events in a healthy streaming or SSE response starts no timer because no write is pending; a healthy SSE event interval longer than `responseWriteTimeout` therefore delivers normally and leaves the connection open. HTTP/1.1 server response writes through `HttpWriter.writeResponseWithBuffer(channel, response, buffer, writeTimeout)` cover response headers, fixed and chunked body chunks, trailing sections, `100 Continue`, and 429/413/400/500 error responses; the existing three-argument methods keep their unbounded behavior and source compatibility. On expiry the connection socket closes immediately without attempting an error response on the partly written connection, the handler stops pulling the body stream, existing cleanup releases the write buffer and connection permit, trailing/producer finalizers run, and the connection is not reused for keep-alive. HTTP/2 server response writes cover response HEADERS/CONTINUATION blocks, DATA frames, trailing HEADERS blocks, and `waitForWriterProgress` waits entered when a ready chunk or frame is blocked on a zero stream or connection send window, under the existing serialized writer and peer flow control. `H2ServerConnection.apply`/`accept` keep their existing signatures with an unbounded default; the additive timeout option is passed by `NativeHttpServer` from `responseWriteTimeout`. On HTTP/2 expiry the writer is failed with a typed `H2Error.NetworkError` timeout, stream state and window waiter registrations are removed, pulls stop, and finalizers run. When the timeout fires during a send-window wait and the connection write lock is free, the server makes a short bounded best-effort `GOAWAY(NoError)` attempt and then closes the socket unconditionally; when the write path itself is stuck in a frame write, it closes the socket without a GOAWAY attempt. A peer `RST_STREAM`, peer GOAWAY, or server shutdown that arrives first keeps the existing cleanup and produces no timeout-triggered RST_STREAM or GOAWAY reply. `shutdown` remains bounded by `gracefulShutdownTimeout` regardless of `responseWriteTimeout`, because shutdown closes sockets and interrupts tracked handler fibers rather than waiting for a blocked write deadline.

HTTP/1.1 server responses derive framing from the body before writing. A `Body.StreamWithTrailers` response requires chunked transfer coding: a declared `contentLength` or an explicit `Content-Length` header is rejected before headers with 500 `InvalidResponse("Response trailers require chunked transfer coding", "RFC 9112 Section 7.1.2")`, and missing `Transfer-Encoding` is filled with `Transfer-Encoding: chunked`. After the chunk stream reaches clean `None`, the trailer producer effect is evaluated, its fields are validated with `Trailers.validate` under `TrailerLimits.default`, and the writer emits `0\r\n`, each `name: value\r\n`, and the terminating `\r\n` (RFC 9112 Section 7.1.2). Trailer production and validation happen before the final `0\r\n` is written: a producer failure, forbidden field, invalid field, or oversized section fails the write with the producer's `HttpError` or `HttpError.InvalidResponse(violation.reason, violation.rfc)` and closes the connection without a final zero chunk. Bodyless statuses (1xx, 204, 205, 304) carrying a trailer body are rejected by `Response.validate` with 500 as for other bodies. HEAD responses align with HTTP/2 HEAD and RFC 9110 Section 9.3.2: framing is derived exactly as for GET (so a fixed body or fixed `Body.Stream` advertises `Content-Length` and a chunked `Body.Stream` or `Body.StreamWithTrailers` with `contentLength = None` advertises `Transfer-Encoding: chunked`), the same 500 validation cases apply before headers, and the server writes only the status line and headers through `HttpWriter.writeResponseHeadersWithBuffer` under `responseWriteTimeout`, emitting zero body bytes, no chunk-size lines, no final `0\r\n`, and no trailer section. HEAD does not pull a streaming body or evaluate a trailer producer; the same headers-only path covers handler and validation 500 responses, 429, 413, and parse/validation error responses after a HEAD request line was parsed. A HEAD response consumes no body bytes, so HTTP/1.1 keep-alive connection reuse is unchanged.

HTTP/2 server requests stream over a continuous connection frame loop. After validating request HEADERS and the declared `Content-Length`, a declared length above `maxRequestSize` is rejected with `RST_STREAM(ENHANCE_YOUR_CALM)` and stream removal before handler dispatch and before any DATA; HEADERS carrying `END_STREAM` dispatch `Body.Empty`, and HEADERS with a body dispatch the handler immediately with `Body.Stream(Eru.succeed(chunks), contentLength = declaredLength, mediaType = None)`. The chunk stream pulls request DATA lazily while the frame loop keeps reading frames for all active streams, so one handler never blocks another stream. Each queued chunk is one DATA frame payload, bounded by the server's advertised `SETTINGS_MAX_FRAME_SIZE` (default 16 KiB); a bounded per-stream Eru queue holds pending chunks and the total buffered request bytes across the connection stay bounded by the advertised connection receive window and `maxRequestSize`. Zero-length DATA payloads are ignored except for `END_STREAM` state transitions and are not enqueued. On DATA receipt the connection and stream receive windows are consumed and the payload is queued without sending `WINDOW_UPDATE`; the server replenishes connection and stream receive windows and sends both `WINDOW_UPDATE` frames only when the handler pulls the chunk, so a slow or absent handler backpressures the peer. A final chunk returns connection-level credit, and stream-level credit is sent only while the request stream is open. On stream abandonment, early response discard, reset, or failure, buffered-but-unconsumed bytes are returned with a connection-level `WINDOW_UPDATE` only (never a stream `WINDOW_UPDATE` on a closed stream). Accepted DATA payload bytes are tracked per stream: crossing `maxRequestSize` rejects the stream with `RST_STREAM(ENHANCE_YOUR_CALM)` before enqueueing the offending frame, issues no credit for it, fails the handler body stream with `HttpError.PayloadTooLarge(total, maxRequestSize)`, and stops accepting that stream's DATA; exactly `maxRequestSize` is accepted. A declared `Content-Length` within the cap is carried on `Body.Stream.contentLength`; an `END_STREAM` byte count mismatch (including a trailer-only end with no DATA) rejects with `RST_STREAM(PROTOCOL_ERROR)` and fails the body stream. Trailing request HEADERS after DATA are assembled across CONTINUATION, checked for pseudo-headers and `END_STREAM`, validated with `Trailers.validate` under `TrailerLimits.default`, and discarded; valid trailers end the body stream with clean `None`, while invalid trailers reject with `RST_STREAM(PROTOCOL_ERROR)` and fail the body stream. Request `Body.StreamWithTrailers` is not a wire request type: HTTP/2 client request `Body.Stream` and `Body.StreamWithTrailers` rejections stay unchanged. Terminal body failures are cached per stream continuation, matching the `ChunkStream` contract above.

An HTTP/2 handler may return a response before reading the request body (including a rate-limited 429 response or a validation error response). After the response writes `END_STREAM`, if the request side has not received `END_STREAM`, the stream has not been reset, and the connection is not going away, the server writes one `RST_STREAM(NO_ERROR)`, resets and removes the stream, discards queued request data with connection-level credit return, fails/closes the request body stream, and runs finalizers; it sends no RST when the request side already ended (including a handler that consumed the body to clean `None`) or the client already reset the stream. Late DATA frames on a server-reset stream are ignored without connection teardown and without replenishment, and a later client `RST_STREAM` on that stream is expected cleanup. A client `RST_STREAM` during an active request stream stops further body pulls, fails the body stream with a typed cancellation/stream error, clears queued data and waiters, runs handler finalizers, removes stream state, sends no RST reply, and leaves the connection available for other streams unless the rapid-reset budget or a connection-level error triggers `GOAWAY`. Client GOAWAY, connection/socket close, and shutdown fail all active request body streams, wake waiters, run finalizers, and remove state. A cleanly consumed request whose response completes removes its stream and body state and allows further streams; an early response closes only its own stream with `RST_STREAM(NO_ERROR)` while other streams continue. Request DATA waits are not bounded by `responseWriteTimeout`; no request-body read timeout is added. The underlying package-private `H2ServerConnection.serveRequests` method drives this loop, and package-private `H2ServerConnection.receiveRequest` remains as a collecting compatibility wrapper for direct callers; no public API was removed.

HTTP/2 server responses validate the handler response before writing. `Body.Stream` (including `Response.sse` and `Response.withSSE`) writes filtered response headers as HEADERS without END_STREAM, then pulls chunks one at a time through `H2ServerConnection.sendStreamingResponse` with the local data-frame cap, connection and stream flow control, and declared `contentLength` enforcement. `Body.StreamWithTrailers` requires `contentLength = None` and no explicit `Content-Length` header; a declared length is rejected before headers with 500 `InvalidResponse("Response trailers require contentLength = None", "RFC 9113 Section 8.1")` without pulling chunks or evaluating trailers. After the chunk stream reaches clean `None`, the trailer producer effect is evaluated and its fields are validated with `Trailers.validate` under `TrailerLimits.default`; pseudo-header fields, forbidden fields, invalid names or values, sections over 64 fields, and sections over 8 KiB sized bytes are rejected. The validated fields are encoded with the connection HPACK encoder and written as a trailing HEADERS block with `END_STREAM` on HEADERS and `END_HEADERS` on the final frame, under the same serialized writer as response HEADERS/CONTINUATION blocks, with no DATA after the trailer HEADERS. A trailer producer failure or defect after response HEADERS sends no trailer block and terminates the stream with one `RST_STREAM(INTERNAL_ERROR)` and a message-free `StreamError(INTERNAL_ERROR, None)`. A malformed generated trailer section sends no partial trailer block and terminates the stream with one `RST_STREAM(PROTOCOL_ERROR)` carrying the shared violation reason and RFC. HEAD responses with a valid trailer body, statuses that disallow a body (1xx, 204, 205, 304), `Body.Empty`, and empty fixed bodies emit HEADERS with END_STREAM and no DATA; a HEAD response emits no trailer HEADERS and never pulls its streaming body or evaluates its trailer effect, while bodyless statuses carrying a trailer body are rejected by `Response.validate` with 500. Handler failures and invalid responses before headers keep the existing 500 mapping. A chunk producer failure after headers sends one `RST_STREAM(INTERNAL_ERROR)` with no exception text or 500; a declared content-length overrun or premature end sends `RST_STREAM(PROTOCOL_ERROR)`. Peer `RST_STREAM`, peer GOAWAY, and write failures stop pulls and run producer finalizers; peer reset and GOAWAY checks apply before trailer evaluation and writing, a peer RST receives no RST reply and leaves the connection serving other streams, while peer GOAWAY closes the connection. Active streaming handler fibers are tracked; `shutdown` drains the handler tracker in a loop until empty, including handlers forked while the drain runs, and interrupts and awaits them within one overall `gracefulShutdownTimeout` (default 10 seconds) bound. Incoming HTTP/2 request trailers are decoded, checked for pseudo-headers and END_STREAM, and validated with `Trailers.validate` under `TrailerLimits.default`; invalid or forbidden fields, more than 64 fields, and sections over 8 KiB sized bytes fail the stream with `RST_STREAM(PROTOCOL_ERROR)` and a typed `StreamError`.

`H2ServerConnection.sendStreamingResponse(streamId: Int, status: Int, headers: List[(String, String)], chunks: ChunkStream, contentLength: Option[Long] = None, trailers: Option[Eru[H2Error, List[(String, String)]]] = None): Eru[H2Error, Unit]` is the underlying writer. It filters response headers (connection-specific fields, fields nominated by any incoming `Connection` token, and `te` values other than `trailers`) before writing HEADERS without END_STREAM, pulls one `ChunkStream` chunk at a time and sends each non-empty chunk immediately, splits each outgoing DATA frame at `min(peer maxFrameSize, H2ServerConnection.LocalDataFrameCap)` with `LocalDataFrameCap` of 16 KiB, and terminates with an empty DATA frame carrying END_STREAM when `contentLength = None` and `trailers = None`. With `contentLength = Some(len)` it enforces exactly `len` DATA octets and stops pulling once `len` is reached. When `trailers = Some(effect)` and `contentLength = None`, the clean chunk end evaluates and validates the producer fields, then writes the trailing HEADERS/CONTINUATION block with END_STREAM and END_HEADERS; a declared content length is rejected before any frame is written with `StreamError(streamId, PROTOCOL_ERROR, Some("Response trailers require contentLength = None"))`, removes the stream and any inbound request-body state, returns buffered request-body credit at the connection level, and writes no response frames. Stream state is removed on every terminal path. Flow-control, END_STREAM, content-length, RST_STREAM, and GOAWAY behavior follows the server streaming rules above. When the connection is constructed with a `responseWriteTimeout`, each response frame write and send-window wait is bounded as described in the Server section; direct callers that use the existing `apply`/`accept` overloads keep the unbounded default.

## HTTP/2 and WebSocket internals

`org.ardaproject.eru.http.h2` contains the frame codec, HPACK codec, and connection state machines (`H2FrameCodec`, `HpackEncoder`, `HpackDecoder`, `H2Connection`, `H2Stream`). `H2ServerConnection` and `H2ClientConnection` assemble trailer `HEADERS` blocks split across `CONTINUATION` frames, reject interleaved or wrong-stream continuation sequences, bound the assembled block by `maxHeaderListSize`, and validate trailer fields with `Trailers.validate` under `TrailerLimits.default`; incoming server request trailers and client response trailers reject forbidden fields, invalid names or values, over-64-field sections, and over-8-KiB sections. `org.ardaproject.eru.http.websocket` contains `WebSocketHandshake`, `WebSocketFrameParser`, `WebSocketFrameWriter`, and the frame and error types. These packages are public because the client and server depend on them across modules; applications rarely use them directly.
