# Security posture

This document is the operator-facing reference for Melian's security surface. Each defense is listed with:

- **Status** — enforced by default, opt-in, or documented gap.
- **Config** — the Melian config field or type that controls it.
- **Defended by** — the always-run or hostile-gated spec that exercises the mitigation.
- **RFC / CVE** — the standards citation or weakness class the defense addresses.

Transport, TLS, HTTP/1.1 framing and timeouts, HTTP/2, compression and decompression limits, generic request and response limits, WebSocket wire/frame/parser limits (including `WebSocketServerConfig.maxMessageSize`), and ACME key material are enforced by `eru-http` and documented in [`../eru-http/SECURITY.md`](../eru-http/SECURITY.md). Its hostile suite is documented in [`../eru-http/HOSTILE_TESTING.md`](../eru-http/HOSTILE_TESTING.md). This file does not duplicate those rows; it records the Melian-level surface and gaps that remain.

---

## Routing and method constraints

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Duplicate template parameter names rejected at compile time and at router build | Enforced | Path template, `PathTemplate.parse` | `CompileErrorSpec`, `RoutingHostileSpec` | — |
| Same-method duplicate routes (identical path or differing only in parameter names) rejected at build | Enforced | `Router.builder...build`, `Router.fromRoutes` | `RouterBuilderSpec`, `RoutingHostileSpec` | — |
| Literal-priority routing with backtracking to parameter branches, method fallback across branches, and combined 405 `Allow` (M1, M27) | Enforced | `RouteTrie.lookup` | `RouterBuilderSpec` (`M27: literal branch backtracks...`, `M27: method mismatch falls back...`), `RoutingHostileSpec` | RFC 9110 §15.5.6 |
| RFC 3986 UTF-8 percent-decoding of path parameters; malformed escapes, invalid UTF-8, `%2F`, and `%5C` answer 400; `+` stays literal (M8) | Enforced | `PathSegmentCodec` | `PathSegmentCodecSpec`, `RoutingHostileSpec` | RFC 3986 §2.1, §3.3 |
| Explicit `Created(..., Some(uri))` preserves the supplied URI; automatic `Created` `Location` re-encodes substituted path parameters as RFC 3986 segments (M5, M8) | Enforced | `Created` response type | `RouterBuilderSpec` (`M5: explicit Created Location...`, `M5: automatic Created Location...`, `M8: automatic Created Location...`) | RFC 9110 §10.2.2 |
| Compile-time body-marker constraints: GET/HEAD/DELETE reject bodies; POST/PUT/PATCH/QUERY require a body marker; at most one body marker per handler (M26); TRACE gap below | Enforced | Handler signature, `RouterBuilder` | `CompileErrorSpec` | RFC 9110 §9 |
| HEAD body stripping with GET status and headers, preserving `Content-Length` and `Content-Type` | Enforced | `Router.toHandler` | `RouterBuilderSpec`, `RoutingHostileSpec` | RFC 9110 §9.3.2 |

## Extraction, bodies, validation, and depth

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Typed extraction markers (`Path`, `Query`, `Header`) with accumulated extraction errors | Enforced | Handler parameter markers | `ErrorSanitizationSpec`, `ProblemDetailsSpec`, `RoutingHostileSpec` | — |
| `Content-Type` validation for `Json`, `Coded`, and `Form`: `MediaType.parse`, case-insensitive media-type matching ignoring parameters, missing or unsupported media type 415, malformed syntax 400; missing `Coded` `Content-Type` does not default to JSON (M7) | Enforced | Request `Content-Type`, body marker | `ContentTypeValidationSpec`, `ErrorSanitizerHostileSpec` | RFC 9110 §8.3, §15.5.6 |
| Missing or empty `Accept` defaults to JSON on negotiating routes; an exact `q=0` range excludes a media type even when a wildcard matches (M3, M4) | Enforced | `Header[Accept]`, `ResponseNegotiation` | `ResponseNegotiationSpec`, `ErrorSanitizerHostileSpec` | RFC 9110 §12.5.1, §12.5.2 |
| Extraction and body errors accumulate in one RFC 9457 response; status 400 when any extraction, parse, decode, or body-missing error exists, 422 only when the body parsed and decoded and every failure is a validation error (M24) | Enforced | `ProblemDetails`, `RequestError.combine` | `ProblemDetailsSpec`, `ErrorSanitizerHostileSpec` | RFC 9457 |
| Production `ErrorSanitizer` default for routers and server entry points: generic extraction messages, cleared `expected`/`actual`, stripped validation `code`, replaced parse/decode details, `unknown/unknown` for a present 415 client media type, `[redacted]` for 406 `Accept`; detailed output requires explicit `ErrorSanitizer.development` (M11) | Enforced (production default); Opt-in (development) | `ErrorSanitizer.production`, `ErrorSanitizer.development` | `ErrorSanitizationSpec`, `ErrorSanitizerHostileSpec` | — |
| `Header[BearerToken]` parse failures never reflect the credential value or its prefix in either sanitizer mode | Enforced | `FromHeader.BearerToken` | `ErrorSanitizationSpec`, `ErrorSanitizerHostileSpec` | — |
| Shared 64-level nesting guard for JSON, XML, and YAML bodies and WebSocket inbound JSON; deeper input returns a typed 400 `application/problem+json` or WebSocket 1003, never a stack overflow (M6) | Enforced | `DepthGuard.MaxDepth` (`64`) | `DepthGuardSpec`, `DepthGuardHostileSpec`, `WebSocketEndToEndSpec`, `WebSocketSseHostileSpec` | — |
| Three-tier `ErrorRenderer` model: endpoint `ErrorRenderer[E]` given, builder-level `errorRenderer`, built-in problem-details 500 fallback | Enforced | `ErrorRenderer[E]`, `RouterBuilder.errorRenderer` | `RouterFeatureSpec`, `RouterBuilderSpec`, `ErrorSanitizerHostileSpec` | — |
| `Strict[Json[A]]` and `Strict[Coded[A]]` reject recovered parse or decode errors | Opt-in | `Strict[...]` marker | `RouterFeatureSpec`, `ContentTypeValidationSpec` | — |
| Default handler-propagated `HttpError` and `PayloadTooLarge` render through the Melian domain-error path as 500 problem+json unless the caller supplies `ErrorRenderer[HttpError]` | Documented gap | `ErrorRenderer[HttpError]` | `ErrorSanitizerHostileSpec` | — |

## Static files

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Base directory resolved at middleware construction (`toRealPath`); missing or non-directory base rejected with `IllegalArgumentException` (M9) | Enforced | `StaticFiles.Config.baseDir` | `StaticFilesSpec`, `StaticFilesHostileSpec` | — |
| Strict symlink fail-closed: file, directory, internal, and dangling symlinks under the base answer 400 without serving outside or target bytes (M9) | Enforced | `StaticFiles.middleware` | `StaticFilesSpec`, `StaticFilesHostileSpec` | CWE-59, CWE-22 |
| Lexical `..` escape answers 400; missing files and directories pass through to the inner handler (M9) | Enforced | `StaticFiles.Config.prefix` | `StaticFilesSpec`, `StaticFilesHostileSpec` | CWE-22 |
| File-size cap checked before read with a bounded read: default 64 MiB; files above the cap answer 413 without bytes (M9) | Enforced | `StaticFiles.Config.maxFileSize` (default `64 * 1024 * 1024`; positive and at most `Int.MaxValue`) | `StaticFilesSpec`, `StaticFilesHostileSpec` | Memory-exhaustion class |
| Conditional precedence: `If-None-Match` is evaluated before `If-Modified-Since`; weak ETag comparison; 304 carries `ETag`, `Cache-Control`, and `Last-Modified`; `Last-Modified` comparisons truncate sub-second mtime (M10) | Enforced | `StaticFiles.Config.etag` | `StaticFilesSpec`, `StaticFilesHostileSpec` | RFC 9110 §13.1.2, §13.1.3, §8.8.3 |
| GET and HEAD served by the static middleware; other methods pass through to the inner handler | Enforced | `StaticFiles.middleware` | `StaticFilesHostileSpec` | — |

## CSRF

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Double-submit cookie with constant-time `MessageDigest.isEqual` comparison; safe methods pass through and issue a token; state-changing methods require matching cookie and header else 403 | Enforced | `Csrf.middleware`, `Csrf.Config` | `CsrfSpec`, `StatefulMiddlewareSpec`, `CsrfHostileSpec` | CWE-352 |
| Safe responses carry the current or newly issued token in `tokenResponseHeader`; cookie defaults are `HttpOnly = true`, `Secure = true`, and `SameSite.Strict` (M13) | Enforced | `Csrf.Config.httpOnly` (default `true`), `tokenResponseHeader` (default `Some("X-CSRF-Token")`), `secureCookie` (default `true`), `sameSite` (default `SameSite.Strict`) | `CsrfSpec`, `StatefulMiddlewareSpec`, `CsrfHostileSpec` | — |
| Readable-cookie opt-in (`httpOnly = false`, `tokenResponseHeader = None`) omits both the `HttpOnly` attribute and the token response header | Opt-in | `Csrf.Config.httpOnly = false`, `Csrf.Config.tokenResponseHeader = None` | `CsrfSpec`, `CsrfHostileSpec` | — |
| Invalid configured `tokenResponseHeader` name/value fails at request time with `HttpError.InvalidResponse` instead of at `Config` construction, and the token is not echoed into the invalid header (M13) | Documented gap | `Csrf.Config.tokenResponseHeader` | `CsrfSpec`, `CsrfHostileSpec` | — |
| Duplicate `__csrf` cookie names use first-match lookup: a duplicate whose first matching value equals the header passes, and a first matching value that mismatches answers 403; matching double-submit pairs are accepted across paths because tokens are not path-bound | Documented gap | `Csrf.Config.cookieName` | `CsrfHostileSpec` | CWE-352 |

## Sessions

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| `InMemorySessionStore` entry cap (default 10,000), lazy expiry on `load`, expiry sweep on `save` at capacity; a full live store `save` fails with `HttpError.NetworkError` (M14) | Enforced | `Session.InMemorySessionStore.maxEntries` (default `10_000`), `nanoTime` | `SessionSpec` | Memory-exhaustion class |
| `Session.Config.maxAge` positive and finite; cookie defaults `secure = true`, `httpOnly = true`, and `SameSite.Lax` | Enforced | `Session.Config.maxAge` (default `24.hours`), `secure`, `httpOnly`, `sameSite` | `SessionSpec`, `StatefulMiddlewareSpec` | — |
| `Session.current` cleanup on success, typed failure, synchronous throw, and escaping defect; lazy cookie issuance; unknown presented id replaced by a fresh id when a session is written | Enforced | `Session.middleware` | `SessionSpec`, `StatefulMiddlewareSpec` | CWE-384 |
| Store `load`, `save`, and `remove` failures fail the request and clear `Session.current`; a failed load does not invoke the handler | Enforced | `Session.SessionStore` | `SessionSpec` | — |
| Direct `InMemorySessionStore.save` does not validate non-positive or non-finite TTL (the middleware validates `Session.Config.maxAge`), and the store concurrency invariant is derived rather than stress-measured (M14) | Documented gap | `InMemorySessionStore.save` | `SessionSpec` | — |

## Rate limiting

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Fixed-window per-key rate limiting; default key is the resolved client address; over-limit answers 429 with digit `Retry-After`; per-process store with the `RateLimitStore` extension point (M12) | Enforced | `RateLimit.Config.limit`, `window`, `keyExtractor`, `store` | `RateLimitSpec`, `StatefulMiddlewareSpec` | — |
| `InMemoryRateLimitStore` hard `maxTrackedKeys` cap (default 65,536): expired windows are evicted first, then new keys at cap fail closed with `Limited` (429 + `Retry-After`); existing tracked windows keep their counts; `nanoTime` is injectable | Enforced | `RateLimit.InMemoryRateLimitStore.maxTrackedKeys` (default `65_536`), `nanoTime` | `RateLimitSpec`, `RateLimitHostileSpec` | Memory-exhaustion class |
| Config validation rejects non-positive `maxTrackedKeys`, `limit`, and `window` and non-finite `window` | Enforced | `RateLimit.Config`, `InMemoryRateLimitStore` | `RateLimitSpec`, `RateLimitHostileSpec` | — |

## OpenAPI and Swagger UI

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Compile-time OpenAPI 3.1 generation; punctuation-distinct `operationId` encoding (`-` as `X2D`, `_` as `X5F`); duplicate resolved `operationId` rejected (M16) | Enforced | `OpenApiSpec.generate` | `OpenApiSpecSpec`, `OpenApiHostileSpec` | — |
| Component registry rejects duplicate component names with different shapes and user components named `FieldError` or `ProblemDetails`; generated specs contain no dangling `$ref` for builtins or unsupported types; nested fields render as `$ref` against the assembled registry (M17) | Enforced | `ComponentRegistry`, `OpenApiSpec.generate` | `OpenApiSpecSpec`, `SchemaGenSpec`, `OpenApiHostileSpec` | — |
| Schema mapping for `Instant`, `BigDecimal`, `Map`, `Set`, `Byte`, and `Float` produces concrete or inline schemas with no dangling refs; `Body`/`Ok[Body]`, `BodyStream`, and `StreamResponse` document open `{}` schemas and wildcard `*/*` content (M17, M23) | Enforced | `SchemaGen`, `StreamResponse`, `BodyStream` | `SchemaGenSpec`, `OpenApiHostileSpec` | — |
| `Header[A]` parameters use the HTTP header name from `FromHeader` with a string schema; `QUERY` operations use the `x-query` path-item field; standard 406, 415, and 426 responses and the M24 `ProblemDetails`/`FieldError` shapes are emitted | Enforced | `SchemaGen`, `OpenApiSpec` | `OpenApiSpecSpec`, `OpenApiHostileSpec` | RFC 10008, RFC 9457 |
| Swagger UI is opt-in middleware (`OpenApiRoutes.middleware`) serving the spec JSON and UI HTML; the UI HTML loads Swagger UI assets from the unpkg CDN URL in `OpenApiRoutes.swaggerHtml` | Opt-in | `OpenApiRoutes.middleware(spec, specPath, uiPath)` | `OpenApiSpecSpec` | — |
| `OpenApiSpec.pathItemField` and `deriveOperationId` call `method.toLowerCase` without `Locale.ROOT`, so a Turkish default locale can change the generated field or id | Documented gap | `OpenApiSpec.pathItemField`, `deriveOperationId` | — | — |
| `X-Melian-Warnings` is attached at runtime by the response pipeline but not documented in generated OpenAPI response headers | Documented gap | — | `OpenApiHostileSpec` | — |

## WebSocket and streaming/SSE bridge

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Compiled WebSocket routes decode and validate inbound messages strictly: malformed JSON, validation failure, and deeper than 64-level JSON close with 1003 (Unsupported Data); a 64-level control succeeds; WebSocket route body markers are rejected at compile time (M6, M21) | Enforced | `WebSocketSession`, `DepthGuard.MaxDepth`, `Router.builder.websocket` | `WebSocketRouteSpec`, `WebSocketEndToEndSpec`, `WebSocketSseHostileSpec`, `CompileErrorSpec` | RFC 6455 §7.4.1 |
| Inbound WebSocket message over `WebSocketServerConfig.maxMessageSize` fails the handler with `WebSocketError.MessageTooLarge`; the server closes uncleanly without a wire Close frame and does not send 1009; the frame parser enforces the cap | Documented gap | `WebSocketServerConfig.maxMessageSize` (default 10 MiB; parser enforced by `eru-http` `WebSocketFrameParserSpec`) | `WebSocketSseHostileSpec` | RFC 6455 §7.4.1 |
| `StreamResponse` and `BodyStream` schema and metadata behavior; `maxRequestSize`, trailer limits, and `responseWriteTimeout` enforcement are delegated to `eru-http`; live protocol matrix covers HTTP/1.1 and HTTP/2 SSE, streaming responses, response trailers, streaming request bodies, request trailers, write timeout, request-size cap, h2c, and TLS ALPN preference (M23) | Enforced | `StreamResponse`, `BodyStream`, `HttpServerConfig.maxRequestSize`, `responseWriteTimeout` | `StreamResponseSpec`, `BodyStreamSpec`, `Http1ProtocolLiveSpec`, `Http2ProtocolLiveSpec`, `OpenApiSpecSpec` | RFC 9112 §7.1.2, RFC 9113 §8.1; wire limits in `../eru-http/SECURITY.md` |
| `EventStream` and `SseBridge` frame responses as `text/event-stream`; typed events are JSON-encoded on one `data:` line; raw `ServerSentEvent` lines stay `data:`-prefixed; `\r\n\r\n` payloads do not create event boundaries; an early client disconnect stops pulls | Enforced | `EventStream`, `EventSource`, `SseBridge` | `RouterBuilderSpec`, `EventSourceSpec`, `Http1ProtocolLiveSpec`, `Http2ProtocolLiveSpec`, `WebSocketSseHostileSpec` | WHATWG HTML §9.2.6 |
| `EventSource` is pull-based with no internal event buffer or buffer cap and no completion or disconnect hook; a source failure terminates the SSE response mid-flight; sources backed by producers must be bounded or self-cleaning (`EventStream.scala`; `DESIGN.md` §9) | Documented gap | `EventStream`, `EventSource` | — | — |
| WebSocket handshake, frame, parser, message-size, and origin limits are enforced by `eru-http` and documented in `../eru-http/SECURITY.md` | Enforced (upstream) | `WebSocketServerConfig` | `eru-http` specs; `WebSocketSseHostileSpec` for the Melian bridge | RFC 6455 |

## Middleware defaults and server entry points

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| `SecurityHeaders` applies HSTS, `X-Frame-Options`, `X-Content-Type-Options`, and `Referrer-Policy` to every response; CSP, CORP, and COOP are opt-in | Enforced | `SecurityHeaders.Config`, `SecurityHeaders.Csp` | `WebsiteMiddlewareSpec` | — |
| `ErrorPages` replaces configured error statuses with HTML pages from disk and falls back to the original response when a page is missing | Opt-in | `ErrorPages.Config.baseDir`, `pages` | `WebsiteMiddlewareSpec` | — |
| `Health` liveness and readiness return plain-text `"ok"` (200) and `"not ready"` (503) | Enforced when composed | `Health.Config.livenessPath`, `readinessPath` | `HealthSpec` | — |
| Production error sanitizer is inherited by server entry points through the router default `ErrorSanitizer.production`; detailed errors require building the router with `ErrorSanitizer.development` | Enforced | `Router.builder.build`, `Router.fromRoutes` | `ErrorSanitizationSpec`, `ErrorSanitizerHostileSpec` | — |
| `MelianServer.start` drain health: `drainAwareHandler` answers 503 `text/plain; charset=utf-8` `"draining"` on GET `healthPath` while draining unless `healthDuringDrain = true`, which leaves the path to the handler; non-GET and non-health requests pass through (live stop limitation in Documented gaps) | Enforced | `ShutdownConfig.gracePeriod`, `healthDuringDrain` (default `false`), `healthPath` (default `/health`) | `StatefulMiddlewareSpec`, `ShutdownDrainHostileSpec` | — |
| `serveWith`, middleware-aware `MelianServer.start`, and `withAcme(acme, config, router, middleware)` compose middleware as `middleware(router.toHandler)`; `withAcme` wraps only the TLS application server and leaves the HTTP-01 challenge listener unwrapped | Enforced | `MelianServer` overloads | `AcmeProvisioningSpec`, `StatefulMiddlewareSpec` | — |
| `MelianServer.AcmeSettings.keyStorePassword` is required and must be non-empty at construction; the `"changeit"` default is removed (M15) | Enforced | `MelianServer.AcmeSettings.keyStorePassword` | `AcmeProvisioningSpec` | — |
| Default plaintext listener and no built-in authentication, CORS, compression, or request logging; compose `eru-http` `Middleware` through `serveWith` or middleware-aware `start` (upstream transport limits in `../eru-http/SECURITY.md`) | Documented gap | `MelianServer` overloads, `HttpServerConfig` | — | — |

---

## Documented gaps

- **TRACE body-marker compile constraint** — the body-marker rules cover GET, HEAD, DELETE, POST, PUT, PATCH, and QUERY, but the public `RouterBuilder` has no `trace` method, so a TRACE compile-error test cannot be written. Owner: final closeout / M20 docs. Trigger: if `RouterBuilder.trace` is added, add the TRACE compile-error test to `CompileErrorSpec`.
- **Locale-dependent `operationId` and method field** — `OpenApiSpec.pathItemField` and `deriveOperationId` use `method.toLowerCase` without `Locale.ROOT`, so a Turkish default locale can change the generated field or id; no test currently measures the locale behavior. Owner: final closeout. Trigger: locale-independent formatting fix with a test.
- **`X-Melian-Warnings` response header** — the header is attached at runtime by the response pipeline but is not documented in generated OpenAPI response headers; `OpenApiHostileSpec` asserts its absence from generated response headers. Owner: final closeout. Trigger: schema update in `OpenApiSpec`.
- **Handler-propagated `HttpError` and `PayloadTooLarge`** — a route whose handler fails with `HttpError` renders through the Melian domain-error fallback as 500 problem+json unless the caller supplies an `ErrorRenderer[HttpError]`; `ErrorSanitizerHostileSpec` asserts both the default and the renderer override. Owner: final closeout. Trigger: renderer mapping.
- **CSRF `tokenResponseHeader` validation** — an invalid configured `tokenResponseHeader` name or value fails at request time with `HttpError.InvalidResponse`, not at `Csrf.Config` construction; `CsrfHostileSpec` asserts the request-time failure and that the token is not echoed into the invalid header (M13). Owner: final closeout. Trigger: Config validation decision.
- **CSRF duplicate cookies and path scope** — `readCookieToken` uses first-match lookup over `Cookie.parseCookie`, and double-submit tokens are not path-bound; `CsrfHostileSpec` asserts the measured first-match and cross-path behavior. Owner: Melian / final closeout. Trigger: reject duplicate `config.cookieName` occurrences or define and document duplicate precedence, and decide whether CSRF tokens are path-bound.
- **Session store TTL and concurrency** — direct `InMemorySessionStore.save` does not validate non-positive or non-finite TTL (the middleware validates `Session.Config.maxAge`), and the store concurrency invariant is derived rather than stress-measured (M14). Owner: final closeout. Trigger: store validation or stress measurement.
- **Intentional timing test** — `Http1ProtocolLiveSpec.scala:149` is the only `Thread.sleep` in Melian sources, a bounded 1500 ms `responseWriteTimeout` stall in the normal suite; `ResourceSnapshot.capture()` in `eru-http` test support uses its own internal settle sleep and is not a Melian timing assertion. Owner: final closeout. Trigger: none (test-only note; cross-reference `HOSTILE_TESTING.md`).
- **WebSocket oversize close code** — the `eru-http` frame parser enforces `WebSocketServerConfig.maxMessageSize` and the server fails the handler with `WebSocketError.MessageTooLarge`, then closes the connection without a wire Close frame; `WebSocketError.MessageTooLarge.suggestedCloseCode` is `Some(1009)` (`MessageTooBig`), but `NativeServerWebSocketConnection.receiveLoop`/`WebSocketServer` does not send it. Measured: server error `MessageTooLarge(47,16)`, client `ConnectionClosed(None, Some("Connection closed after reading 0 of 2 bytes"), false)` with no 1009. Owner: upstream `eru-http`. Trigger: wire `suggestedCloseCode` for `MessageTooLarge` in `NativeServerWebSocketConnection.receiveLoop`/`WebSocketServer`. `WebSocketSseHostileSpec` asserts the measured behavior.
- **`EventSource` buffer and completion lifecycle** — `EventSource` is pull-based with no internal event buffer or buffer cap and no completion or disconnect hook; a source failure terminates the SSE response mid-flight, and sources backed by producers must be bounded or self-cleaning (`EventStream.scala`; `DESIGN.md` §9). Owner: final closeout. Trigger: streaming lifecycle or buffer-cap work (for example an explicit bounded source or cancellation contract).
- **Default server middleware and listener posture** — Melian ships no built-in authentication, CORS, compression, or request logging, and the default `HttpServerConfig` listener is plaintext; compose `eru-http` `Middleware` through `serveWith` or middleware-aware `MelianServer.start`. Upstream transport limits are in `../eru-http/SECURITY.md`; no Melian test asserts these defaults. Owner: final closeout. Trigger: a Melian default-middleware or listener-default change, or a test pinning the default middleware and listener posture.
- **Live drain health during `stop`** — `RunningServer.stop` sets `draining` and calls `HttpServer.shutdown`; `NativeHttpServer.shutdown` closes the listening sockets and active client sockets before draining handler fibers (`eru-http` `NativeHttpServer.scala:1907-1933`), so a live client observes connection reset/EOF and the 503 `healthPath` response is not reachable during `MelianServer` stop. Measured: `isDraining=true`, new socket read empty, existing socket `SocketException: Connection reset`, after stop `isDraining=true`/`isRunning=false`; `ShutdownDrainHostileSpec` tests the production `drainAwareHandler` live by toggling the draining flag and tests the live `start`/`stop` lifecycle. Owner: Melian / upstream `eru-http`. Trigger: keep the listener or active connections answering health 503 during `stop`, or expose a drain-only phase before socket close.
- **Upstream `eru-http` hostile flakes and `sbt shutdown` disconnects** — `H2cHostileSpec` SETTINGS-flood GOAWAY assertion, `H2GoAwayCloseSpec` TLS-close `bad_record_mac Tag mismatch`, and transient `sbt shutdown` cleanup disconnects (main runs `53084928668` attempt 1, `53102962992` attempt 1, PR #76 run `53151227818` attempt 1; all cleared on attempt 2) are not Melian defects and do not weaken any gate. Owner: upstream / CI hygiene. Trigger: recurrence after M20.
- No Melian `MANIFESTO.md` is required (M20 decision).

---

## Running the hostile suite

```sh
HOSTILE=true sbt -batch "melianCore/Test/testFull; melianRouter/Test/testFull; melianOpenapi/Test/testFull; melianServer/Test/testFull; melianTest/Test/testFull"
```

CI runs `sbt shutdown` before and after this command in the `Test Melian hostile suites` step. Without `HOSTILE=true` (or `-Dhostile=true`), hostile specs call `requireHostileMode()` and MUnit reports them as skipped. See [`HOSTILE_TESTING.md`](HOSTILE_TESTING.md) for the spec inventory and conventions.

---

## Reporting a vulnerability

Open a security advisory on the repository rather than a public issue.
