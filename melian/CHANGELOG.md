# Changelog

All notable changes to this project are documented here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- Melian security and hostile-testing baseline (M20): `SECURITY.md` records the Melian-level security surface and tracked gaps in the `eru-http/SECURITY.md` row format, `HOSTILE_TESTING.md` documents the opt-in suite, new `HOSTILE=true` specs cover symlinks and traversal, deep payloads, rate-limit key floods, sanitizer and credential reflection, CSRF, route conflicts, OpenAPI, WebSocket and SSE, and shutdown and drain, and `.github/workflows/ci.yml` adds one `Test Melian hostile suites` step after `Test Melian`; no production behavior or API change.
- Pull-driven request streaming through the `BodyStream` request-body marker: a handler parameter of type `BodyStream` receives the upstream `Body` and `InboundTrailers` handle with `chunks: Eru[Nothing, ChunkStream]`, `trailers`, `mediaType`, and `contentLength`, without buffering, `Content-Type` validation, parsing, or decoding. Request trailers follow upstream `InboundTrailers.State` semantics (`Unavailable` until the handler pulls `chunks` to clean `None`, then `Available(fields)`, with `Available(Nil)` for fixed-length and bodyless requests and `Failed(error)` after a failed pull); `eru-http` enforces `maxRequestSize`, HTTP/2 flow control, and `TrailerLimits.default` (64 fields, 8 KiB). Stopping early discards the connection as upstream specifies. Handlers may declare at most one request-body marker among `Json`, `Coded`, `Form`, and `BodyStream`; the macro rejects multiple markers at compile time with a `MacroErrors` message that lists the markers and suggests a fix (M26).
- `StreamResponse` is a first-class 200 OK streaming response wrapper with `chunks: Eru[Nothing, ChunkStream]`, optional `mediaType` (becomes `Content-Type` when present), optional `contentLength` (`Some` writes fixed-length framing, `None` writes chunked framing), and optional `trailers` (`Some` requires `contentLength = None`; upstream `eru-http` validates fields with `TrailerLimits.default` of 64 fields and 8 KiB). Chunk and trailer producer failures occur after response headers, and wrapper construction and route encoding do not pull or buffer `chunks`. SchemaGen and OpenAPI document the response as open `*/*` content with schema `{}` and omit the conditional 406; `Ok[Body]` and raw `Body` remain the open-schema escape hatch.
- Middleware-aware `MelianServer.start(config, router, middleware)`, `start(config, router, middleware, shutdown)`, and `withAcme(acme, config, router, middleware)` overloads compose `middleware(router.toHandler)` matching `serveWith`, while existing signatures remain source compatible. `start` keeps the drain-health check outside the composed handler, and `withAcme` wraps the TLS application server only and leaves the HTTP-01 challenge listener unwrapped.
- Live protocol matrix in `melian-server` tests covers HTTP/1.1 and HTTP/2 SSE (`EventStream`), streaming responses (`StreamResponse`), response trailers, streaming request bodies (`BodyStream`) and request trailers, `responseWriteTimeout` close and recovery, and `maxRequestSize` cap behavior. Plaintext listeners serve prior-knowledge h2c alongside ordinary HTTP/1.1 while `Upgrade: h2c` remains HTTP/1.1; TLS listeners prefer ALPN `h2` with `http/1.1` fallback, and `enableHttp2 = false` disables HTTP/2 on both. HTTP/3 remains out of scope. `DESIGN.md` and `README.md` document the protocol matrix and transport limits.
- Composite error accumulation: path, query, and header extraction errors and body pipeline errors render together in one RFC 9457 problem-details response through `RequestError.Composite`. Extraction entries come first with `in`, `field`, and `detail`; body entries carry `in: "body"` and a `stage` (`parse`, `decode`, `validation`, `body_missing`, `unsupported_media_type`). Responses answer 400 when any extraction, parse, decode, or body-missing error exists, and 422 only when the body parsed and decoded and every failure is a validation error.
- Router path parameters are percent-decoded as UTF-8 per RFC 3986 before
  `FromPathSegment[T]` extraction, and `+` stays a literal plus. Malformed escapes, invalid UTF-8,
  and encoded path separators (`%2F`, `%5C`) answer 400 path extraction errors. Automatic `Created`
  Location derivation re-encodes substituted path parameters as RFC 3986 path segments.
- **Monorepo import** — Melian is imported into `arda-scala` under `melian/` with packages under
  `org.ardaproject.melian`, coordinates under `org.ardaproject`, and version `1.1.0-alpha.2`. The
  monorepo `eruHttpCore`, `eruHttpServer`, `eruHttpAcme`, `eruHttpClient` (Test), `sarati`,
  `rumilParsers`, and `valarCore` projects replace the external Arda dependencies, and the shared
  munit 1.3.7 replaces munit 1.3.6. The server middleware uses eru-http's `Cookie.of` and
  `ETag.of` APIs. The six Melian projects use the strict scalafix configuration, and
  `melianDocCoverage` enforces the scaladoc coverage ratchet.
- `Csrf.Config` adds `httpOnly` (default `true`) and `tokenResponseHeader` (default
  `Some("X-CSRF-Token")`). Safe responses carry the current or newly issued token in that header
  for single-page app clients, and `httpOnly = false` with `tokenResponseHeader = None` is the
  readable-cookie mode.

### Changed

- `MelianServer.AcmeSettings.keyStorePassword` is required and the `"changeit"` default is removed; empty or whitespace-only values are rejected with `IllegalArgumentException` at construction, and `withAcme` forwards the caller-supplied password to `AcmeConfig`.
- Error sanitization is production-safe by default for `Router.builder...build`, `Router.fromRoutes`, and server entry points: production replaces extraction messages with generic source messages, clears extraction `expected` and `actual` while keeping `source` and `field`, replaces parse and decode details, strips validation `code` while keeping `path` and `message`, replaces a present client media type with `unknown/unknown` in 415 responses while keeping `expected`, replaces the `Accept` header with `[redacted]` in 406 responses while keeping `supported`, and recurses into `Composite` body errors. `ErrorSanitizer.development` is an explicit opt-in value rather than an implicit given; pass `build(using ErrorSanitizer.development)` or `fromRoutes(routes)(using ErrorSanitizer.development)` for detailed diagnostics.
- Request `Content-Type` validation for `Json[A]`, `Coded[A]`, and `Form[A]` parses the header with `MediaType.parse`, matches the declared media types case-insensitively with parameters ignored, and requires the header on non-empty bodies. Missing or unsupported media types answer 415; malformed syntax answers 400; a missing `Coded[A]` `Content-Type` no longer defaults to JSON.
- `MelianTestKit.post`, `put`, `patch`, and `query` send `Content-Type: application/json` unless the caller supplies a `Content-Type` header, and `postForm` sends `Content-Type: application/x-www-form-urlencoded`.
- **License** — moved from GPL-3.0-or-later to LGPL-3.0-or-later across the source tree,
  build metadata, and documentation. LGPL keeps the copyleft protection of the source while
  permitting applications to link and use the framework without license obligations on
  application code.
- The five published Melian POMs (`melian-core`, `melian-router`, `melian-openapi`,
  `melian-server`, and `melian-test`) carry module-specific `description` values instead of the
  monorepo description. `melianDocTool` tests run with `Test / fork := true`, and
  `docs/MIGRATION.md` distinguishes munit library-module tests from ScalaTest docTool tests,
  both forked (M22).
- Documentation reconciliation (M18): `DESIGN.md`, `README.md`, `ROADMAP.md`, and this changelog
  now describe the implemented method constraints (`isSafe`/`isIdempotent`/`isCacheable` include
  `QUERY`, and no non-existent method predicates are named), `Json[A]`/`Coded[A]`/`Form[A]`/
  `BodyStream` body rules, M24 composite error shape and status rule, M11 sanitizer scope,
  M3/M4 `Accept` negotiation, M8 path decoding, M5 `Created` Location behavior, M9/M10
  `StaticFiles` behavior, M12 rate-limit hard cap, M13/M14 request-time header validation and
  direct-TTL/concurrency notes, M16/M17 OpenAPI mappings and component rules, M23 protocol and
  streaming behavior, `Health` plain-text responses, and `RateLimit` ownership. `ROADMAP.md`
  records the verified `v1.1.0-alpha.2` release: annotated tag `v1.1.0-alpha.2` (tag object
  `9efd3c00f85097244d3ec2a648abebbdb22a3679`) on commit
  `16f2af4c33078593e574fa19c933364862765ba0`, release workflow run `52309182561`, 21 published
  Maven Central artifacts including the five Melian modules, archived `hakimjonas/*`
  repositories, and no dual publishing. Scaladoc comments in `Markers.scala`,
  `ErrorRenderer.scala`, and `ErrorSanitizer.scala` were corrected to match code; no executable
  code or tests changed.

### Fixed

- The doc coverage gate removes the stale `Equality.scala` entry from `doc-coverage.json`, closes the `Files.walk` stream in `DocCoverage`, and formats the coverage summary with `Locale.ROOT` so the decimal separator is always a dot; `README.md` describes the per-file ratchet baseline and exemptions (M19).
- JSON, XML, and YAML request bodies and WebSocket inbound messages enforce one shared 64-level
  nesting limit iteratively over the parsed ASTs. Deeper inputs return typed decode failures (HTTP
  400 `application/problem+json`; WebSocket rejection closing with 1003) and never a
  `StackOverflowError`.
- OpenAPI 3.1 generation documents `Header[A]` parameters with the HTTP header name from
  `FromHeader` and a string schema instead of the Scala type name and object schema, emits `QUERY`
  operations under the `x-query` path-item extension field, converts only `:name` path segments to
  `{name}` so literal colons stay intact, adds conditional 406 (`Not Acceptable`), 415 (`Unsupported
  Media Type`), and 426 (`Upgrade Required`) standard responses, updates the `ProblemDetails` and
  `FieldError` components to the unified extraction and body error entries, derives
  punctuation-distinct `operationId` values (`-` as `X2D`, `_` as `X5F`), and rejects duplicate
  resolved `operationId` values with `IllegalArgumentException`.
- OpenAPI schema generation maps unsupported and builtin types (`Instant`, `BigDecimal`, `Map`,
  `Set`, `Byte`, `Float`, and others) to concrete or inline open schemas with no dangling `$ref`s,
  renders `Body` and `Ok[Body]` as an inline open schema, and the M23 `StreamResponse`/`BodyStream`
  wrappers document inline open `*/*` response/request content schemas, rejects duplicate component
  names with different shapes and user components named `FieldError` or `ProblemDetails` with
  `IllegalArgumentException`, and renders nested component fields as `$ref`s against the assembled
  component registry.
- Static file serving rejects every symlink under the resolved base directory with 400, answers lexical escapes with 400, and passes missing files and directories through to the inner handler. Only regular files within `StaticFiles.Config.maxFileSize` (default 64 MiB) are served; larger files answer 413.
- Static file conditional requests evaluate `If-None-Match` before `If-Modified-Since`, use weak ETag comparison, truncate `Last-Modified` comparisons to seconds, and include `ETag` (when enabled), `Cache-Control`, and `Last-Modified` on 304 responses.
- `Header[BearerToken]` parse failures omit `actual` (`None`) and keep only the fixed `Bearer <token>` format hint and `Authorization` field, so the client Authorization value and its first 20 characters never appear in error data under either sanitizer mode.
- Direct responses now set `Content-Type` from the body media type when no header is already present: RFC 9457 problem documents, router 404, WebSocket 426, health liveness and readiness, CSRF 403, rate-limit 429, drain 503, OpenAPI spec and Swagger UI, and StaticFiles bad requests. Responses that already set a negotiated, static-file, error-page, or SSE `Content-Type`, and empty-body responses such as 405, are unchanged.
- Explicit `Created(body, Some(uri))` responses preserve the supplied URI in the `Location` header,
  including scheme, authority, path, query, and fragment, instead of keeping only the path.
  Automatic `Created` Location derivation uses the matched path template with path parameters
  substituted and percent-encoded as RFC 3986 path segments.
- Routes that declare `Header[Accept]` treat a missing `Accept` header as `application/json` and
  pass `Accept("application/json")` to the handler, rather than answering 400 with a missing-header
  extraction error.
- `Accept` negotiation applies the most specific matching media range to each offered type before
  comparing quality, so an exact `application/json;q=0` excludes JSON even when `*/*;q=0.5` or
  `application/*;q=0.5` is present.
- Router path parameters are bound from each matched route's own template parameter names, so
  routes that share a structural parameter position keep their parameter names regardless of
  insertion order.
- Duplicate parameter names within one path template are rejected at compile time and at router
  build time.
- Route lookup backtracks from a literal branch to the parameter branch when the literal branch
  has no handler for the requested method, while a matching literal route keeps priority.
- A 405 response lists the combined allowed methods across every branch that matches the request
  path.
- `InMemoryRateLimitStore` enforces `maxTrackedKeys` as a hard cap, fails closed with 429
  `Retry-After` for new keys when no expired window can be evicted while existing tracked windows
  keep their counts, and `RateLimit.Config` and `InMemoryRateLimitStore` reject non-positive
  `maxTrackedKeys`, `limit`, and `window` and non-finite `window` values.
- `Session.InMemorySessionStore` enforces a `maxEntries` cap (default 10,000), sweeps expired
  entries before rejecting a new save at capacity, and validates `maxEntries` and
  `Session.Config.maxAge`. `Session.current` cleanup is guaranteed on success, failure, defect, and
  handler construction throw. A save at capacity with no evictable expired entry fails the request
  with `HttpError.NetworkError`.

## [1.0.0-alpha] - 2026-09

First public release. Five modules: `melian-core`, `melian-router`, `melian-openapi`, `melian-server`, `melian-test`.

### Added

- Compile-time router with `get`, `head`, `post`, `put`, `delete`, `patch`, and `query` (RFC 10008) methods.
- Typed parameter markers: `Path[A]`, `Query[name, A]`, `Header[A]`, `Json[A]`, `Coded[A]`, `Form[A]`, and the `Strict[Json[A]]` strict-parsing opt-out.
- Typed response wrappers: `Ok[A]`, `Created[A]`, `Accepted[A]`, `NoContent`, `SeeOther`, `NotModified`, `EventStream[A]`, `Unauthorized[A]` (emits `WWW-Authenticate`), `TooManyRequests[A]` (emits `Retry-After`), and `Status[Code, A]` for any other body-carrying status via a phantom literal, validated at compile time.
- Three-tier error rendering: an `ErrorRenderer[E]` given at the registration site (endpoint tier), a builder-level `.errorRenderer(...)` cursor for groups of routes (group/global tier), and a built-in RFC 9457 problem-details 500 fallback that never leaks the error value.
- Response content negotiation: a declared `Header[Accept]` parameter builds a negotiator from the encoders that exist for the body type (JSON baseline; XML and YAML opt-in), with RFC 9110 q-value dispatch, server preference on ties, and 406 problem+json when nothing matches.
- Resilient JSON body parsing by default with recovered errors surfaced as warnings; `Strict[Json[A]]` rejects on the first error instead.
- Decode warnings for all body markers: `X-Melian-Warnings: <n> decode warning(s)` on responses and `RequestContext.warnings` for Endpoint handlers. `Coded[A]` surfaces recovered parse/decode errors; `Form[A]` surfaces form keys outside the decoder's `knownFields`.
- Typed WebSocket endpoints (`websocket(path, handler)`): `WebSocketEndpoint[In, Out]` over a `WebSocketSession` with typed `receive`/`send`/`close`, inbound messages strictly decoded and validated (rejection closes with 1003), RFC 6455 upgrade via eru-http under `GET`, 426 Upgrade Required for plain GETs, and marked-parameter extraction from the upgrade request.
- `operationId` per OpenAPI operation: explicit on the route or derived deterministically from the method and path template.
- OpenAPI: response headers documented for `Unauthorized`/`TooManyRequests`, negotiating routes document every offered media type, and WebSocket routes carry `x-websocket: true`.
- Middleware for CSRF protection (double-submit cookie, constant-time comparison), cookie sessions (pluggable `SessionStore`, typed values via Sarati codecs, invalidation), and rate limiting (fixed window per key — the default key is the resolved client address — pluggable `RateLimitStore`, 429 with `Retry-After`).
- `MelianServer.start` with graceful shutdown: drain state, health-path 503 during drain (configurable), JVM shutdown hook, and explicit `RunningServer.stop`.
- RFC 9457 problem-details rendering for extraction, parse, decode, and validation errors.
- `ErrorRenderer[E]` for rendering domain errors into responses.
- OpenAPI 3.1 generation from compile-time route metadata, with `servers`, per-operation `summary`/`description`/`tags`, response headers, and standard error responses.
- `HEAD` auto-derivation from `GET` routes, including `Content-Length` preservation.
- Duplicate-route detection at router-build time (a repeated path+method, or routes differing only in parameter name, fails `build`).
- `Coded[A]` content-type dispatch across JSON, XML, and YAML; `CodedDecoder.derived` and `FormDecoder.derived` for case classes.
- Decode warnings for `Json[A]` bodies, surfaced through `RequestContext.warnings` for Endpoint handlers.
- Middleware for static files (with ETag and `If-None-Match`/`If-Modified-Since` conditional requests), security headers, error pages, and health/readiness endpoints.
- `MelianTestKit` for exercising routers without a running server, plus `postForm` (form-encoded POSTs) and `websocket` (end-to-end testing of compiled WebSocket routes over a real socket) helpers.
- A micro-benchmark (`RouterBenchmark`) comparing dispatch against a raw `eru-http` handler.
- `RequestContext.clientAddress`: the client address eru-http resolved for the request (TCP peer, PROXY-protocol-derived, or trusted-XFF-derived).
- `MelianServer.withAcme`: ACME provisioning via `eru-http-acme` (Let's Encrypt staging/production or a custom directory) — HTTP-01 challenge listener, PKCS12 keystore, renewal before expiry — wired into `HttpServerConfig.withTls`.
- Strict-equality support comes from eru-http 1.0.0-alpha.2's own `CanEqual` givens next to the types; endpoints compiled with `-language:strictEquality` compare `Method`/`MediaType`/`StatusCode` and friends directly.

### Changed

- `EventStream[A]` now wraps a pull-based `EventSource[A]` instead of a pre-built `ChunkStream`: typed events are JSON-encoded via `Encoder[A, JsonValue]` and emitted as `ServerSentEvent.data`, while a source of pre-formatted `ServerSentEvent`s passes through verbatim (construct with `EventSource.fromServerSentEvents`, `fromList`, `fromIterator`, or `fromPull`; combinators `map`/`filter`/`collect`/`++` included). A source failure terminates the SSE response mid-flight; there is no completion hook, so producer-backed sources must be bounded or self-cleaning.
- A handler whose error type has no `ErrorRenderer` given in scope no longer fails compilation outright: the route resolves through the builder-level renderer (if one is active) and then the built-in problem-details 500 fallback. Endpoints that previously relied on the compile error to surface a missing renderer should rely on a given or a builder-level renderer as before.
- `Status[Code, A]` routes resolve their status code once at route construction instead of on every request.
- Content-negotiation tie-breaking is RFC 9110 §12.5.2-exact: among entries sharing the best q-value, a more specific media range (`type/subtype`) now beats a less specific one (`type/*`, `*/*`); the server's preference order decides only after specificity. Entries with `q=0` are unacceptable and answer 406 instead of being served.
- Sessions are lazy: the session cookie is issued exactly when the session is persisted (first write) or invalidated; a request that never touches the session neither stores nor sends anything. A client-presented id the store does not know is never reused -- the session is minted under a fresh id when first written (session-fixation hygiene).

### Fixed

- `Form[A]` bodies decoded by hand-written `FormDecoder`s (which declare no `knownFields`) no longer emit a spurious `unknown form field` warning for every field; the unknown-key check only runs for decoders that declare their fields.
- `Csrf` and `Session` issue their cookies through `Response.addCookie`, which appends to `Set-Cookie`, so composing both middlewares no longer clobbers one middleware's cookie with the other's (Set-Cookie is multi-valued; RFC 9110 §5.5 exempts it from list combination).
- WebSocket routes reject body markers (`Json[A]`, `Coded[A]`, `Form[A]`) at compile time: the upgrade request is a GET and can never carry a body.
- `RunningServer` exposes `address`, the host and port the server actually bound -- a config asking for port 0 now reports the assigned ephemeral port.
- `RateLimit.InMemoryRateLimitStore` tracks keys with `maxTrackedKeys` (default 65536) and opportunistically evicts windows untouched for a full window. Correction (M12): the `1.0.0-alpha` store did not enforce `maxTrackedKeys` as a hard limit, so key tracking could grow past the cap; the current store enforces it as a hard cap and fails closed with 429 `Retry-After` for new keys when no expired window can be evicted.
