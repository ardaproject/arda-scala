# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- **Cleartext HTTP/2 (h2c) prior knowledge on plaintext listeners (feature 2)** — `HttpServerConfig.enableHttp2 = true` on a plaintext listener now routes a connection whose first 24 bytes equal the HTTP/2 client connection preface to prior-knowledge h2c over the existing `H2ServerConnection` stack, while every other plaintext connection stays on HTTP/1.1 including `PRI / HTTP/1.1` extension-method requests and HTTP/1.1 requests carrying `Upgrade: h2c` or `HTTP2-Settings`. `NativeHttpServer.handleClient` compares the gate replay seed against the preface, reads remaining prefix bytes one at a time with `SO_TIMEOUT` from `readHeaderTimeout`, dispatches a full preface to h2c when enabled, answers HTTP/1.1 400 with `Connection: close` when `enableHttp2 = false` or when a mismatch follows the reserved `PRI * HTTP/2.0\r\n` prefix, closes without a response on EOF in a matching prefix, answers HTTP/1.1 408 with `Connection: close` on a timed-out prefix, and replays the accumulated bytes into the HTTP/1.1 request reader so existing 408/400/keep-alive/PROXY behavior is preserved. After h2c routing, `SO_TIMEOUT` resets to 0 and the first client SETTINGS read is bounded by `readHeaderTimeout`; expiry closes the socket. `H2ServerConnection.accept` and `receiveConnectionPreface` keep their existing signatures and add a package-private preface-aware overload; `handleHttp2Connection` takes a generic channel, the raw socket, and an optional `SSLSocketChannel`; `peerGoingAway` uses `SSLSocketChannel.gracefulClose` for TLS and a bounded plaintext shutdownOutput/drain/close for h2c. h2c reuses `H2Settings.default`, `config.maxRequestSize`, `config.responseWriteTimeout`, `clientIps`, per-IP governance, request-rate limits, streaming, trailers, frame/header-list bounds, stream cap, budgets, and shutdown; no `HttpServerConfig` field was added and TLS ALPN `h2` is unchanged. PROXY protocol v2 parsing and governance run before preface detection; `Optional` mode uses its 12-byte peek as the preface seed, `Required` mode requires a valid preamble before h2c, and `Off` mode treats PROXY-looking bytes as bad HTTP/1.1. No cleartext `Upgrade: h2c`, `HTTP2-Settings`, or `101 Switching Protocols` path was implemented, and the client keeps `http://` on HTTP/1.1 with no h2c opt-in. Tracked finding: server HTTP/1.1 `Upgrade: h2c` (owner `architect`; trigger `a client, browser, or intermediary requires RFC 9113 Section 3.1 HTTP/1.1 Upgrade: h2c; requires Upgrade/HTTP2-Settings parsing, 101 response framing, request replay on stream 1, and smuggling tests`), recorded in `API.md`. Tracked finding: client plaintext h2c opt-in (owner `architect`; trigger `a consumer requires client-side h2c; requires an explicit opt-in config flag (default http:// stays HTTP/1.1), plaintext prior-knowledge preface and SETTINGS framing, pool scheme/protocol separation, and h2c client tests`), recorded in `API.md`. Tests: `H2cServerSpec` and `H2cHostileSpec` (with `ResourceSnapshot` bounds), shared `H2StreamingTestSupport` plaintext h2c helpers, the obsolete `H2StreamingSpec` no-h2c assertion replaced by the new h2c coverage, and `API.md`, `SECURITY.md`, and `HOSTILE_TESTING.md` updated; the hostile-gated spec count is 54 (9 core, 36 server, 9 client). No version, `userAgent`, dependency, plugin, tag, or publish change.
- **HTTP request trailer surfacing (feature 1, increment 1)** — `eru-http-server` handlers can now read validated inbound request trailer fields through `Request.trailers`. New core public surface: `final class InboundTrailers` with `read: Eru[Nothing, InboundTrailers.State]`, and `object InboundTrailers` with `enum State derives CanEqual` (`Unavailable`, `Available(fields: List[(String, String)])`, `Failed(error: HttpError)`). `Request.trailers` is an additive method on the unchanged `Request` case class; a `private[http]` attribute key attaches the handle so `copy`, `mapBody`, `withBody`, and other builders preserve it, and a locally constructed request reports `Available(Nil)`. `read` is a non-blocking snapshot that never awaits body completion; first terminal state wins.

  HTTP/1.1 `HttpParser.parseRequest` attaches a pending handle. A chunked request publishes `Available(fields)` in input order with trimmed values on the pull that consumes the terminating `0`-size chunk and its validated trailer section; a clean end with no trailer section publishes `Available(Nil)`; invalid, forbidden, pseudo-header, malformed, 65-field, and over-8-KiB sections keep the existing `HttpError.InvalidRequest` reason and RFC, publish `Failed(error)` on the failing pull, and never publish `Available`; untouched or partially consumed bodies remain `Unavailable`; fixed-length and empty request bodies complete to `Available(Nil)`. Response parsing passes no request handle, so HTTP/1.1 client response trailers stay validated and discarded. HTTP/2 `H2ServerConnection` creates a handle per streaming inbound body, records validated trailing HEADERS fields in the same locked transition that enqueues `InboundEnd`, and publishes `Available(fields)` only when the handler pulls the body stream to clean `None` (or `Available(Nil)` for a clean DATA `END_STREAM`, a clean trailer-less end, or `END_STREAM` request HEADERS dispatching `Body.Empty`); a failed pull publishes `Failed(error)` with the same typed body error. Additional trailing HEADERS on an active body after the first terminal trailer block reject with `RST_STREAM(STREAM_CLOSED)` and the `Second HEADERS` stream error, DATA after request `END_STREAM` rejects with `RST_STREAM(STREAM_CLOSED)` (`DATA on closed stream`) without enqueueing late bytes or changing accepted-byte state, and trailing HEADERS for a body already closed or failed by an early response, server reset, peer RST_STREAM, or GOAWAY is ignored without an extra RST_STREAM. The additive package-private `serveRequestsWithTrailers` passes the handle to `NativeHttpServer`, while `serveRequests` keeps its existing three-argument callback signature and delegates, and `receiveRequest` is unchanged. Existing HTTP/1.1 400 rejections and HTTP/2 `RST_STREAM(PROTOCOL_ERROR)`, connection `GOAWAY(PROTOCOL_ERROR)` for malformed or interleaved continuation frames, peer `RST_STREAM`/GOAWAY behavior, early-response `RST_STREAM(NO_ERROR)`, flow control, keep-alive, and `Connection: close` behavior for unconsumed or failed bodies are unchanged. No `HttpServerConfig` or `HttpClientConfig` knob was added; trailer limits stay on `TrailerLimits.default`.

  Client response-trailer exposure and outbound request-trailer sending are excluded from this increment. Existing HTTP/1.1 and HTTP/2 client response-trailer validation and discard behavior is unchanged, and `Body.StreamWithTrailers` request bodies remain rejected before connection acquisition with `HttpError.InvalidRequest("Request trailers are not supported", "RFC 9112 Section 7.1.2")` on both protocols. Tracked finding: client response-trailer exposure (owner `architect`; trigger `a consumer needs response trailers or the next client-trailer increment; requires a response-side inbound-trailer handle reusing InboundTrailers on Response or the scoped streaming response, plus HTTP/1.1 and HTTP/2 client tests`), recorded in `API.md`. Tracked finding: outbound request-trailer sending (owner `architect`; trigger `a consumer needs outbound request trailers; requires HTTP/1.1 chunked request trailer emission in HttpWriter and HTTP/2 request trailing HEADERS in H2ClientConnection.sendRequest, shared Trailers.validate on generated fields, and protocol failure/RST tests`), recorded in `API.md`. Tests: `InboundTrailersSpec`, `HttpRequestTrailerSpec`, `Http1RequestTrailerSpec`, `H2RequestTrailerSurfacingSpec` (including gated duplicate trailing HEADERS, DATA-after-END_STREAM, and early-response-then-trailing-HEADERS regressions), plus hostile additions to `ChunkedTrailerSpec` and `H2RequestStreamingHostileSpec` with `ResourceSnapshot` bounds. `API.md`, `SECURITY.md`, and `HOSTILE_TESTING.md` are updated; the hostile-gated spec count stays at 53 (9 core, 35 server, 9 client). No version, `userAgent`, dependency, plugin, tag, or publish change.
- **Waiter retention cleanup, shutdown drain ordering, and writer spec race (phase 8b)** — Parked HTTP/2 send-window waits in `H2ClientConnection`, `H2ServerConnection`, `H2Stream`, and `H2Connection` now run as a race participant through `H2Connection.runWithWaiterCleanup` / `runWithWaiterCleanupH2` with `.ensure(cleanup)`, so an interrupted waiter removes its stream and connection waiter entry before the interruption reaches the caller and a long-lived caller fiber accumulates no per-wait finalizer; the 50k parked-wait test asserts zero retained finalizers. `H2ClientConnectionSpec` and `H2ServerConnectionWriterSpec` cover direct waiter interruption, including 100 interrupt cycles each for the direct connection-window and stream-window waiters, asserting zero stale waiter entries and terminated fibers within 2 seconds. `H2ServerConnectionWriterSpec` now waits for both stream and connection waiter registration instead of `writtenBytes` before reset or GOAWAY, so repeated runs do not emit `StreamStateViolation(1, Cannot send HEADERS in state Closed)`. `NativeHttpServer.shutdown` interrupts every active handler fiber in each snapshot before awaiting any of them, then awaits the snapshot within the remaining `gracefulShutdownTimeout` and re-polls so handlers forked during the drain are interrupted and awaited before shutdown returns; `ShutdownDrainOrderSpec` covers the ordering and late-handler bound. `HttpParser.parseRequest`'s additive defaulted `onRequestLine` parameter is documented in `API.md`. No config field, version, dependency, or hostile-spec count changed.

- **Client timeout validation, HTTP/1.1 HEAD alignment, and H2 rejection cleanup (phase 8a)** — `WebSocketClientConfig.connectTimeout` and `handshakeTimeout` default to 30 seconds each and now require positive finite durations; zero, negative, and non-finite values throw `IllegalArgumentException` at construction with the field name, `must be a positive finite duration`, and the value in the message, matching `HttpClientConfig.connectTimeout`. `NativeWebSocketClient` keeps applying the validated values to TCP connect and handshake timeouts unchanged. HTTP/1.1 server responses to HEAD now match HTTP/2 HEAD and RFC 9110 Section 9.3.2: framing headers are derived exactly as for GET, validation and trailer-framing 500 cases are unchanged, and only the status line and headers are written through the additive `HttpWriter.writeResponseHeadersWithBuffer` under `responseWriteTimeout`. A HEAD response emits zero body bytes, no chunk-size lines, no final `0\r\n`, and no trailer section; it does not pull `Body.Stream` chunks or evaluate `Body.StreamWithTrailers` trailer producers, and the same headers-only path covers handler/validation 500 responses, 429, 413, and parse/validation errors after a HEAD request line was parsed. Before this change HEAD emitted fixed body bytes, chunked framing, and trailer sections and pulled streaming bodies (measured with a raw socket and handler counters); the `Http1TrailerSpec` HEAD expectation is updated to headers-only and `Http1HeadSpec` covers Text, Binary, fixed and chunked `Body.Stream`, `Body.StreamWithTrailers`, declared-length trailer 500, error responses, and HEAD-then-GET keep-alive reuse. `H2ServerConnection.sendStreamingResponse` now removes the stream and any inbound request-body state (returning buffered connection credit) when trailers are rejected because a declared `contentLength` or explicit `Content-Length` is present, preserving the exact `PROTOCOL_ERROR` message and writing no response frames; `H2ServerConnectionSpec` covers both length forms and the direct-caller inbound-body/credit cleanup. No config field, version, dependency, or plugin change; `HOSTILE_TESTING.md` stays at 53 hostile-gated specs.

- **HTTP/2 request-body streaming and full duplex (phase 7)** — the HTTP/2 server now dispatches each request on HEADERS and exposes request DATA as a pull-driven `Body.Stream` while a continuous connection frame loop keeps reading frames for all active streams. A declared `Content-Length` above `maxRequestSize` is rejected with `RST_STREAM(ENHANCE_YOUR_CALM)` before handler dispatch and before DATA; HEADERS carrying `END_STREAM` dispatch `Body.Empty`; a declared length within the cap is carried on `Body.Stream.contentLength`. DATA payloads are queued as individual chunks bounded by the server's advertised `SETTINGS_MAX_FRAME_SIZE` (default 16 KiB) in a bounded per-stream Eru queue, with total buffered request bytes bounded by the connection receive window and `maxRequestSize` and no full-body buffering. Receive windows are consumed on DATA receipt and replenished only when the handler pulls bytes, so receive-window credit is tied to handler consumption and a slow or absent handler backpressures the peer; zero-length DATA frames are ignored except for `END_STREAM`. Accepted DATA is capped cumulatively at `maxRequestSize`: crossing the cap sends `RST_STREAM(ENHANCE_YOUR_CALM)` before enqueueing the offending frame, issues no credit for it, fails the body stream with `HttpError.PayloadTooLarge(total, maxRequestSize)`, and stops accepting the stream's DATA, while exactly the cap is accepted. Declared `Content-Length` mismatch on `END_STREAM` or a trailer-only end rejects with `RST_STREAM(PROTOCOL_ERROR)` and fails the body stream. Trailing request HEADERS after DATA keep CONTINUATION assembly, pseudo-header and missing-`END_STREAM` checks, and shared `Trailers.validate`/`TrailerLimits.default` validation; valid trailers end the body stream with clean `None` and are discarded, while invalid trailers reject with `RST_STREAM(PROTOCOL_ERROR)` and body stream failure. Terminal body failures are cached per stream continuation.

  A response that completes before the request body ends (including a rate-limited 429 or pre-dispatch validation error response) sends one `RST_STREAM(NO_ERROR)` when the request side is still open and the connection is not going away, removes the stream, discards queued request data with a connection-level `WINDOW_UPDATE` only, fails/closes the body stream, and runs finalizers; no RST is sent when the request side already ended, the handler consumed the body to clean `None`, the client reset the stream, or GOAWAY/connection close occurred. Late DATA on a server-reset stream is ignored without connection teardown or replenishment, and later client `RST_STREAM` is expected cleanup. Client `RST_STREAM` during an active request stream stops pulls, fails the body stream with a typed cancellation/stream error, clears queued data and waiters, runs handler finalizers, removes stream state, sends no RST reply, and leaves the connection serving other streams while keeping the rapid-reset budget and GOAWAY(ENHANCE_YOUR_CALM) for reset floods. Client GOAWAY, socket/connection close, and bounded shutdown fail all active request streams, wake waiters, run finalizers, and remove state. A cleanly consumed request whose response completes leaves no stream state and allows reuse; an early response closes only its own stream while other streams continue; connection-level protocol or flow-control errors still send GOAWAY and close. Request DATA waits are not bounded by `responseWriteTimeout`, and no request-body read timeout or new config field was added. HTTP/2 client request `Body.Stream` and `Body.StreamWithTrailers` rejections remain unchanged. `H2ServerConnection` adds the package-private `serveRequests` frame loop and retains package-private `receiveRequest` as a collecting compatibility wrapper for direct callers; no public API was removed. Tests cover incremental upload, pull-driven credit replenishment, declared length metadata and mismatch, early response cleanup and reuse, client reset with finalizers, interleaved concurrent request streams, request trailers, declared over-cap rejection, full-duplex streaming response, and cap boundaries (`H2RequestStreamingSpec`, `H2BodyCapSpec`, `H2ServerConnectionSpec`, `H2StreamingSpec`, `H2GoAwayCloseSpec`), with hostile request-flood, unconsumed-stream, and reset-flood coverage and `ResourceSnapshot` bounds in `H2RequestStreamingHostileSpec`; `HOSTILE_TESTING.md` records 53 hostile-gated specs (9 core, 35 server, 9 client).

- **Unified server response-write deadline (phase 6)** — `HttpServerConfig.responseWriteTimeout` (default `30.seconds`, positive and finite; zero, negative, or infinite values throw `IllegalArgumentException`; builder `withResponseWriteTimeout`) bounds a stalled HTTP/1.1 response write and an HTTP/2 response frame write or send-window wait. The deadline is per pending write: each successful socket write that consumes bytes or completed frame resets it, and idle gaps in a healthy stream or SSE response start no timer, so an event interval longer than the timeout still delivers both events and leaves the connection open. HTTP/1.1 server response writes through `HttpWriter.writeResponseWithBuffer` cover headers, fixed and chunked chunks, trailer sections, `100 Continue`, and 429/413/400/500 error responses; the existing unbounded overloads stay source-compatible. HTTP/2 covers response HEADERS/CONTINUATION, DATA, trailing HEADERS, and `waitForWriterProgress` waits entered with a ready chunk or frame on a zero stream or connection window; `H2ServerConnection.apply`/`accept` keep their existing unbounded signatures and gain an additive timeout option passed by `NativeHttpServer`. On expiry the socket closes as the hard guarantee, without an error response on HTTP/1.1; HTTP/2 fails the writer with a typed timeout error, removes stream state and window waiters, stops pulls, and runs finalizers, attempting a short bounded best-effort `GOAWAY(NoError)` on a send-window timeout when the write lock is free and closing without GOAWAY when the frame write path is stuck. Peer RST_STREAM, peer GOAWAY, or shutdown arriving first keeps existing cleanup without a timeout-triggered reply. Shutdown stays bounded by `gracefulShutdownTimeout` regardless of `responseWriteTimeout`. Tests cover stalled HTTP/1.1 chunked and fixed consumers, stalled HTTP/2 frame writes and zero-window waits, healthy SSE idle gaps on both protocols, shutdown interaction, HTTP/2 writer waiter/stream cleanup, and hostile repeated slow consumers with `ResourceSnapshot` bounds (`HttpServerConfigSpec`, `ResponseWriteTimeoutSpec`, `H2ServerConnectionWriterSpec`, `ResponseWriteTimeoutHostileSpec`).

- **HTTP/2 response trailers and trailer security closure (phase 5b)** — `Body.StreamWithTrailers` now streams over HTTP/2: response HEADERS without END_STREAM, pull-driven DATA, then a trailing HEADERS block with `END_STREAM` on HEADERS and `END_HEADERS` on the final frame (HEADERS/CONTINUATION block under the serialized writer, respecting peer `maxFrameSize` and continuation rules). Trailers require `contentLength = None` and no explicit `Content-Length`; a declared length is rejected before headers with 500 `InvalidResponse("Response trailers require contentLength = None", "RFC 9113 Section 8.1")` without pulling chunks or evaluating the producer. After a clean chunk end the producer effect runs and its fields are validated with the shared `Trailers.validate` under `TrailerLimits.default`; pseudo-header fields, forbidden or invalid fields, sections over 64 fields, and sections over 8 KiB of summed UTF-8 name+value+32-byte sizing send no partial trailer block and terminate the stream with one `RST_STREAM(PROTOCOL_ERROR)` carrying the shared violation reason and RFC. A trailer producer failure or defect after response HEADERS sends no trailer block and terminates with one `RST_STREAM(INTERNAL_ERROR)` and message-free `StreamError(INTERNAL_ERROR, None)`; no exception text is written. HEAD with a valid trailer body emits HEADERS with END_STREAM, no DATA, and no trailer HEADERS, and neither pulls chunks nor evaluates the trailer effect; bodyless statuses (1xx, 204, 205, 304) carrying a trailer body keep the `Response.validate` 500 path. Incoming HTTP/2 request trailers are validated with the same shared limits and reject forbidden/invalid/pseudo/over-64/over-8-KiB fields with `RST_STREAM(PROTOCOL_ERROR)` and a typed `StreamError`, while keeping pseudo-header, missing-END_STREAM, and interleaved or wrong-stream CONTINUATION checks. The HTTP/2 client validates response trailers with the shared validator on both the whole-body and scoped streaming paths; forbidden/invalid/over-64/over-8-KiB trailer blocks fail with `H2Error.ProtocolViolation(..., ProtocolError)` / `HttpError.ProtocolError` and remove the connection with GOAWAY, matching HTTP/1.1. Tests cover frame order, HEAD/bodyless/content-length rejection, producer failure and defect, malformed generated trailers, peer RST and GOAWAY with a pending trailer producer, concurrent trailer streams, graceful shutdown, end-to-end TLS ALPN `h2` delivery with hidden trailers and connection reuse, and hostile HTTP/1.1/HTTP/2 client and server trailer cases (`H2StreamingSpec`, `H2ServerConnectionSpec`, `H2StreamingResponseSpec`, `H2StreamingWriteHostileSpec`, `H2ClientHostileSpec`, `H2ResponseValidationSpec`, `H2IntegrationSpec`, `ChunkedTrailerSpec`, `Http1ResponseTrailerHostileSpec`, `Http1ClientHostileSpec`). No `HttpServerConfig` or `HttpClientConfig` field was added; trailer limits stay on `TrailerLimits.default`.

- **HTTP/1.1 response trailers (phase 5a)** — `Body.StreamWithTrailers(chunks, contentLength, mediaType, trailers)` and `Body.streamWithTrailers(chunks, trailers, contentLength, mediaType)` attach a trailer producer effect without changing `Body.Stream` or `Response.sse`/`withSSE` construction. Shared `TrailerLimits(maxFields = 64, maxBytes = 8 * 1024)` (`TrailerLimits.default`) and `Trailers.validate` validate trailer names and values through `HeaderName`/`HeaderValue`, reject pseudo-headers, fields forbidden by RFC 9110 Section 6.5.1 and connection-specific fields, and reject sections over 64 fields or 8 KiB of summed UTF-8 name+value+32-byte field sizing; valid fields preserve input order. HTTP/1.1 chunked responses emit `0\r\n`, validated `name: value\r\n` lines, and the terminating `\r\n` after clean body completion (RFC 9112 Section 7.1.2); trailer production and validation run before the final zero chunk, so a producer failure or invalid/oversized section fails the write and closes the connection without a partial trailer section. A trailer body with a declared `contentLength` or explicit `Content-Length` is rejected before headers with 500 `InvalidResponse("Response trailers require chunked transfer coding", "RFC 9112 Section 7.1.2")`; bodyless statuses are rejected by `Response.validate` and HTTP/1.1 HEAD behavior is unchanged. The HTTP/1.1 client parser uses the shared validator and limits for response trailers (still discarded, same `HttpError.InvalidRequest` shape and RFC 9112 Section 7.1.2/7.1.3 references); `Body.StreamWithTrailers` request bodies are rejected with `HttpError.InvalidRequest` before sending on HTTP/1.1 and HTTP/2. HTTP/2 server and client trailer emission and validation are covered in the phase 5b entry above. No `HttpServerConfig` or `HttpClientConfig` field was added; trailer defaults live on `TrailerLimits`.

- **Client connection-safety hostile coverage** — `TlsHandshakeHostileSpec` and
  `ClientReuseCleanupHostileSpec` cover stalled TLS handshakes under `connectTimeout` (HTTP/1.1
  and HTTP/2 ALPN, socket-close observation, bounded resources), HTTP/1.1 request
  `Connection: close` variants on chunked and fixed responses through `send` and
  `withStreamingResponse`, HTTP/2 GOAWAY and RST_STREAM connection removal with fresh follow-up
  connections and reuse controls, and generic `withStreamingResponse` callback-failure cleanup
  before stream consumption for test-local `E` and `HttpError`. `SECURITY.md` adds a client
  connection-safety table and `HOSTILE_TESTING.md` records 51 hostile-gated specs (9 core,
  33 server, 9 client).
- **Documentation consistency check** — the old single-repository checker scripts were retired with the monorepo import. The monorepo CI runs `sbt -batch "eruHttpDocs/mdoc; eruHttpDocs/docsCopyRoot"` and checks generated-copy drift on `eru-http/SECURITY.md`, `eru-http/CHANGELOG.md`, `eru-http/MANIFESTO.md`, and `eru-http/HOSTILE_TESTING.md`.
- **HTTP/2 server streaming responses** — `Body.Stream`, `Response.sse`, and `Response.withSSE` over
  TLS ALPN `h2` now write filtered response headers as HEADERS without END_STREAM and pull chunks
  one at a time through `H2ServerConnection.sendStreamingResponse` with the local data-frame cap,
  connection and stream flow control, and declared `contentLength` enforcement. HEAD responses,
  statuses that disallow a body (1xx, 204, 205, 304), `Body.Empty`, and empty fixed bodies emit
  HEADERS with END_STREAM and no DATA; HEAD never pulls a streaming body. Handler failures and
  invalid responses before headers keep the 500 mapping; a chunk-stream failure after headers sends
  one `RST_STREAM(INTERNAL_ERROR)` with no exception text or 500; a declared content-length overrun
  or premature end sends `RST_STREAM(PROTOCOL_ERROR)`. Peer `RST_STREAM` and GOAWAY stop pulls
  without sending `RST_STREAM` back; completed and failed streams are removed from connection state.
  Active HTTP/2 handler fibers are tracked and interrupted and awaited by `shutdown` within
  `gracefulShutdownTimeout`. No cleartext h2c path exists. The hostile `H2StreamingResponseSpec`
  covers zero-window parked writers, mid-stream RST/GOAWAY, post-header producer failure,
  content-length mismatch, and concurrent-stream frame serialization.
- `Uri.parseEither(String): Either[Uri.InvalidUri, Uri]` — pure synchronous URI validation entry
  point. `Uri.parse(String)` delegates to it through `Eru.fromEither`, so both entry points share one
  parser and return the same `Uri` values, `Uri.InvalidUri` errors, messages, RFC tags, and
  validation scope: scheme, authority, IPv6 literal brackets, port range, and RFC 3986
  path/query/fragment character and percent-encoding checks, with raw control characters accepted in
  the path as the documented exception and rejected in the query and fragment. `parseEither` needs
  no `Eru` runtime or effect execution and catches no defects.
- `HttpClient.withStreamingResponse[A, B, E](Request[A])(Response[Body] => Eru[E, B]): Eru[HttpError | E, B]` — scoped,
  headers-first streaming response API for HTTP/1.1 and HTTPS HTTP/2 (ALPN `h2`). The trait default
  delegates to `send` and materializes `Body.Binary` for source compatibility; `NativeHttpClient`
  overrides it with live HTTP/1.1 and HTTP/2 paths. A typed callback failure `E` surfaces unchanged
  in `HttpError | E` and removes the connection; a callback success after clean stream consumption
  keeps the reuse rules below, and an unconsumed success removes the connection. Chunked and fixed
  `Content-Length` HTTP/1.1
  responses deliver a live `Body.Stream` after headers before body bytes are pulled; fixed streams
  report `contentLength = Some(declared)` and `mediaType = None`, pull bounded chunks of available
  bytes, end cleanly only after exactly the declared bytes, map truncation to
  `HttpError.NetworkError` and fixed-pull timeout to `HttpError.TimeoutError`, and cache a terminal
  failure per stream step. HTTP/1.1 HEAD/204/304/`Content-Length: 0` responses arrive as
  `Body.Empty`. HTTP/2 responses deliver `Response.version = HTTP_2_0` after the final HEADERS block
  with a live pull-driven `Body.Stream` and `contentLength = None` before DATA, or `Body.Empty` when
  final HEADERS carry END_STREAM (including bodyless HEAD/204/304); 1xx blocks are skipped and split
  final HEADERS/CONTINUATION blocks are assembled. HTTP/2 DATA streaming uses the core client's
  pull-driven flow-control credit and cumulative `maxResponseBytes` cap, validates trailers without
  exposing them, rejects duplicate, non-decimal, or negative `Content-Length` with
  `HttpError.ProtocolError` before `use`, and rejects a valid declared length over
  `maxResponseBytes` before `use` with the `maxResponseBytes=<limit>` shape. HTTP/2 in-memory request
  bodies are supported; HTTP/2 request `Body.Stream` bodies remain rejected with
  `HttpError.InvalidRequest` before `use`. Request preparation, validation/encoding failures,
  redirects, FIFO interceptors, caps, and timeouts match `send`; live HTTP/1.1 stream reads use the
  pooled reader's per-read timeout, and HTTP/2 headers, per-pull reads, and the final bounded
  send-fiber await map expiry to `HttpError.TimeoutError`. Automatic decompression collects every
  `Content-Encoding` field value in received order, splits each value on commas, and decodes the
  listed codings in reverse applied order with `Identity` as a no-op; each decode stage is bounded by
  `maxDecompressedBytes`, a supported full list strips `Content-Encoding` and `Content-Length` and
  sets the adapted body's `contentLength` to `None`, and raw and decompressed cap failures keep the
  `maxResponseBytes` and `maxDecompressedBytes` shapes. With `automaticDecompression` enabled, a
  list containing `Compress`, `Custom`, or runtime-unavailable `Brotli` fails before `use` with
  `HttpError.UnsupportedContentEncoding(coding)` naming the coding and `RFC 9110 Section 8.4` and
  removes the connection; with it disabled, the body and headers pass through unchanged.
  The scope owns the connection, every decompressor in the chain, and the HTTP/2 send fiber on every
  exit path. An HTTP/1.1 connection is reused only after a cleanly completed, keep-alive-eligible
  response, no unread bytes, and an outgoing request `Connection` option list without `close`
  (comma-separated, case-insensitive, header preserved on the wire); an HTTP/2 scoped connection is
  reused only after clean stream completion, completion and closure of every decompressor in the
  chain, a successful send fiber with the expected stream ID, a cached connection that is not going
  away, and no GOAWAY or connection failure. Callback failure, early return, stream failure,
  send-fiber failure or stream-ID mismatch, redirect hops, unconsumed interceptor bodies, and request
  or response `Connection: close` remove the connection and send GOAWAY for HTTP/2.
- `HttpParser.parseResponseWithReaderStreaming` and `ResponseReader.parseResponseStreaming` — additive
  opt-in response parsers that return a non-zero fixed `Content-Length` body within the cap as
  `Body.Stream` with `contentLength = Some(declared)` and `mediaType = None` without reading the body
  during parse. Each pull allocates at most a bounded chunk and returns available bytes immediately;
  the stream returns `None` only after exactly the declared bytes, never reads past the declared
  length, maps truncation or I/O failure to `HttpError.NetworkError` and fixed-pull timeout to
  `HttpError.TimeoutError`, and caches terminal failures per stream step. Declared lengths over
  `maxBodySize` fail with `HttpError.PayloadTooLarge` before any read or allocation, and bodyless
  HEAD/204/304 and `Content-Length: 0` handling is unchanged. `parseResponse` and
  `parseResponseWithReader` keep the materializing fixed-body default, and `Response.validate`
  remains at the client boundary.
- `TlsConfig.namedGroups` — an optional JSSE named-group allowlist, honored by
  `HttpServerConfig`, `HttpClientConfig`, and `WebSocketClientConfig`. Unknown names, and a runtime
  that exposes no named groups, throw `IllegalArgumentException` at connection setup.
- `TlsCapabilities` — `hybridKeyExchange`, `runtimeVersion`, and the one-time warning text emitted
  by `SSLContextFactory` on runtimes without X25519MLKEM768.
- `SECURITY.md` — assumption inventory and runtime patch policy.
- `ResponseReader` — public bounded response reader over a `ReadableByteChannel` with an explicit
  body cap, optional request method, per-read timeout, and connection reuse via
  `reset()`/`hasBufferedData`. A `Content-Length` over the cap fails with `HttpError.PayloadTooLarge`
  before the body is read, chunked bodies enforce the cumulative cap on each `ChunkStream.pull`,
  and timeout expiry (including chunk payload reads) surfaces as `HttpError.TimeoutError`. The
  additive `parseResponseStreaming` opts into live fixed-body streaming with the same cap, timeout,
  bounded pull, terminal-failure, and reset contract. Existing `HttpParser.parseResponse(SocketChannel)`
  and `parseResponseWithReader` behavior is unchanged.
- `Compression.decompressChunks` / `Compression.compressChunks` with `Compression.ChunkDecompressor`
  and `Compression.ChunkCompressor` — incremental pull-driven gzip, deflate, brotli, and identity
  codecs over `ChunkStream`. Each non-identity pull emits one non-empty chunk of at most 8192 bytes;
  gzip, deflate, and brotli stream incrementally with per-pull flush semantics and release resources
  on completion, failure, or idempotent `close()`. `decompressChunks` enforces a cumulative
  `maxBytes` cap while decoding (exact-cap bodies succeed, over-cap pulls fail with the existing
  limit error), verifies gzip CRC32/ISIZE, decodes concatenated gzip members in order, and rejects
  trailing bytes after the final stream for gzip, deflate, and brotli; the whole-body helpers keep
  their existing trailing-byte behavior. Truncated, corrupt, or empty compressed input fails naming
  the encoding; source failures map to `CompressionError`. `Identity` passes chunks through
  unchanged, including empty chunks, and ignores a non-negative `maxBytes` cap (negative values fail
  in the constructor). Unsupported codecs and unavailable brotli fail in the constructor before any
  source pull. `compressStream` and `decompressStream` remain materializing compatibility APIs that
  point new callers to the chunk methods.
- `ServerSentEvent.parseChunks(stream, onEvent, charset, decoding)` — incremental SSE parsing over
  `ChunkStream`. Pulls one chunk at a time, decodes UTF-8/`charset` across chunk boundaries, emits
  each event when a blank line completes a block containing at least one `data` field, supports
  CRLF/LF/CR endings including split CRLF, and stops immediately when `onEvent` returns `false`
  without pulling another chunk. `parse(text)` supports WHATWG CRLF/LF/CR endings; `parseStream`
  remains the whole-stream compatibility API. `data`, `event`, `id`, and `retry` reset per block.
- `SseDecoding` — decoding policy for `ServerSentEvent.parse`, `parseChunks`, and `parseStream`, added
  after the existing parameters so current call sites stay source-compatible. `Replace` is the
  default and uses the charset decoder replacement contract matching `Bytes.asString`; `Strict`
  reports malformed or unmappable byte input and an incomplete multi-byte sequence at end of input as
  a `ParseError` citing `WHATWG Encoding Standard UTF-8 decode` before the affected frame is
  delivered, and `parse` rejects unpaired UTF-16 surrogates. Events completed in earlier chunks
  remain delivered when a later chunk fails.
- `SseParserLimits(maxLineLength, maxEventSize)` — bounded SSE parser buffers with
  `SseParserLimits.default` (`maxLineLength = 64 * 1024` characters, `maxEventSize = 256 * 1024`
  characters). Both values are positive counts of decoded characters (UTF-16 code units, matching
  `String`); zero or negative values throw `IllegalArgumentException`. `maxLineLength` excludes the
  CR/LF terminator and `maxEventSize` is the pending event `data` length including one `\n`
  separator between consecutive `data` fields. The limits are trailing defaulted parameters on
  `ServerSentEvent.parse`, `parseChunks`, and `parseStream`; they are not `HttpClientConfig` fields.
- `HttpError.UnsupportedContentEncoding(coding: String)` — typed failure naming the unsupported
  `Content-Encoding` coding with the reference `RFC 9110 Section 8.4`.
- `HttpClientConfig.maxContentEncodingStages` — trailing config field after `tlsConfig` (default 4;
  zero or negative throws `IllegalArgumentException`) with builder
  `withMaxContentEncodingStages(max: Int)` and scaladoc. When `automaticDecompression = true`, the
  client counts every parsed entry in the combined `Content-Encoding` list, including `Identity`
  and unsupported entries, before decode-order filtering; a list with more entries than this limit
  fails with `HttpError.ProtocolError` naming the actual count and
  `maxContentEncodingStages=<limit>` and `RFC 9110 Section 8.4` before body pull, before the
  unsupported-coding check, and before any decompressor is created. Lists within the cap keep the
  existing behavior; with `automaticDecompression = false` the cap is not enforced and headers and
  body pass through unchanged.

### Changed

- **`HttpClientConfig.connectTimeout` validation** — `connectTimeout` must be a positive finite
  duration; zero, negative, and infinite values throw `IllegalArgumentException` at configuration
  construction with a message naming `connectTimeout`. The default remains 30 seconds and positive
  finite values behave unchanged. The TLS handshake deadline continues to fail with
  `HttpError.TimeoutError` naming the host, port, and configured duration and closes the socket so
  no pooled connection survives. `WebSocketClientConfig.connectTimeout` is unchanged.
- **`Content-Encoding` stage cap and decompression bounds** — long coding lists now fail with the
  `maxContentEncodingStages` `ProtocolError` in both `send` and `withStreamingResponse`, including
  lists that also contain an unsupported coding (the stage cap wins); a short list with `compress`
  still returns `HttpError.UnsupportedContentEncoding("compress")`. `maxDecompressedBytes` remains
  a per-stage cap: each decoding stage's output is bounded, aggregate decompressed output is bounded
  by `maxContentEncodingStages` × `maxDecompressedBytes`, and an intermediate stage can fail while
  the final output would be under the cap. Decompressor-chain cleanup on failure, early return,
  callback failure, and cancellation is verified for three- and four-stage chains with connection
  removal and bounded resource deltas (`HttpClientStreamingSpec`, `HttpClientConfigSpec`,
  `CompressionIntegrationSpec`, and the hostile-gated `ContentEncodingHostileSpec`).
- **SSE parser limits** — `ServerSentEvent.parse`, `parseChunks`, and `parseStream` accept a trailing
  defaulted `limits: SseParserLimits = SseParserLimits.default` parameter after `decoding`, so
  existing positional and named call sites keep compiling. Both `SseDecoding.Replace` and
  `SseDecoding.Strict` enforce identical limits; `parseStream` passes `limits` to `parse` and
  returns the limit `ParseError`, while an earlier `ChunkStream.pull` `HttpError` is still returned
  unchanged. A line of exactly `maxLineLength` characters and an event of exactly `maxEventSize`
  characters succeed; `event`, `id`, and `retry` values remain bounded only by `maxLineLength` and
  event state resets after dispatch so events are bounded independently.
- **Monorepo import** — eru-http is imported into `arda-scala` under `eru-http/`. Packages and coordinates move to the `org.ardaproject` group: modules use `org.ardaproject.eru.http` and `org.ardaproject.eru`, the examples package uses `org.ardaproject.eru.http.examples`, and the version is `1.1.0-alpha.2`. The monorepo `eruCore` and `eruRuntime` projects replace the external Eru dependency.
- **Test determinism** — `WatchdogSpec` deletes its temporary notify socket path directly and
  asserts the socket and temporary directory are gone before returning, replacing a NUL-less FFM
  `unlink` whose result was discarded. `AcceptorResilienceSpec` gates its `Eru.forever` mechanism
  test with `requireHostileMode()`, so every hostile spec test is skipped under normal `sbt testAll`;
  both tests still run under `HOSTILE=true`.
- **Streaming body error contract** — parser-produced chunked request and response streams surface
  typed `HttpError` values through `ChunkStream.pull` (`PayloadTooLarge`, `TimeoutError`,
  `InvalidRequest`, `NetworkError`), with earlier chunks delivered and clean end reported as `None`.
  A failed parser stream step caches its terminal failure, so pulling that same stream value again
  returns the same `HttpError` without reading further bytes; stale comments claiming silent
  truncation are corrected in `HttpParser` and `QueryMethodSpec`. On the server, a chunked request
  body stream that the handler leaves untouched, stops consuming, or observes as failed forces
  `Connection: close` and ends the keep-alive loop, including handler-mapped and rate-limited
  responses, without changing response status or body mapping. Scoped client tests cover truncated
  bodies, sticky mapped failures, corrupt decompression, and abandoned streams with malformed
  trailing chunks. `ChunkStream` and `Body.Stream` scaladoc and `API.md` document the contract.
- **HTTP/2 server** — `H2ServerConnection.receiveRequest` is now `private[http]`; the peer GOAWAY
  control signal is internal. The request lifecycle is unchanged.
- **Runtime** — minimum supported runtime is JDK 25.0.5.1 or later; the published artifact loads on
  JDK 25.0.0+ and has no runtime version check. TLS 1.3 hybrid post-quantum key exchange
  (X25519MLKEM768) is on by default. No API change.
- **TLS configuration** — an unknown cipher suite or named-group name throws
  `IllegalArgumentException` at connection setup instead of falling back silently;
  `TlsConfig.cipherSuites = Some(Nil)` still means the JVM defaults.
- **ACME** — `keyStorePassword` is required and must be non-blank (source-breaking); key files are
  written 0600 in a 0700 directory where POSIX attributes are available.
- **ACME renewal** — renewal triggers at two-thirds of the leaf lifetime, with `renewBefore` as a
  floor that can only move it earlier. The default `renewBefore` is now 1 day. On a 90-day
  certificate both rules give day 60; on a 45-day certificate the new rule gives day 30 instead of
  day 15.
- **ACME ARI** — renewal uses RFC 9773 `renewalInfo` when the directory advertises it, persists the
  chosen renewal instant and the Retry-After next check under `storePath/<primary>/`, sends
  `replaces` on renewal, and falls back to the two-thirds rule when ARI is unavailable.
- **TLS contexts** — use a DRBG `SecureRandom` instead of the blocking `getInstanceStrong`.
- **Response size limits** — the two-argument decompression helpers now enforce a 64 MiB output
  limit; `HttpClientConfig.maxResponseBytes` and `maxDecompressedBytes` bound raw and decompressed
  response bodies (64 MiB each by default).
- **License** — moved from GPL-3.0-or-later to LGPL-3.0-or-later across the LICENSE file,
  build metadata, and documentation. LGPL keeps the copyleft protection of the source while
  permitting applications to link and use the libraries without license obligations on
  application code.
- **Dependency** — `eru-core`/`eru-runtime` moved to 1.0.0-alpha.2 (license-metadata-only
  upstream release; no API change).
- **eru runtime** — updated to 1.0.0-alpha.8. A raced `Throwable` now fails through the error
  channel, so `attempt`, `mapError`, and `ensure` observe it; defects have a first-class
  `Eru.defect` path. No API change in this project.

- **WebSocket fragmentation state** — `WebSocketFrameParser.FragmentationState` now carries the
  growable message buffer instead of an `Array[Byte]`, so an interleaved control frame no longer
  copies the fragments received so far. The `accumulatedData` accessor still returns a snapshot
  copy for callers that read it, but the parser does not use it. Code that constructs the state
  from an array or pattern-matches its `accumulatedData` field must be updated; the client and
  server receive loops are unchanged.
- **Cookie and ETag** — `Cookie` and `ETag` are opaque types with validated `of` constructors. The
  public `Cookie` case-class `copy`, `ETag.strong`, and `ETag.weak` are removed; use `Cookie.of`,
  `ETag.of`, the wire parsers, or the validated
  `withName`/`withValue`/`withDomain`/`withPath` builders. Source-breaking alpha change.
- **URI** — `Uri.parse` accepts bracketed IPv6 authority literals (`http://[::1]/`,
  `http://[::1]:8080/`, and userinfo forms), rejects unclosed brackets, invalid literals, trailing
  junk, and unbracketed IPv6. Literal validation is shared with cookies and uses
  `InetAddress.ofLiteral` with no DNS lookup.
- **Blocking sleeps** — the HTTP/2 GOAWAY path and the accept-failure backoff use the Eru runtime
  sleep instead of `Thread.sleep`, so they do not pin a virtual-thread carrier.
- **SSE grammar conformance** — `ServerSentEvent.parse` and `parseChunks` process a non-empty line
  without a colon as a field name with an empty value; ignore an `id` value containing U+0000 NULL
  and continue parsing; dispatch a blank line only when the block contained at least one `data`
  field (an explicit empty `data:` still dispatches an event with empty data); discard pending event
  state at end of input without dispatching; strip one leading U+FEFF at stream start, including a
  BOM split across chunks; and process `retry` only when its value is non-empty ASCII digits,
  ignoring invalid values and overflow. `data`, `event`, `id`, and `retry` still reset per block,
  the only remaining divergence from WHATWG EventSource.
- **SSE stream error channel** — `ServerSentEvent.parseChunks` and `parseStream` now return
  `ParseError | HttpError`: a `ChunkStream.pull` failure is returned unchanged as its original typed
  `HttpError`, while SSE syntax errors remain `ParseError`. `parse` keeps
  `Eru[ParseError, List[ServerSentEvent]]`.
- **Unknown `Content-Encoding` policy** — when `automaticDecompression = true`, an ordered
  `Content-Encoding` list containing `Compress`, `Custom`, or runtime-unavailable `Brotli` fails
  with `HttpError.UnsupportedContentEncoding(coding)` naming the coding and
  `RFC 9110 Section 8.4` before the body is delivered (`withStreamingResponse` fails before `use`)
  and removes the connection. `Identity` is a supported no-op. When
  `automaticDecompression = false`, the body and `Content-Encoding`/`Content-Length` headers pass
  through unchanged.

### Fixed

- **HTTP/2 connection-error GOAWAY write ordering** — `H2Connection` now records a connection-error close state distinct from graceful and peer GOAWAY, set before the error GOAWAY frame is written by `H2ServerConnection.sendGoawayAndFail`, the parse-error `sendGoaway`, and non-`NoError` `shutdown(errorCode)`. `H2ServerConnection` checks that state under the write lock in `writeFrameWithContext` and `writeFrames`, so a writer that passed an earlier check cannot emit a frame after the error GOAWAY; only the error GOAWAY frame itself bypasses the gate. Rejected writes return `H2Error.ConnectionError`, so `withStreamCompletion` removes stream and inbound-body state and `InboundTrailers` stays `Failed` or `Unavailable` with no `Available` fields. Valid-stream writes, graceful `shutdown()` (`NoError`), `bestEffortGoawayAndClose`, and peer `receiveGoaway` behavior are unchanged. Added deterministic regression tests in `H2ServerConnectionErrorCloseSpec` driving split trailer HEADERS + PING and parse-error GOAWAY paths with a handler response attempt after body failure; both fail on the prior code (post-GOAWAY stream-1 `WINDOW_UPDATE`/`HEADERS`) and pass after the fix.
- **Unbounded SSE parser buffers** — `ServerSentEvent.SseParser` previously appended every
  non-terminator character to `currentLine` and every `data` field value to `currentData` without
  a cap, so a hostile stream of endless `data:` lines without a blank line or an endless line
  without a terminator retained unbounded memory. The parser now fails before appending a character
  that would exceed `maxLineLength` or a `data` value that would exceed `maxEventSize`, returning
  `ParseError("limits", s"SSE line exceeds maxLineLength=<limit> characters", "WHATWG HTML §9.2.6")`
  or `ParseError("limits", s"SSE event exceeds maxEventSize=<limit> characters", "WHATWG HTML
  §9.2.6")`. On failure it stops feeding at that character, discards parser state, delivers no
  later event, keeps events delivered earlier, and `parseChunks` pulls no further chunk. Defended by
  `SseParserLimitsSpec` and the hostile-gated `SseParserHostileSpec`, and recorded in `SECURITY.md`.
- **HTTP/2 shutdown drain race** — `NativeHttpServer.shutdown` now drains the handler tracker in a
  loop, re-checking the queue after each pass so HTTP/2 handler fibers forked while earlier fibers
  are being interrupted and awaited are also interrupted and awaited before shutdown returns. The
  total drain wait is bounded by one overall `gracefulShutdownTimeout` deadline; connection fibers
  are drained in the same loop so they cannot fork new handlers after it completes.
- **Scheme-qualified connection pool keys** — idle pooled connections are keyed by scheme, host, and port (`PoolKey`), so `http://host:port` and `https://host:port` do not share a pooled connection; per-host connection permits keep the host:port `HostKey` so `maxConnectionsPerHost` bounds both schemes together. The scheme folds with `Locale.ROOT`.
- **Binary decompression Content-Length** — automatic decompression of binary responses now replaces `Content-Length` with the decompressed byte length instead of appending a second value, so the response carries one value that matches the body; the previous duplicate kept the compressed length as the first value.
- **ACME store path mode** — `AcmeProvisioner` now creates and tightens `storePath` with the POSIX 0700 directory helper before writing the account and server keys; previously the first creation used the default umask and the 0700 mode applied only to the per-domain directory under `storePath`.
- **Default User-Agent** — the default `HttpClientConfig.userAgent` is now `eru-http/1.1.0-alpha.2`, matching the current artifact version line (previously `eru-http/0.1.0`); the value is a constant and is updated with the release tag.
- **Locale-safe wire case folding** — header names, header values, URI schemes, media types, cookie attributes, cache-control directives, and HTTP/2/WebSocket token checks fold with `Locale.ROOT`, so a Turkish default locale no longer produces `ı`-bearing wire names or mismatches for values such as `If-None-Match`, `GZIP`, or `IDENTITY`.
- **Default error response mapping** — `Middleware.errorHandlerDefault` now shares the server's `HttpError`-to-response mapping: `TimeoutError` answers 408, `PayloadTooLarge` answers 413 with the payload message, `BodyDecodeError` answers 400 with the decode message bounded by `take(200)`, `InvalidMethod`, `InvalidUri`, and `InvalidRequest` answer 400 with generic messages, and other errors answer 500 with `Internal Server Error`. Both paths set `Content-Type: text/plain; charset=utf-8` and `Content-Length` from the UTF-8 message bytes. Middleware responses no longer echo `InvalidRequest` reasons or `NetworkError` messages.
- **URI validation and encoding** — `Uri.parse` and `Uri.parseEither` reject malformed
  percent-encoding, raw spaces, raw non-ASCII characters, and printable characters outside the RFC
  3986 path/query/fragment sets, and reject raw control characters in the query and fragment; raw
  control characters remain accepted in the path as the documented exception so the server's
  default `strictPathValidation` check and its explicit opt-out keep their behavior. `Uri.encode`
  iterates Unicode code points, so a surrogate pair is percent-encoded as one UTF-8 sequence.
  `withScheme`, `withHost`, `withPath`, and `/` use the shared parser validators and return
  `Eru[InvalidUri, Uri]`; `withQuery`, `Uri.apply`, `Uri.http`, and `Uri.https` remain relaxed raw
  constructors.
- **Server response validation** — the HTTP/1.1 and HTTP/2 server write paths call
  `Response.validate` on every handler response before writing. A response body on 1xx, 204, 304,
  or 205, a missing required header such as `Location` on 201 or `Allow` on 405, and
  `Content-Length` together with `Transfer-Encoding` answer 500 through the existing
  `errorToResponse` mapping; valid responses keep their status, headers, body, keep-alive behavior,
  and HTTP/2 framing. The `CompleteApp` POST `/articles` 201 response now sets `Location`.
- **Client response validation** — the HTTP/1.1 and HTTP/2 client parse paths call
  `Response.validate` on every parsed response before decompression, response interceptors, or
  body decoding. A missing required header such as `Location` on 201 or `Allow` on 405, a response
  body on 1xx, 204, 205, or 304, and `Content-Length` together with `Transfer-Encoding` fail with
  `HttpError.InvalidResponse` and remove the connection. `ResponseReader` and `HttpParser` remain
  raw parsers, and valid 204/304 responses with `Content-Length` and 201 responses with `Location`
  still pass.
- **HTTP/1.1 response framing** — the server derives HTTP/1.1 framing from the response body and rejects explicit framing headers that disagree with that body framing before writing. A handler-set `Content-Length` on `Body.Stream` without a declared content length, a mismatched, malformed, or duplicate `Content-Length`, `Content-Length` together with `Transfer-Encoding`, a duplicate or non-`chunked` `Transfer-Encoding`, and `Transfer-Encoding: chunked` on a fixed-length body answer 500 before writing; matching explicit fixed and chunked framing, automatic framing for fixed, chunked, and empty bodies, and HTTP/2 response handling are unchanged.
- **`Headers.toList` duplicate values** — `Headers.toList` now emits every stored value for a
  duplicate field name, in insertion order, with distinct field names in the underlying
  case-insensitive `TreeMap` order and the original stored field-name casing. Previously the
  intermediate `TreeMap.flatMap` rebuilt a map keyed by field name, so duplicate values collapsed
  to the last one. HTTP/1.1 writers already used `Headers.foreach` and are unchanged; HTTP/2 server
  responses preserve duplicate allowed headers (such as multiple `Set-Cookie` fields) on the wire,
  the response-header filter sees every duplicate `Connection` and `te` value, HTTP/2 client
  requests send duplicate request fields in order, and `Headers.toString` renders every duplicate
  value.
- **HTTP/2 response headers** — `H2ServerConnection.sendResponse` filters connection-specific
  response headers before HPACK encoding per RFC 9113 Section 8.2.2. It removes `connection`,
  `keep-alive`, `proxy-connection`, `transfer-encoding`, and `upgrade`, every field named by a
  comma-separated token in any response `Connection` header, and any `te` field whose trimmed value
  is not `trailers` (case-insensitive), including multi-token values such as `trailers, deflate`.
  Filtering is silent: handler responses that carry forbidden fields no longer emit them over
  HTTP/2, while `:status`, allowed headers, body framing, and HTTP/1.1 behavior are unchanged.
- **HTTP/2 empty request bodies** — `H2ClientConnection.sendRequest` sends `END_STREAM` on the
  request `HEADERS` frame and no `DATA` frames when the body is absent or a present-but-empty byte
  array. HTTP/2 requests whose body is `Body.Text("")` or an empty `Body.Binary`, such as a `POST`
  with no content, now complete instead of leaving the stream open until the request timeout.
- **HTTP/2 framing** — an encoded header block larger than the peer's `SETTINGS_MAX_FRAME_SIZE` is
  split across a `HEADERS` frame and `CONTINUATION` frames on both client and server;
  `END_HEADERS` is set only on the final frame, and the 64 KiB header-list limit remains the
  encode bound.
- **Fixed-length stream writes** — `HttpWriter.writeStreamWithLength` computes the remaining
  declared length in `Long` and clamps each chunk's write amount before converting to `Int`, so a
  `Body.Stream` with a declared `contentLength` above `Int.MaxValue` writes the chunk bytes, stops
  at the declared length, and reports exact positive byte counts on stream-end failure instead of
  truncating the remaining length to a negative or zero write size.
- **HTTP client 303 redirects** — a 303 See Other converts any method other than GET or HEAD to a
  bodyless GET, removes the request body and content headers (`Content-Length`, `Content-Type`,
  `Content-Encoding`, `Transfer-Encoding`, and content metadata fields), and preserves other
  headers subject to the existing same-origin and cross-origin credential policy. A 303 after GET
  or HEAD keeps that method without a body; 301, 302, 307, and 308 keep their existing method,
  body, and header replay.
- **HTTP/2 request rate** — HTTP/2 requests pass through the same per-IP request-rate check as
  HTTP/1.1 before the handler runs. Over-budget streams return 429 with `Retry-After`,
  `X-RateLimit-Limit`, `X-RateLimit-Remaining`, `X-RateLimit-Reset`, and the same body as HTTP/1.1,
  without closing the connection.
- **HTTP/2 streaming responses** — a handler response with `Body.Stream` (including `Response.sse`
  and `Response.withSSE`) fails closed with `500 Internal Server Error`,
  `Content-Type: text/plain; charset=utf-8`, a matching `Content-Length`, and body
  `Internal Server Error`; stream chunks are not pulled and no DATA is emitted. HTTP/1.1 streaming
  responses are unchanged.
- **HTTP/2 request bodies** — the server enforces `HttpServerConfig.maxRequestSize` while
  accumulating DATA frames and rejects a declared `Content-Length` above the cap before buffering.
  Oversized streams are reset with `RST_STREAM(ENHANCE_YOUR_CALM)` without invoking the handler.
- **TLS reads** — `SSLSocketChannel.read` returns application bytes produced before a coalesced
  TLS close_notify or a truncated-record EOF, and returns `-1` only after those bytes drain. A
  truncated record at EOF is discarded instead of leaving the network buffer in write mode for
  later reads.
- **HTTP/1.1 parser** — header field names are no longer trimmed: whitespace before the colon and
  obsolete line folding are rejected (RFC 9112 §5.1, §5.2). Content-Length accepts digits only
  (RFC 9110 §8.6), chunk sizes accept hex digits only (RFC 9112 §7.1), and a bare-LF line ending is
  a framing error mapped to 400 with Connection: close (RFC 9112 §2.2).
- **HTTP/2 SETTINGS** — a SETTINGS initial-window delta that overflows an active stream's send
  window is a connection FLOW_CONTROL_ERROR; the server sends GOAWAY instead of silently ignoring
  it.
- **Cookie jar** — host-only cookies for IPv6 and IPv4 origins are stored and returned; a bracketed
  IPv6 domain literal is validated syntactically without a DNS lookup.
- **HTTP/2 peer GOAWAY** — the server records a peer GOAWAY, answers with GOAWAY(NoError), drains
  queued input for up to 250 ms, and closes without RST. Unknown peer error codes are normalized to
  NoError and never echoed; h2spec 7.1 passes.

- **HTTP/2 client** — a DATA frame on a stream the client never opened, a PUSH_PROMISE, or a
  HEADERS frame on a peer-initiated stream is a connection `PROTOCOL_ERROR` (RFC 9113 Sections
  5.1, 6.6, 8.4). The client advertises `ENABLE_PUSH=0` and caps the completed-response buffer at
  `maxConcurrentStreams`; a hostile server can no longer grow client memory with phantom or
  pushed streams.
- **Client response caps** — a `Body.Text`, `Body.Binary`, or `Body.Stream` installed by a response
  interceptor is checked against `maxResponseBytes` before decoding; a stream is collected chunk by
  chunk and the check fails before appending a chunk that would cross the cap.
- **HTTP/2 client frames** — a header block split across CONTINUATION frames is assembled, and a
  frame interleaved between HEADERS and CONTINUATION is a connection `PROTOCOL_ERROR`. Peer
  SETTINGS and PING floods are bounded at 50 and 20 per 10 seconds; a frame larger than the
  advertised `maxFrameSize`, or a header list larger than `maxHeaderListSize`, is rejected.
- **HTTP/1.1 client** — interim 1xx responses are skipped before the final response, capped at 10;
  bytes left in the reader after a response body fail the request instead of desyncing the next
  keep-alive request.
- **WebSocket client** — a second non-final data frame during a fragmented message is a protocol
  error instead of restarting assembly and discarding the fragments already received.
- **Cookie jar** — bounded to 180 cookies per domain, 4096 bytes per cookie, and 3000 cookies
  total; expired entries are removed first, then the oldest are evicted, and a cookie that does not
  fit is dropped. `CookieJar.inMemory(...)` accepts explicit bounds. A `Domain` attribute that does
  not match the request host, or names a public suffix such as `.com`, is not stored.
- **HTTP/1.1 responses** — HEAD, 204, and 304 responses are bodyless regardless of
  `Content-Length`; duplicate `Content-Length` values, non-numeric status codes, and bytes after a
  body are rejected. Only 301, 302, 303, 307, and 308 are followed; 304 is returned, and redirects
  to a non-HTTP scheme or from https to http are refused.
- **HTTP/2 responses** — a trailer section completes the response with the initial headers and
  body; a server `SETTINGS_ENABLE_PUSH`, an unknown pseudo-header, a pseudo-header after a regular
  field, a duplicate `:status`, or an uppercase field name is a connection error; a zero
  `WINDOW_UPDATE` increment is rejected.
- **HTTP/2 trailers** — trailer `HEADERS` blocks split across `CONTINUATION` frames are assembled
  and validated on the server and client connections. Interleaved or wrong-stream `CONTINUATION`
  sequences are connection protocol errors, a trailer block without `END_STREAM` or with a
  pseudo-header fails the stream or connection with a protocol error, and continuation bytes are
  bounded by `maxHeaderListSize` (RFC 9113 Sections 6.10 and 8.1).
- **HTTP/1.1 transfer coding** — a response carrying both `Transfer-Encoding` and `Content-Length`,
  or a transfer coding other than `chunked`, is rejected with a protocol error instead of trusting
  the ambiguous framing (RFC 9112 Section 6.1).
- **Cookie jar** — common two-level public suffixes such as `co.uk` and `com.au` are rejected; the
  full Public Suffix List is not bundled and the residual is recorded in `SECURITY.md`.
- **HTTP/2 Host parity and scheme-aware default ports** — HTTP/2 request conversion synthesizes
  `Host` from `:authority` when no regular `Host` field is present, rejects duplicate `Host` fields
  and a `Host` that conflicts with `:authority`, and validates the synthesized field through the
  same `Headers.add` path as other fields. Client `Host` generation, HTTP/2 `:authority`, and
  HTTP/1.1 absolute-form `Host` replacement share one scheme-aware default-port rule (`http` 80,
  `https` 443), so `http://host:443` and `https://host:80` retain their explicit ports while true
  scheme defaults are omitted.
- **HTTP/1.1 request `Connection: close`** — the reuse decision now checks the outgoing request's
  comma-separated `Connection` connection-option list case-insensitively, so a request carrying
  `close` (for example `Connection: close` or `Connection: close, foo`) does not reuse the
  connection and closes it after the final response (RFC 9112 Section 9.6); the header stays intact
  on the wire, and response `Connection: close` and HTTP/1.0 keep-alive behavior are unchanged.
- **HTTP/2 connection reuse** — a clean materializing HTTP/2 response now returns the cached
  connection to the pool unless the connection is going away or was removed, instead of opening a
  new connection for each request; the HTTP/1.1 `Connection` header and version rules do not apply
  to HTTP/2 (RFC 9113 Section 8.2.2).
- **`Content-Encoding` list decoding** — the client now collects every `Content-Encoding` field
  value in received order (combining multiple field lines per RFC 9110 Section 5.3), splits each
  value on commas, and decodes the listed codings in reverse applied order on both the materializing
  and streaming paths; `Identity` entries are no-ops and each decode stage is bounded by
  `maxDecompressedBytes`. `Content-Encoding` is removed only when the full list decodes; a present
  `Content-Length` is updated to the decoded byte length for `Body.Text` and `Body.Binary` and
  removed for streaming bodies; every decompressor in a chain is closed on completion, early return,
  callback failure, or stream failure, and a terminal stream failure is cached per stream step.
- **TLS handshake timeout** — the client's TLS handshake, including ALPN negotiation, is now bounded
  by `HttpClientConfig.connectTimeout`; handshake expiry fails with `HttpError.TimeoutError` and
  closes the socket so no TLS channel or pooled connection survives. Non-timeout handshake failures
  keep the `HttpError.NetworkError` shape.
- **SSE error reference** — SSE syntax `ParseError` values now carry `WHATWG HTML §9.2.6` instead of
  `RFC 9111`.

### Build

- **Toolchain** — sbt updated to 2.1.4, and `ThisBuild / ghoulaSbtVersion := "2.1.4"` advances the
  `ghoulaCheckVersions` expectation to match. Workflows pin the sbt runner to 2.1.4 and
  `sbt/setup-sbt` to v1.6.1.
- **Action and tool pins** — `hakimjonas/.github/.github/actions/scala-setup` moved from
  `7e0a1344c78d4fbe441a2fc82598644113ebd51e` to `59207cd94304ddcad0e5f75fe247baa881a9ce71`. The
  Autobahn runner image is pinned to
  `crossbario/autobahn-testsuite:25.10.1@sha256:519915fb568b04c9383f70a1c405ae3ff44ab9e35835b085239c258b6fac3074`,
  and `scripts/run-hpack-vectors.sh` checks out the HPACK test vectors at commit
  `8a1406e7d14bfcb6c046021f13cc15cfb162726d` and verifies `HEAD` against it.

## [1.0.0-alpha.2] - 2026-09

Ecosystem findings from the melian work (`ecosystem-findings-from-melian.md`), items 1-8. Adds a
fourth module: `eru-http-acme`.

### Core (`eru-http-core`)

- Full RFC status registry: every registered status code (1xx-5xx, RFC 9110 plus 102/207/208/226/
  421/422/423/424/425/428/431/451/505/506/507/508/510/511), with `requiredHeaders(426) = {Upgrade}`
  and 205 excluded from body-allowing statuses. 203/206/300/407/408/416 gained their missing reason
  phrases.
- `Response.tooManyRequests(retryAfter: Duration, body)` and a `Retry-After` HTTP-date overload —
  renders non-negative `delay-seconds`, fails on negative delays (RFC 9110 Sections 15.5.14, 14.2).
- `Response.addCookie(cookie)` — appends to `Set-Cookie`, the one field RFC 9110 Section 5.5 exempts
  from list combination, so cookie-issuing middlewares no longer clobber each other.
- Client address mechanism (both surfaces): a typed attributes channel
  (`Request.AttributeKey[A]` + `Request.withAttribute`/`attribute`) and
  `Request.clientAddress: Option[ClientAddress]` carrying the resolved address with its
  provenance (`TcpPeer`, `ProxyProtocol`, `ForwardedFor`).
- `CanEqual` givens next to the comparable value types (`Method`, `StatusCode`, `Port`, `Uri`,
  `HeaderName`, `HeaderValue`, `MediaType`, `Cookie`, `ETag`, `SameSite`, `HttpVersion`,
  `ContentEncoding`, `StatusClass`, `WebSocketCloseCode`) for `-language:strictEquality` consumers.

### Server (`eru-http-server`)

- `Request.clientAddress` is populated for HTTP/1.1 and HTTP/2 requests from the same resolution
  `PerIpGovernor` uses: TCP peer, PROXY-v2-derived, or leftmost-untrusted `X-Forwarded-For` behind
  `trustedProxies` — rate limiting and this surface can never disagree.
- WebSocket pending-handler registry leak fixed: entries are inserted only after the handshake
  validates, claimed before the 101 is written, and reclaimed (`dropPendingFor`) when a wrapping
  middleware discards a marked 101; a bounded registry (`MaxPendingHandlers`) caps pathological
  composition. Covered by the new hostile `PendingHandlerRegistrySpec` (mid-handshake abort bursts).
- `HttpServer.shutdown` doc states the CAS idempotency contract ("safe to call multiple times and
  concurrently").
- Hostile tests run again: sbt 2 forks test JVMs with a clean environment, so `HOSTILE=true` was
  silently ignored; the build now forwards the opt-in flag to forked JVMs.

### ACME (`eru-http-acme`, new module)

- RFC 8555 client (ES256 JWS, embedded-JWK account creation, `kid` references, nonce management
  with badNonce retry, POST-as-GET) producing `TlsConfig` from a persisted PKCS12 keystore.
- HTTP-01 challenge responder (`AcmeHttp01`) as a handler wrapper, plus a redirect helper.
- Provisioner (`AcmeProvisioner.start`) with cached-cert reuse and a renewal-before-expiry daemon
  loop; staging/production/stub directory URLs via `AcmeConfig`.
- Hand-rolled PKCS#10 CSR (SAN via `extensionRequest`) — validated by the JDK's own parser; PEM
  encode/decode; minimal JSON for the protocol. No new external dependencies.

### Dependencies

- Eru bumped to `1.0.0-alpha.1` (was `1.0.0-alpha`), matching the published pairing.

## [1.0.0-alpha] - 2026-09

Initial public release. The library ships in three modules.

### Core (`eru-http-core`)

- Validated HTTP model: `Method`, `StatusCode`, `Uri`, `Port`, `HeaderName`, `HeaderValue`, `Headers`, `Request`, `Response`, `HttpVersion`, `MediaType`, `Body`, `Chunk`, `ChunkStream`, `Bytes`, `Charset`.
- `BodyEncoder` / `BodyDecoder` typeclasses with givens for `String`, `Bytes`, `Unit`, and `Body`.
- HTTP semantics per RFC 9110: method/body validation, required headers, forbidden header combinations, cacheable statuses, and the QUERY method (RFC 10008) — a safe, idempotent method whose request content carries the query, framed like POST with a required `Content-Type`, and the `Accept-Query` response field (RFC 9651 Structured Fields) with client-side discovery.
- RFC 9111 `CacheControl` and `CacheDirective` with parse/serialize round-trips; `ETag` and `HttpDate`.
- RFC 6265 `Cookie` parsing and serialization; RFC 7578 `Multipart` and `Part`.
- `ServerSentEvent` construction, parsing, and serialization.
- `ContentEncoding` (gzip, deflate, brotli) with `Compression` codecs.
- TLS configuration (`TlsConfig`, `TlsVersion`) and `SSLContextFactory`, `SSLSocketChannel`.
- HTTP/1.1 parser and writer with smuggling-class defenses: duplicate `Content-Length`, conflicting `Content-Length`/`Transfer-Encoding`, duplicate `Host`/`Transfer-Encoding`, missing `Host`, and body-bearing safe methods are rejected with 400 before dispatch.
- HTTP/2 (RFC 9113): frame codec, HPACK encoder/decoder, client and server connection state machines.
- WebSocket (RFC 6455): frame parser/writer, handshake, error model.

### Client (`eru-http-client`)

- `HttpClient` with `send` and decoded `execute`, redirect handling, request/response interceptors.
- Connection pooling with per-host limits, pooled buffers and readers, TLS session and HTTP/2 connection reuse.
- `CookieJar` with domain/path matching and expiration.
- Automatic decompression (gzip, deflate, brotli).
- `WebSocketClient` with subprotocol negotiation and connect/handshake timeouts.

### Server (`eru-http-server`)

- `HttpServer` on blocking NIO with one virtual thread per connection; `SO_REUSEPORT` multi-acceptor mode.
- Per-connection timeouts: idle keep-alive bound and Slowloris-defeating header read timeout.
- `Middleware` library: logging, CORS, auth, request IDs, error handling, compression, conditional application.
- Per-IP governance: connection caps, accept-rate and request-rate token buckets with a fail-closed tracked-IP cap.
- PROXY protocol v2 parsing (`Off` / `Optional` / `Required`) with trusted-proxy CIDR allowlisting.
- TLS with ALPN-based HTTP/2 negotiation; graceful shutdown bounded by `gracefulShutdownTimeout`.
- Per-phase socket-level read deadlines: the header phase of every request is bounded by `readHeaderTimeout` and answers 408; the keep-alive gap is bounded by `idleTimeout`.
- PROXY protocol v2 over TLS: the preamble is parsed on the raw socket before the handshake, so a PROXY-emitting LB works with TLS termination at the server.
- WebSocket `closeTimeout` is enforced: a peer that ignores the server-initiated Close is force-closed at TCP level.
- `Middleware.bodyLimit` answers 413 with per-content-type limits before the handler runs.
- Body-stream framing failures (malformed chunk size, forbidden trailer, over-limit chunked bodies) surface as 400 instead of silently truncating; strict path validation is on by default; `HttpServerConfig.edge` ships per-IP governance for edge-exposed deployments.
- systemd watchdog integration (`READY=1`, `WATCHDOG=1`, `STOPPING=1`).
- WebSocket server with a ping/pong watchdog that closes silent peers.

### Tests

The release suite covers unit and integration tests per module, plus an opt-in hostile suite (`HOSTILE=true sbt testAll`) covering request smuggling, slowloris, connection floods, oversized frames, TLS handshake stalls, and rate-limit abuse. Compliance harnesses: Autobahn 247/247, h2spec 145 passed / 1 skipped, HPACK vector suite. See [HOSTILE_TESTING.md](HOSTILE_TESTING.md).

### Security hardening

Request validation runs on the HTTP/2 path as well as HTTP/1.1 (QUERY without `Content-Type` and bodyless-method violations answer 400 on the stream); credentials are stripped on cross-origin redirects per RFC 9110 Section 11.5; absolute-form request targets are normalized per RFC 9112 Section 3.2.2; PROXY v2 payload bounds are enforced; client streaming bodies declare their framing (Content-Length or Transfer-Encoding: chunked). QUERY carries its own matrix: framing edges, 413 size limits, chunked truncation pinning, trailers, 301/302/303/307 redirect semantics with credential hygiene, redirect-budget bounds, streaming bodies, and large-body flow control over HTTP/2. See [SECURITY.md](SECURITY.md) for the advisory cross-check.
