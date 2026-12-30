# Hostile testing guide

This repo includes an opt-in suite of hostile tests: adversarial workloads that
subject the server and client to attack traffic (Slowloris, OOM floods, stream
exhaustion, malformed frames, fast shutdown under load, and related inputs) and
assert survival.

They are gated because they are expensive (many concurrent sockets, sustained
floods, resource snapshotting) and would slow the default development loop.

## Running

Run from the monorepo root:

```bash
# All tests, all modules. The HOSTILE value is forwarded to the forked test JVM.
HOSTILE=true sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull; eruHttpAcme/Test/testFull; eruHttpExamples/Test/testFull"

# Hostile suites in the core, client, and server modules (the CI command)
HOSTILE=true sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull"

# One spec by fully qualified class name
HOSTILE=true sbt 'eruHttpServer/Test/testOnly org.ardaproject.eru.http.server.hostile.SlowlorisAttackSpec'
```

Without `HOSTILE=true`, tests that call `requireHostileMode()` are skipped
(MUnit reports "Skipped", not "Passed"). This keeps the signal honest: a green
normal test run does not imply hostile-suite coverage.

`HOSTILE_TESTING` is read from the forked test JVM's environment by
`HostileTestBase`; `build.sbt` forwards `HOSTILE` through `Test / envVars` and
forwards `-Dhostile` through `Test / javaOptions`. `HostileTestBase` also accepts
`-Dhostile=true`. If a long-running sbt server predates a change to the build's
environment forwarding, restart it with `sbt --client shutdown`.

## Layout

The test tree contains 54 hostile-gated specs (9 core, 36 server, 9 client);
`HostileTestBase` and the client raw-server helpers are support files, not
gated specs.

```
eru-http-core/jvm/src/test/scala/org/ardaproject/eru/http/hostile/
  HostileTestBase.scala              — FunSuite subclass with requireHostileMode() gate
  ResourceSnapshot.scala             — heap/FD/thread counts with GC hint before capture
  H2ContinuationFloodSpec.scala      — CVE-2024-27316 validation
  H2PingFloodSpec.scala              — CVE-2019-9512 validation
  H2RapidResetSpec.scala             — CVE-2023-44487 validation
  H2SettingsFloodSpec.scala          — CVE-2019-9515 validation
  H2StreamExhaustionSpec.scala       — HTTP/2 stream-count and per-stream memory bounds
  H2StreamingWriteHostileSpec.scala  — HTTP/2 streaming write path bounds and stream-state cleanup
  SseParserHostileSpec.scala         — bounded SSE line and event limits under endless streams

eru-http-core/jvm/src/test/scala/org/ardaproject/eru/http/h2/
  H2ClientHostileSpec.scala          — hostile-gated; malformed server frames against the client
  H2ParserHardeningSpec.scala        — hostile-gated; malformed HPACK and frame headers
  RawH2Server.scala                  — raw TLS HTTP/2 server helper for the two specs above

eru-http-server/src/test/scala/org/ardaproject/eru/http/server/hostile/
  AcceptorResilienceSpec.scala           — `Eru.forever` mechanism test and vanish-burst survival pin
  BodyReadTimeoutSpec.scala              — per-read body deadline
  ChunkedTrailerSpec.scala               — chunked request trailer surfacing, limits, pipeline alignment, and 400 rejections
  ClientAddressSpec.scala                — resolved client address from peer, XFF, PROXY v2
  ConcurrentShutdownSpec.scala           — shutdown resource cleanup
  ConnectionFloodSpec.scala              — maxConnections actual bound
  ContentLengthAttackSpec.scala          — concurrent Content-Length OOM and chunked-over-limit
  H2BodyCapSpec.scala                    — HTTP/2 maxRequestSize enforcement
  H2cHostileSpec.scala                   — plaintext h2c preface stalls, PROXY composition, frame defenses, slow consumers, upgrade smuggling
  H2ConcurrentStreamStressSpec.scala     — interleaved streams, flow control, GOAWAY
  H2GoAwayCloseSpec.scala                — peer GOAWAY close path
  H2RateLimitSpec.scala                  — HTTP/2 per-IP request-rate governance
  H2RequestStreamingHostileSpec.scala    — HTTP/2 request-body streaming flood, unconsumed streams, reset flood, and active-stream trailer rejection
  H2StreamingRapidResetSpec.scala        — HTTP/2 rapid-reset budget during active streaming
  H2StreamingResponseSpec.scala          — HTTP/2 streaming response and trailer hostile cases
  Http1ResponseTrailerHostileSpec.scala  — HTTP/1.1 response trailer hostile cases
  IpConnectionLimitSpec.scala            — per-IP concurrent connection cap
  KeepAliveHeaderTimeoutSpec.scala       — keep-alive header deadline and 408
  KeepAlivePipelineSpec.scala            — HTTP/1.1 pipelining via reset()
  ParseErrorResponseSpec.scala           — parse errors answer 400/408 before close
  PendingHandlerRegistrySpec.scala       — WebSocket pending-handler registry cleanup
  ProxyOverTlsH2Spec.scala               — PROXY v2 over TLS with ALPN h2
  ProxyOverTlsSpec.scala                 — PROXY v2 over TLS
  ProxyProtocolIntegrationSpec.scala     — PROXY v2 end-to-end
  ProxyProtocolStallSpec.scala           — stalled PROXY preamble does not park the acceptor
  RateLimitSpec.scala                    — per-IP request rate
  RequestSmugglingSpec.scala             — framing and smuggling rejections
  RequestValidateSpec.scala              — wire Request.validate rules
  ResponseWriteTimeoutHostileSpec.scala  — response write-deadline slow-consumer bounds
  SlowlorisAttackSpec.scala              — Slowloris stall and byte-drip attacks
  StrictPathSpec.scala                   — strict path control-character validation
  TlsHandshakeTimeoutSpec.scala          — TLS handshake deadline
  WebSocketCloseTimeoutSpec.scala        — WebSocket closeTimeout enforcement
  WebSocketOriginSpec.scala              — WebSocket Origin allowlist
  WebSocketPongTimeoutSpec.scala         — ping/pong watchdog and write lock
  XForwardedForSpec.scala                — XFF trusted-proxy resolution for rate limits

eru-http-client/src/test/scala/org/ardaproject/eru/http/client/hostile/
  RawHttp1Server.scala               — raw HTTP/1.1 server helper for client tests
  RawWebSocketServer.scala           — raw WebSocket server helper for client tests
  ClientReuseCleanupHostileSpec.scala — HTTP/1.1 Connection: close variants, HTTP/2 reuse safety, scoped callback-failure cleanup bounds
  CookieJarHostileSpec.scala         — cookie storage bounds and domain/suffix rejection
  ContentEncodingHostileSpec.scala   — long Content-Encoding lists, multi-stage bombs, cleanup bounds
  H2ResponseValidationSpec.scala     — HTTP/2 response pseudo-header and header validation
  Http1ClientHostileSpec.scala       — malformed HTTP/1.1 responses against the client parser
  TlsHandshakeHostileSpec.scala      — stalled TLS handshake deadline, socket close, resource bounds
  TlsProtocolDowngradeSpec.scala     — TLS protocol and cipher downgrade rejection
  TlsHostnameMismatchSpec.scala      — TLS hostname verification mismatch rejection
  WebSocketClientHostileSpec.scala   — malformed WebSocket frames against the client
```

Server-level specs import `HostileTestBase` and `ResourceSnapshot` from the
core test tree. This is enabled by
`dependsOn(eruHttpCore % "compile->compile;test->test")` in the monorepo `build.sbt`.
The two core `h2` specs live outside the `hostile` package but
extend `HostileTestBase` and call `requireHostileMode()` in every test.

## Hostile coverage

Every spec below is hostile-gated: its tests call `requireHostileMode()` and are
skipped unless `HOSTILE=true` or `-Dhostile=true`.

### Core hostile specs

| Spec | Notes |
|------|-------|
| H2ContinuationFloodSpec | CONTINUATION flood capped at `maxHeaderListSize` with GOAWAY(COMPRESSION_ERROR); wrong-stream CONTINUATION rejected with ProtocolError; valid multi-CONTINUATION under the limit succeeds. |
| H2PingFloodSpec | PING flood capped with GOAWAY(ENHANCE_YOUR_CALM); one legitimate keepalive PING is ACKed without GOAWAY. |
| H2RapidResetSpec | Rapid-reset budget capped with GOAWAY(ENHANCE_YOUR_CALM); one legitimate reset is accepted without GOAWAY. |
| H2SettingsFloodSpec | SETTINGS flood capped with GOAWAY(ENHANCE_YOUR_CALM); one legitimate SETTINGS update is accepted without GOAWAY. |
| H2StreamExhaustionSpec | Streams beyond `maxConcurrentStreams` get RST_STREAM(REFUSED_STREAM); per-stream memory overhead is bounded under attack. |
| H2StreamingWriteHostileSpec | Zero-window parked streaming writer pulls once, emits no DATA, stays within heap/thread/FD bounds, cancels cleanly with no RST_STREAM, and leaves zero stream state; 500 sequential completed streams retain no stream state and stay within heap/thread/FD bounds; 500 sequential streaming trailer responses (valid and malformed) retain no stream state and stay within heap/thread/FD bounds. |
| SseParserHostileSpec | Endless `data:` lines without a blank line fail at `maxEventSize=262144` in `Replace` and `Strict` modes with pulls stopped at the limit and heap/thread/FD deltas bounded; oversized lines without a newline fail at `maxLineLength=65536`; an oversized event fails at `maxEventSize=16` with a bounded generator, per-pull and parse-effect Eru `ensure` finalizers run, and pulls stop at the failure. |
| H2ClientHostileSpec | Raw TLS servers drive malformed server behavior at the client: DATA after END_STREAM, HEADERS on a closed stream, RST_STREAM mid-body, split/interleaved CONTINUATION, SETTINGS and PING floods, frame and header-list limits, GOAWAY mid-body and new streams, response trailers including split trailer CONTINUATION, interleaved and wrong-stream sequences, missing `END_STREAM`, pseudo-headers, forbidden fields, 65-field blocks, over-8-KiB blocks, and the header-list cap on whole-body and streaming receive paths, illegal server SETTINGS, WINDOW_UPDATE edges, DATA padding misuse, and unknown frame types. |
| H2ParserHardeningSpec | Malformed HPACK (invalid Huffman padding, EOS symbol, table-size updates, index 0, overflowing prefix) and framing errors (stream 0 frames, reserved bit, unsolicited SETTINGS ACK, ACK storm bound). |

### Server hostile specs

| Spec | Notes |
|------|-------|
| AcceptorResilienceSpec | `Eru.forever` stops on iteration failure (mechanism test); acceptor survives a burst of peers that vanish before socket setup (survival pin). Both tests are hostile-gated. |
| BodyReadTimeoutSpec | Chunked body stalled mid-body is cut by `bodyReadTimeout`; a body trickling faster than the timeout is served normally. |
| ChunkedTrailerSpec | Trailer field consumed with pipelined request aligned; multiple trailers; no trailers; forbidden trailer, 65 trailer fields, over-8-KiB trailer section, pseudo-header trailer field, and malformed chunk size reach the client as 400; repeated valid-trailer requests surface the validated fields through `Request.trailers` in the handler while pipelined follow-ups stay aligned; repeated trailer-flood and malformed-trailer runs (65 fields, over-8-KiB, pseudo-header, forbidden, malformed line) answer 400, expose no `Available` fields, and stay within `ResourceSnapshot` heap/thread/FD bounds. |
| ClientAddressSpec | `Request.clientAddress` for direct peer, trusted XFF leftmost untrusted, all-trusted fallback, untrusted XFF ignored, and PROXY v2 preamble source. |
| ConcurrentShutdownSpec | Shutdown after idle releases resources; shutdown closes idle keep-alive connections; repeated start/shutdown cycles do not leak. |
| ConnectionFloodSpec | Excess connections blocked until slots free; recovery after flood releases; FD count bounded under sustained load. |
| ContentLengthAttackSpec | 200 concurrent Content-Length attackers do not exhaust heap; connection closes after 413; chunked-over-limit answers 400 instead of silently truncating. |
| H2BodyCapSpec | Body exactly at `maxRequestSize` is consumed by the handler's `Body.Stream` and answers 200; DATA above the cap fails the body stream with `HttpError.PayloadTooLarge`, gets `RST_STREAM(ENHANCE_YOUR_CALM)`, and receives no credit for the offending frame; cross-frame accumulation crossing the cap keeps accepted-byte stream and connection credit only and rejects the offending frame; declared Content-Length above the cap is rejected before handler dispatch and DATA. |
| H2cHostileSpec | Stalled 0-23 byte plaintext h2c prefaces are each closed or answered 408 within `readHeaderTimeout` while concurrent h1 and h2c requests succeed within `ResourceSnapshot` bounds; fragmented preface drip within the per-read deadline succeeds, a gap beyond it closes or answers 408, malformed reserved-line bytes answer 400, and repeated mixed h1/h2c traffic stays aligned; PROXY v2 Required rejects preamble-less h2c, Optional replays the 12-byte seed and rejects malformed PROXY frames, Off treats PROXY-looking bytes as bad HTTP within bounds; SETTINGS/PING/RST floods trip the existing budgets with GOAWAY(ENHANCE_YOUR_CALM), frame-size/header-list/stream-exhaustion rejections keep existing errors, malformed trailers and request-size caps keep existing rejection shapes, and a slow h2c consumer under `responseWriteTimeout` closes while a fresh h2c connection succeeds within bounds; upgrade-smuggling attempts never switch protocols or desynchronize pipelined HTTP/1.1. |
| H2ConcurrentStreamStressSpec | 16 interleaved peer streams keep state and flow control consistent; HEADERS with CONTINUATION completes while a reset stream stays Closed; WINDOW_UPDATE changes windows; connection window overflow sends GOAWAY(FLOW_CONTROL_ERROR); stream window overflow sends RST_STREAM(FLOW_CONTROL_ERROR) and keeps the connection. |
| H2GoAwayCloseSpec | Unknown and known peer GOAWAY codes close cleanly and the server answers NoError; peer GOAWAY during the request body closes cleanly; SETTINGS initial-window overflow sends GOAWAY(FLOW_CONTROL_ERROR). |
| H2RateLimitSpec | Within burst returns 200, over-burst returns 429 with headers and no handler call; trusted-proxy XFF subject isolation with connection reuse after 429; below-limit control returns 200 with the handler body. |
| H2RequestStreamingHostileSpec | Request flood with 24 streams queued inside the connection window: no receive-window credit or handler pull while gated, no handler pull loop, bounded heap/thread/FD deltas under `ResourceSnapshot`, clean drain after release, and a fresh request succeeds; unconsumed request streams across two rounds of 70 streams on one connection each return an early 200 then `RST_STREAM(NO_ERROR)` with connection-level credit only, handler finalizers run, no stream `WINDOW_UPDATE`, and a fresh stream succeeds; RST_STREAM flood across active request streams trips the rapid-reset budget with GOAWAY(ENHANCE_YOUR_CALM), stops pulls, runs finalizers, and stays within `ResourceSnapshot` bounds; a single legitimate client RST_STREAM during an active request stream leaves the connection serving; repeated active-stream trailer floods (65 fields, over-8-KiB, pseudo-header, forbidden, missing END_STREAM) reject with `RST_STREAM(PROTOCOL_ERROR)`, expose no `Available` fields, leave a fresh stream usable, and stay within `ResourceSnapshot` bounds; repeated malformed trailer continuation frames (interleaved frame and wrong-stream CONTINUATION) reject with `GOAWAY(PROTOCOL_ERROR)`, expose no `Available` fields, and stay within `ResourceSnapshot` bounds. |
| H2StreamingRapidResetSpec | RST_STREAM flood across active zero-window streaming responses trips `H2ServerConnection.ResetBudget` with GOAWAY(ENHANCE_YOUR_CALM) and closes; pulls stop, no RST_STREAM reply, heap/thread/FD deltas stay bounded; one legitimate mid-stream RST_STREAM is accepted without GOAWAY and the connection keeps serving. |
| H2StreamingResponseSpec | Fourteen hostile streaming cases: zero-window parked writers stay bounded, stop pulling, and shut down within timeout; mid-stream peer RST_STREAM and GOAWAY stop pulls with no RST reply (connection serves another stream after RST; closes after GOAWAY); producer failure after headers sends one RST_STREAM(INTERNAL_ERROR) with empty debug data; content-length overrun and premature end send RST_STREAM(PROTOCOL_ERROR); concurrent-stream frame writes stay parseable with intact payloads; fixed `Body.Text` and `Body.Binary` return 200 controls; shutdown drains streaming handlers forked during the drain and stays bounded; trailer producer failure and defect send one RST_STREAM(INTERNAL_ERROR) with no trailer block; forbidden, invalid, pseudo-header, 65-field, and over-8-KiB generated trailers send one RST_STREAM(PROTOCOL_ERROR) with no partial trailer block; bodyless and declared content-length trailer bodies answer 500 before headers; peer RST/GOAWAY after DATA with a pending trailer producer prevent trailer writes and run the finalizer. |
| Http1ResponseTrailerHostileSpec | Hostile HTTP/1.1 response trailer cases: malformed generated trailers (forbidden, pseudo-header, invalid name/value, 65 fields, over 8 KiB) and producer failure emit no partial trailer block and close the connection; declared contentLength and explicit Content-Length answer 500 before headers without pulling or evaluating; 204/304 trailer bodies answer 500; valid trailer control writes the section after the final zero chunk. |
| IpConnectionLimitSpec | Excess connections from one IP are dropped via TCP close; other IPs unaffected; releasing connections lets new ones through. |
| KeepAliveHeaderTimeoutSpec | Keep-alive header drip beyond `readHeaderTimeout` is cut with 408; silent keep-alive connection is reaped by `idleTimeout`; header-phase stall answers 408 before close on plain and TLS connections. |
| KeepAlivePipelineSpec | 10 pipelined requests and 100 requests in chunked writes with jitter all deliver in order; partial next-request bytes survive `reset()` and complete on the next read. |
| ParseErrorResponseSpec | Invalid method, malformed request line, invalid URI, and invalid header name answer 400; header read timeout answers 408 then closes; a later connection still serves valid requests. |
| PendingHandlerRegistrySpec | Completed WebSocket upgrade claims its entry; mid-handshake aborts do not strand entries; a discarded marked 101 is reclaimed. |
| ProxyOverTlsH2Spec | Required mode PROXY preamble over TLS with ALPN h2 serves an HTTP/2 request; Optional mode plain TLS h2 without a preamble is served through seed replay. |
| ProxyOverTlsSpec | Required mode PROXY preamble over TLS is accepted and served; plain TLS without preamble is rejected; Optional mode replays the peeked ClientHello bytes and serves the plain TLS client. |
| ProxyProtocolIntegrationSpec | Valid preamble accepted and its client IP used for per-IP governance; missing preamble rejected; Optional fallback to TCP peer; Off mode treats preamble bytes as bad HTTP; payload over 1 KB and truncated payload rejected; TLV junk ignored. |
| ProxyProtocolStallSpec | A peer stalling mid-preamble does not starve well-behaved clients. |
| RateLimitSpec | First burst succeeds; excess returns 429 with Retry-After and X-RateLimit headers; 429 keeps the connection alive; a drip at half the sustained rate succeeds. |
| RequestSmugglingSpec | Rejects CL+TE co-presence, duplicate and comma-joined Content-Length, duplicate Host and Transfer-Encoding, QUERY framing conflicts, CRs, bare-LF lines, signed or spaced Content-Length, non-hex chunk sizes, mixed-case duplicate TE, whitespace before colon, and folded Content-Length; accepts OWS-padded Content-Length and chunk extensions; keep-alive alignment rejects the CL+TE prefix without serving the smuggled GET. |
| RequestValidateSpec | HTTP/1.1 without Host returns 400; GET and DELETE with a body return 400; valid GET and POST still work; QUERY without Content-Type returns 400 and valid QUERY works; absolute-form conflicting Host serves the target authority and absolute-form without Host returns 400. |
| ResponseWriteTimeoutHostileSpec | Repeated HTTP/1.1 stalled slow consumers and HTTP/2 zero-window consumers at a 200ms `responseWriteTimeout`: each connection closes (HTTP/2 with GOAWAY(NoError)), handler pulls stop, a fresh request still succeeds, and heap/thread/FD deltas stay bounded under `ResourceSnapshot` after warmup. |
| SlowlorisAttackSpec | 1000 stalled half-requests are closed within `readHeaderTimeout`; legitimate clients stay responsive; byte-drip with gaps beyond the timeout is killed; resources are released after the attack. |
| StrictPathSpec | NUL and bare CR in path return 400; literal `..` and `%00` are accepted byte-faithfully; default config is strict; explicit opt-out accepts NUL; normal path returns 200 under strict mode. |
| TlsHandshakeTimeoutSpec | Stalled partial ClientHello is disconnected within `tlsHandshakeTimeout`; a legitimate client succeeds while another stalls; post-handshake reads are not bound by the handshake timeout. |
| WebSocketCloseTimeoutSpec | Client ignoring the server Close is force-closed within `closeTimeout`; client echoing Close closes cleanly without premature force-close. |
| WebSocketOriginSpec | Allowlisted Origin gets 101; mismatched Origin gets 403; missing Origin gets 403 when an allowlist is configured; default `None` accepts any or missing Origin; multi-entry allowlist matches any entry. |
| WebSocketPongTimeoutSpec | Silent client receives a server Ping within `pingInterval`; Pong reply keeps the connection open; missing Pong triggers Close and TCP close; `pingInterval=None` sends no frame; write lock serializes handler `sendText` with the watchdog Ping. |
| XForwardedForSpec | Trusted TCP peer uses the leftmost untrusted XFF entry as rate-limit subject; untrusted peer ignores XFF; malformed XFF falls back to TCP peer; all-trusted chain falls back to TCP peer; mixed chain uses the leftmost untrusted IP. |

### Client hostile specs

| Spec | Notes |
|------|-------|
| ClientReuseCleanupHostileSpec | HTTP/1.1 request `Connection: close` (plain, mixed-case, comma list `close, x-hop`) on chunked and fixed responses through `send` and `withStreamingResponse` closes the connection and opens a fresh connection for the next request, with a keep-alive reuse control; HTTP/2 mid-response GOAWAY and RST_STREAM fail the scope, remove the connection with a client GOAWAY, and the next request uses a fresh accepted connection, with clean reuse and `Connection: close` header-strip/reuse controls; pre-consumption `withStreamingResponse` callback failure for a test-local `E` and `HttpError` on HTTP/1.1 and HTTP/2 removes the connection, releases the `maxConnections = 1` permit, and 8 repetitions stay within `ResourceSnapshot` heap/thread/FD bounds (observed limits: retained heap after two GC hints, platform threads, Unix FDs). |
| CookieJarHostileSpec | Jar keeps at most 180 cookies per domain with oldest eviction; cookies for an unrelated domain, a public suffix, or a common two-level public suffix are not stored. |
| ContentEncodingHostileSpec | 1000-entry `Content-Encoding` list rejected by `maxContentEncodingStages` before decompression and body pull on `send` and streaming; four-stage nested gzip bomb rejected at `maxDecompressedBytes=65536` with delivered bytes bounded and heap/thread/FD deltas kept within the 32 MiB-style bound; repeated early-return, callback-failure, and mid-chain-failure cleanup runs close every connection and stay within heap/thread/FD bounds; two-stage gzip/deflate control decodes plaintext. |
| H2ResponseValidationSpec | Rejects duplicate or missing `:status`, unknown pseudo-header, pseudo-header after a regular header, and uppercase header name; whole-body and scoped streaming reject malformed trailers (pseudo-header, missing `END_STREAM`, interleaved or wrong-stream `CONTINUATION`, oversized header block, second final headers, forbidden fields, 65 fields, over-8-KiB blocks) with `ProtocolError` and remove the connection with GOAWAY. |
| Http1ClientHostileSpec | Malformed HTTP/1.1 responses: absurd or missing chunked termination, oversized trailers, 65 trailer fields, over-8-KiB trailer sections, truncated Content-Length, bytes after body, 1xx skipping and flood bound, bodyless HEAD/204/304 reuse, duplicate Content-Length, obs-fold, invalid header names, status-line limits and numeric validation, chunk extensions, forbidden trailers, `Connection: close` with short body, redirect scheme/host and Location validation, CL+TE conflict, and non-chunked transfer coding. |
| TlsHandshakeHostileSpec | 10 stalled TLS handshakes per protocol (HTTP/1.1 and HTTP/2 ALPN) at `connectTimeout = 200 ms`: each fails near the deadline with `HttpError.TimeoutError` naming the host and configured duration, the server observes each client close, the same client still serves a working TLS request, and heap/thread/FD deltas stay within bounds (`ResourceSnapshot` limits: retained heap after two GC hints, platform threads, Unix FDs; timing includes forked-JVM scheduling spread); zero, negative, and infinite `connectTimeout` values are rejected at construction. |
| TlsProtocolDowngradeSpec | Real TLS handshakes: TLS 1.3-only server rejects TLS 1.1; weak CBC cipher rejected by the allowlist. |
| TlsHostnameMismatchSpec | Matching `localhost` cert succeeds under trust-all plus `verifyHostname = true`; wrong-host cert fails the TLS handshake and the handler does not run. |
| WebSocketClientHostileSpec | Fragmented message over `maxMessageSize` fails before the fragment is read; second non-final data frame mid-fragmentation is a protocol error; inbound frame over `maxFrameSize` is bounded by `maxMessageSize`; interleaved control frame resumes assembly; invalid close code, non-UTF-8 close reason, and masked server frame are rejected. |

## Related contract and security specs

These specs exercise streaming, protocol, and security contracts related to the
hostile work. The Gate column states whether the normal eru-http test run runs
them or whether they require `HOSTILE=true`. The hostile-gated specs in this table also appear in the hostile coverage tables above.

| Spec | Module / package | Gate | Notes |
|------|------------------|------|-------|
| H2BodyCapSpec | server `server.hostile` | Hostile-gated | HTTP/2 `maxRequestSize` cap over pull-driven request streams: exact-cap consumption, body stream `PayloadTooLarge` on overflow, RST_STREAM, no credit for the offending frame, accepted-byte credit only, declared Content-Length rejection before dispatch. |
| H2StreamingRapidResetSpec | server `server.hostile` | Hostile-gated | HTTP/2 rapid-reset during active streaming responses: GOAWAY(ENHANCE_YOUR_CALM) at the reset budget, pulls stop, no RST_STREAM reply, bounded resources; a single legitimate mid-stream reset is accepted. |
| H2StreamingResponseSpec | server `server.hostile` | Hostile-gated | Fourteen HTTP/2 server streaming hostile cases: zero-window parked writers bounded and bounded shutdown; mid-stream RST/GOAWAY stop pulls with no RST reply; producer failure sends one RST_STREAM(INTERNAL_ERROR) with empty debug; content-length overrun/premature send RST_STREAM(PROTOCOL_ERROR); concurrent-stream frame serialization; fixed `Body.Text`/`Body.Binary` 200 controls; shutdown drains handlers forked during the drain within the bound; trailer producer failure/defect, malformed generated trailers, bodyless and content-length trailer rejection, and peer RST/GOAWAY with a pending trailer producer. |
| Http1ResponseTrailerHostileSpec | server `server.hostile` | Hostile-gated | HTTP/1.1 response trailer hostile cases: malformed generated trailers (forbidden, pseudo-header, invalid name/value, 65 fields, over 8 KiB) and producer failure emit no partial trailer block; declared contentLength and explicit Content-Length answer 500 before headers without pulling or evaluating; 204/304 trailer bodies answer 500; valid trailer control writes the full section. |
| Http1HeadSpec | server `server` | Always-run | HTTP/1.1 HEAD writes headers only with GET framing for `Body.Text`, `Body.Binary`, fixed and chunked `Body.Stream` (zero pulls), and `Body.StreamWithTrailers` (zero pulls, zero trailer evaluations); declared-length trailer bodies keep the 500 rejection with zero pulls/evaluations; handler/validation 500, 400 validation, 413, and 429 HEAD responses suppress bodies; HEAD-then-GET reuses a keep-alive connection. |
| H2RateLimitSpec | server `server.hostile` | Hostile-gated | HTTP/2 429 shape, XFF subject isolation, connection reuse after 429. |
| H2RequestStreamingHostileSpec | server `server.hostile` | Hostile-gated | HTTP/2 request flood without handler consumption, unconsumed request streams with early responses and RST_STREAM(NO_ERROR) plus credit/finalizer/state cleanup across two rounds, RST_STREAM flood across active request streams tripping GOAWAY(ENHANCE_YOUR_CALM), a single legitimate request-stream reset surviving, active-stream trailer floods rejected with RST_STREAM(PROTOCOL_ERROR) and no `Available` fields, and repeated malformed trailer continuation frames rejected with GOAWAY(PROTOCOL_ERROR) within `ResourceSnapshot` bounds. |
| H2ResponseHeadersSpec | server `server` | Always-run | Connection-specific HTTP/2 response fields filtered before HPACK; only exact `te: trailers` preserved; duplicate allowed headers preserved in order; Content-Length preserved on fixed responses; `Response.withSSE` streams 200 with forbidden headers filtered; HTTP/1.1 headers unchanged. |
| ResponseFramingSpec | server `server` | Always-run | HTTP/1.1 response framing derived from the body: handler-set `Content-Length` on a stream without a declared length, mismatched, duplicate, malformed, and conflicting framing answer 500; matching fixed, chunked, and empty framing arms preserved. |
| ServerResponseValidationSpec | server `server` | Always-run | HTTP/1.1 handler response validation: body on 204, missing `Location` on 201, missing `Allow` on 405, and `Content-Length` plus `Transfer-Encoding` answer 500 with valid framing; valid 204, 201 with `Location`, 405 with `Allow`, 200, and keep-alive after 500 preserved. |
| ClientResponseValidationSpec | client `org.ardaproject.eru.http.client` | Always-run | Client parse-path validation on raw HTTP/1.1 and HTTP/2 responses: missing `Location` on 201, missing `Allow` on 405, body on 204, and `Content-Length` plus `Transfer-Encoding` fail with `HttpError.InvalidResponse`; valid 201 with `Location`, 204/304 with `Content-Length` and no body, and 200 responses pass. |
| BodyStreamContractSpec | server `server` | Always-run | Server chunked request body streams: clean consumption keeps keep-alive; untouched, partial, and failed streams force `Connection: close`; handler status and body preserved. |
| ChunkStreamContractSpec | core `org.ardaproject.eru.http` | Always-run | Typed `ChunkStream.pull` errors, sticky terminal failures, clean end, cumulative cap, framing failures, and `Body.Stream` propagation. |
| ResponseReaderSpec | core `org.ardaproject.eru.http` | Always-run | Public bounded response reader: seed bytes, bodyless HEAD/204/304, Content-Length and chunked caps, read timeouts, `reset()`, and additive fixed streaming: headers-only parse without body read, bounded incremental pulls, no read past the declared length, over-cap rejection before allocation, truncation failure caching, and fixed pull timeout. |
| CompressionStreamSpec | core `org.ardaproject.eru.http` | Always-run | Incremental `compressChunks`/`decompressChunks`: split input, incremental output, exact caps, bombs, concatenated gzip, trailing/corrupt/truncated input, identity, close semantics. |
| ServerSentEventStreamSpec | core shared `org.ardaproject.eru.http` | Always-run | Incremental `parseChunks`: split frames and UTF-8, charsets, line endings, failure mapping, early stop, agreement with `parse`/`parseStream`. |
| HttpClientStreamingSpec | client `org.ardaproject.eru.http.client` | Always-run | Scoped streaming responses: HTTP/1.1 headers-first chunked and fixed Content-Length delivery and cleanup; HTTP/2 headers-first delivery with 1xx and split headers, flow-control credit, single-frame and split trailers, pre-use and during-stream caps, headers/per-pull/send-fiber timeouts, early-return/abort/failure cleanup and fresh connections, clean reuse, redirects, interceptors, decompression, HTTP/2 request `Body.Stream` rejection, and HTTP/2 server streaming/SSE 200 delivery through the scoped client. |
| ResponseWriteTimeoutSpec | server `server` | Always-run | HTTP/1.1 chunked and fixed slow-consumer write timeouts, healthy SSE idle gaps longer than `responseWriteTimeout` on HTTP/1.1 and HTTP/2, HTTP/2 send-window timeout with GOAWAY(NoError), stalled HTTP/2 frame write timeout, and bounded shutdown interaction on both protocols. |
| H2RequestStreamingSpec | server `server` | Always-run | HTTP/2 pull-driven request-body streaming: incremental upload, handler pull and receive-window replenishment on pull only, declared Content-Length metadata and mismatch rejection, early response with RST_STREAM(NO_ERROR) and connection credit return, clean consumption with connection reuse, client RST cleanup and finalizers, interleaved concurrent request streams, validated request trailers and invalid-trailer rejection, declared over-cap precheck, and full-duplex streaming response while request DATA arrives. |
| H2StreamingSpec | server `server` | Always-run | HTTP/2 server streaming over TLS ALPN `h2`: incremental `Body.Stream`, `Response.sse`, and `Response.withSSE` delivery; `Body.StreamWithTrailers` DATA plus trailing HEADERS with END_STREAM, HEAD/204/304 and content-length trailer handling, trailer producer failure/defect, malformed generated trailers, mid-stream RST/GOAWAY with a pending trailer producer, concurrent trailer streams, and bounded shutdown; raw frame order, HEADERS without END_STREAM, DATA, and END_STREAM; HEAD/204/304 bodyless handling; pre-header 500 mapping; post-header producer failure as one RST_STREAM(INTERNAL_ERROR); mid-stream RST/GOAWAY; concurrent-stream frame integrity; graceful shutdown with active and zero-window parked streams. Plaintext h2c coverage lives in `H2cServerSpec` and `H2cHostileSpec`. |
| H2cServerSpec | server `server` | Always-run | Plaintext prior-knowledge h2c: coexistence with HTTP/1.1 GET/POST on one listener, fragmented and single-write prefaces, `PRI / HTTP/1.1` staying HTTP/1.1, malformed/truncated preface bounds, full-preface-without-SETTINGS close within `readHeaderTimeout`, plaintext peer GOAWAY with one `GOAWAY(NoError)` and clean close, `enableHttp2 = false` 400 rejection, PROXY v2 Required/Optional/Off composition, per-IP 429 and connection permit release, bounded shutdown with active and idle h2c connections, shared streaming/trailer/HEAD/bodyless/maxRequestSize/responseWriteTimeout stack behavior, and non-upgrade of `Upgrade: h2c`/`HTTP2-Settings` requests. |
| H2cHostileSpec | server `server.hostile` | Hostile-gated | Stalled truncated h2c prefaces with concurrent h1/h2c service and bounded resources; fragmented preface timing, malformed reserved-line 400, repeated mixed traffic; PROXY v2 Required/Optional/Off hostile interaction; SETTINGS/PING/RST budgets, frame-size/header-list/stream-exhaustion errors, malformed trailer and request-cap rejections, slow-consumer recovery within `ResourceSnapshot` bounds; upgrade-smuggling attempts that stay on HTTP/1.1. |
| SSLSocketChannelReadSpec | core `org.ardaproject.eru.http` | Always-run | Coalesced final data and close-notify, separated records, clean close-notify EOF, partial-record EOF. |
| H2ServerConnectionSpec | core `h2` | Always-run | Preface, frame bounds, header-list cap, response header filtering, split response HEADERS/CONTINUATION header blocks between the peer max frame size and 64 KiB, trailer writer frame order and END_STREAM/END_HEADERS placement, trailer producer failure RST_STREAM(INTERNAL_ERROR), malformed generated trailer RST_STREAM(PROTOCOL_ERROR), content-length trailer rejection with direct-caller stream and inbound-body removal plus connection credit return, split trailer HEADERS/CONTINUATION assembly and rejections, incoming request trailer validation with shared limits, GOAWAY, SETTINGS overflow. |
| H2IntegrationSpec | client `client` | Always-run | HTTP/2 GET/POST, empty bodies, multiple requests, compressed response, response cap, split request and response HEADERS/CONTINUATION header blocks between the peer max frame size and 64 KiB, Host synthesized from `:authority` when absent, invalid handler responses answering 500 while valid 201/204 pass; scoped HTTP/2 streaming GET/POST/large responses, bodyless HEAD/204/304, compressed streaming, request and response interceptors seeing `Body.Stream`, end-to-end `Body.StreamWithTrailers` delivery with intact body, hidden trailers, and connection reuse, and unchanged whole-body `send`/`execute`. |
| H2ValidationSpec | examples `org.ardaproject.eru.http` | Always-run | HTTP/2 wire validation: QUERY Content-Type, GET body, `:path` control characters, `:scheme`, Host synthesis from `:authority`, matching explicit Host, conflicting Host/`:authority`, and duplicate Host rejection. |
| HttpClientRedirectSpec | client `client` | Always-run | 303 method becomes bodyless GET with content headers removed; GET/HEAD retention; cross-origin credentials and content headers; 307/308 replay. |
| HttpClientSpec | client `client` | Always-run | QUERY redirects, credential stripping on cross-origin redirects, Host generation and scheme-aware default ports, HTTP/2 `:authority` formatting, cookie jar, decompression. |
| TlsHardeningSpec | core `org.ardaproject.eru.http` | Always-run | Protocol and cipher parameters, AEAD allowlist, DRBG SecureRandom, unknown cipher rejection. |
| PostQuantumKeyExchangeSpec | core `org.ardaproject.eru.http` | Always-run | X25519MLKEM768 default offer, pinned handshake, classical fallback, unknown named-group rejection. |
| CoreTypesSpec | core shared `org.ardaproject.eru.http` | Always-run | Method, status, header, URI builder validation boundaries, request/response validation, QUERY semantics. |
| UriParserSpec | core shared `org.ardaproject.eru.http` | Always-run | URI parsing and `parseEither` parity, path/query/fragment character and percent-encoding validation with the path control-character exception, IPv6 and authority rules, code-point query-parameter encoding, and resolution. |
| HttpParserSpec | core `org.ardaproject.eru.http` | Always-run | Request/response framing, Content-Length bounds, absolute-form Host with scheme-aware default ports, header syntax rejections, chunk sizes. |
| MiddlewareSpec | server `server` | Always-run | CORS CR/LF rejection, auth, error mapping, compression, body limits. |
| PerIpGovernorSpec | server `server` | Always-run | Connection cap, accept-rate and request-rate buckets, fail-closed tracked-IP cap, concurrency. |
| ProxyProtocolSpec | server `server` | Always-run | PROXY v2 frame parsing, invalid/oversize/truncated rejection, signature bytes, already-peeked bytes. |
| WebSocketHandshakeSpec | core `websocket` | Always-run | Upgrade validation (Host, GET, version, key), accept computation, subprotocols. |
| WebSocketClientConfigSpec | client `client` | Always-run | `WebSocketClientConfig` defaults and `highThroughput` keep 30s connect/handshake timeouts; positive finite values are accepted; zero, negative, and infinite values for either field throw `IllegalArgumentException` naming the field, `must be a positive finite duration`, and the value. |
| WebSocketFrameParserSpec | core `websocket` | Always-run | Mask, RSV, opcode, control-frame, payload-size, UTF-8, fragmentation and large-message parsing rules. |
| CompressionSpec | core `org.ardaproject.eru.http` | Always-run | Whole-buffer and materializing stream compression/decompression, decompression bomb limits, limit boundaries. |
| ResponseSizeLimitSpec | client `client` | Always-run | `maxResponseBytes` and `maxDecompressedBytes` for raw, decompressed, streamed, and interceptor bodies (interceptor bodies cover `Body.Text` and `Body.Stream`, including under-cap decode, exact-cap acceptance, and over-cap failure). |
| ConnectionPoolSpec | client `client` | Always-run | Scheme-separated pool keying, release/reuse, removal closes connection, per-connection buffer and reader reuse, per-host accounting across schemes, shutdown behavior. |
| HttpClientPoolingSpec | client `client` | Always-run | Connection reuse, per-host and global connection limits, concurrent and mixed-host load, shutdown cleanup. |
| RefContentionStressSpec | client `client` | Always-run | Ref acquire/release contention stress under concurrent load. |

## Writing new hostile tests

1. Extend `HostileTestBase`:

   ```scala
   import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}

   class MyAttackSpec extends HostileTestBase {
     test("some attack") {
       requireHostileMode()  // Must be the first line in the test body
       // ... actual hostile workload ...
     }
   }
   ```

2. Always call `requireHostileMode()` before any setup. Otherwise the test runs
   under the default test run and slows the dev loop.

3. Prefer exact assertions (specific stream IDs, specific byte counts) over
   "more than X%" thresholds. A hostile test that tolerates 10% attack success
   is not a hostile test.

4. When measuring resources with `ResourceSnapshot`:
   - Capture `baseline` after a warmup round so JIT and class-init noise is out.
   - Sleep briefly after the attack completes so virtual threads unwind before
     the `after` snapshot.
   - Bound heap assertions in MB, not bytes. Expected tolerance is `<50MB`
     over an attack, not `<1024`.

5. Tests that observe network behavior at the byte level build raw
   `java.net.Socket` connections in dedicated threads. Do not use
   `SimpleHttpClient` for attack traffic; it abstracts away the misbehavior the
   test exercises.

## CI integration

The hostile suite runs in the monorepo `.github/workflows/ci.yml` `build` job:

- The `Test eru-http` step runs the normal test suites for `eruHttpCore`,
  `eruHttpClient`, `eruHttpServer`, `eruHttpAcme`, and `eruHttpExamples`.
- The `Test eru-http hostile suites` step runs
  `HOSTILE=true sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull"`.
- The `Validate eru-http documentation` step runs
  `sbt -batch "eruHttpDocs/mdoc; eruHttpDocs/docsCopyRoot"` and checks drift with
  `git diff --exit-code -- eru-http/SECURITY.md eru-http/CHANGELOG.md eru-http/MANIFESTO.md eru-http/HOSTILE_TESTING.md`.

The h2spec and Autobahn harnesses are retained under `scripts/` and `autobahn/`
and run locally; they are not part of the monorepo CI in this increment.

Local runs use the explicit `eruHttp...` commands above; without `HOSTILE=true`
the hostile-gated tests are skipped.
