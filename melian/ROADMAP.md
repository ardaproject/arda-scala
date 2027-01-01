# Melian Roadmap

Single source of truth for Melian's state and plan. Supersedes the old `NEXT_SESSION.md` and `PREREQUISITES.md`. Architecture detail lives in `DESIGN.md`.

## Current state (2026-12)

The Arda ecosystem is imported into `arda-scala` under `org.ardaproject`, LGPL-3.0-or-later. All seven libraries are imported: `eru`, `sarati`, `valar`, `rumil`, `eru-http`, `vaire`, and `melian`. The `v1.1.0-alpha.2` release was published on 2026-12-28 from annotated tag `v1.1.0-alpha.2` (tag object `9efd3c00f85097244d3ec2a648abebbdb22a3679`) on commit `16f2af4c33078593e574fa19c933364862765ba0`, via release workflow run `52309182561`. All 21 expected artifacts are published on Maven Central, including the five Melian modules (`melian-core`, `melian-router`, `melian-openapi`, `melian-server`, `melian-test`), and passed the POM, signature, and consumer checks in `docs/MIGRATION.md`. The old `hakimjonas/*` repositories are archived and no dual publishing occurs.

Melian is part of the monorepo:

- Dependencies use the monorepo `eruHttpCore`, `eruHttpServer`, `eruHttpAcme`, `eruHttpClient` (Test), `sarati`, `rumilParsers`, and `valarCore` projects, plus the shared `munit` 1.3.7. `docTool` uses scalameta 4.17.4 and ScalaTest 3.2.20.
- Toolchain: sbt 2.1.4, Scala 3.9.0, JDK 25.
- Release `v1.1.0-alpha.2` is published and verified; closeout does not cut a new tag or publish a new version.
- LGPL-3.0-or-later license.
- Documentation: `README.md` (overview and quickstart), `DESIGN.md` (architecture, with the remaining planned sections marked), `CHANGELOG.md`, and this roadmap.
- All modules compile under `-Werror`; the test suite runs with `sbt -batch melianTestAll` (`testFull` forces a full run because sbt 2 caches plain `test`).
- Scaladoc coverage is ratcheted by `sbt -batch melianDocCoverage` against the per-file baseline in `doc-coverage.json`: existing baseline gaps are tolerated, new or regressed undocumented members fail, and a file absent from the snapshot has an implicit zero baseline. Documenting members never fails; see `README.md` for the exempt member kinds and snapshot command.

Historical pre-import releases were published under the old coordinates: `eru` 1.0.0-alpha.1, `eru-http` 1.0.0-alpha.2, `sarati` 1.0.0-alpha.2, `rumil` 1.0.0-alpha.5, and `valar` 0.6.0. The earlier `v1.0.0-alpha` tag was cut at `2cfb08a` and removed with its failed release run; the old-repository sequence published nothing for Melian.

## Server middleware

`melian-server` ships composable middleware on `eru-http`'s `Middleware` type:

- `StaticFiles`: rejects every symlink under the resolved base (400), rejects lexical escapes (400), passes missing files and directories through, serves regular files up to `maxFileSize` (default 64 MiB, larger answers 413), evaluates `If-None-Match` before `If-Modified-Since` with weak ETag comparison and truncates `Last-Modified` comparisons to seconds, and copies `ETag`, `Cache-Control`, and `Last-Modified` to 304 responses.
- `SecurityHeaders`, `ErrorPages`, and `Health`: `Health.livenessHandler` answers 200 `ok`, `Health.readinessHandler` answers 200 `ok` or 503 `not ready`, and `Health.middleware` composes both ahead of the router handler.
- `Csrf`: double-submit cookie tokens with `httpOnly = true` by default, constant-time comparison, 403 on mismatch, token issuance on safe requests, and a configurable `tokenResponseHeader` (default `X-CSRF-Token`); `httpOnly = false` with `tokenResponseHeader = None` is readable-cookie mode. `tokenResponseHeader` is not validated at construction; an invalid name or value fails with `HttpError.InvalidResponse` at request time.
- `Session`: cookie sessions with pluggable `SessionStore` (bounded in-memory default with `maxEntries = 10_000`), typed `get`/`set` via Sarati codecs, invalidation, lazy cookie issuance, session-fixation hygiene, and thread-local `Session.current` cleanup on every outcome, including handler construction throws and escaped defects. `Session.Config.maxAge` is validated at construction; direct `InMemorySessionStore.save` calls do not validate `ttl`.
- `RateLimit`: fixed-window limiting per key (default key: the resolved client address), pluggable `RateLimitStore`, hard `maxTrackedKeys` cap (default 65536) with expired-window eviction first and fail-closed 429 `Retry-After` for new keys when full, validation of positive `limit`/`window`/`maxTrackedKeys` and finite `window`, and 429 with `Retry-After`.

CORS, request logging, request IDs, auth, error handling, compression, and body limits come from `eru-http`'s `Middleware` and compose through `MelianServer.serveWith`.

## Router surface

- Methods: `get`, `head`, `post`, `put`, `delete`, `patch`, `query`. `QUERY` is the RFC 10008 safe, idempotent method; it carries its query as request content and therefore requires a request body (like `POST`). A `HEAD` route is auto-derived from its `GET` route (RFC 9110 9.3.2): same status and headers, no body, with the `Content-Length` preserved. `HEAD` response bodies are stripped at runtime by `Router.toHandler`.
- Route matching: the trie tries literal children before parameter children and backtracks when the literal branch has no handler for the requested method; a literal route keeps priority. If no branch matches the path the answer is 404; if branches match the path but not the method, the 405 `Allow` header combines the allowed methods across every matching branch. Duplicate path+method routes and duplicate parameter names within one template are rejected at router build; duplicate template parameter names are also rejected at compile time.
- Parameter markers: `Path[A]`, `Query[N, A]`, `Header[A]` for extraction; `Json[A]`, `Coded[A]`, `Form[A]`, and `BodyStream` for request bodies, with at most one body marker per handler rejected at compile time when duplicated (M26); `Strict[Json[A]]` and `Strict[Coded[A]]` for strict (non-resilient) body parsing.
  - `Path[A]`: path parameters are percent-decoded as UTF-8 per RFC 3986 before `FromPathSegment[T]`; `+` stays literal; malformed escapes, invalid UTF-8, and encoded separators (`%2F`, `%5C`) answer 400 path extraction errors; automatic `Created` Location re-encodes substituted values as RFC 3986 path segments.
  - `BodyStream`: pull-driven request-body handle with `chunks: Eru[Nothing, ChunkStream]`, `trailers`, `mediaType`, and `contentLength`; it does not buffer, validate `Content-Type`, parse, or decode, and `eru-http` enforces `maxRequestSize`, HTTP/2 flow control, and `TrailerLimits.default` (64 fields, 8 KiB). Request trailers report `Unavailable` until clean `None`, then `Available(fields)` or `Failed(error)`.
  - `Json[A]`: JSON only (Rumil parse → Sarati decode → Valar validate) and requires `Content-Type: application/json`. Missing or unsupported media types answer 415; malformed `Content-Type` syntax answers 400. Parsing is resilient by default; recovered errors become warnings.
  - `Coded[A]`: Content-Type dispatch across `application/json`, `application/xml`, `application/yaml` on the parsed media type (case-insensitive, parameters ignored), then the same decode + validate pipeline. The three decoders are bundled as a `CodedDecoder[A]`, derivable for case classes (`CodedDecoder.derived`). Missing or unsupported media types answer 415 without a JSON default; malformed `Content-Type` syntax answers 400.
  - `Form[A]`: requires `Content-Type: application/x-www-form-urlencoded`, decoded by a `FormDecoder[A]` (derivable for case classes via `FormDecoder.derived`), then Valar validated. Missing or unsupported media types answer 415; malformed `Content-Type` syntax answers 400. Form keys outside the decoder's `knownFields` become warnings.
- Response wrappers: `Ok[A]`, `Created[A]` (Location from the matched template and percent-encoded path parameters, or an explicit `Uri` preserved unchanged, with no response-body identifier extraction), `Accepted[A]`, `NoContent`, `SeeOther` (Location), `NotModified`, `EventStream[A]` (typed JSON events over a pull-based `EventSource[A]`, or raw `ServerSentEvent` passthrough), `StreamResponse` (200 pull-driven chunks, optional media type/content length, and response trailers; open `*/*` schema and no conditional 406), `Unauthorized[A]` (challenge → `WWW-Authenticate`), `TooManyRequests[A]` (duration → `Retry-After`), and `Status[Code, A]` for any other body-carrying status via a phantom literal (validated at compile time: in range, body allowed, no required headers). `Ok[Body]` and raw `Body` remain the open-schema escape hatch.
- Error rendering, three tiers: an `ErrorRenderer[E]` given at the registration site (endpoint tier) beats the builder-level `.errorRenderer(...)` cursor (group/global tier), which beats the built-in RFC 9457 problem-details 500 fallback (no detail leakage). Handler-propagated `HttpError` values use the same domain-error path unless a caller supplies `ErrorRenderer[HttpError]`; server-level parser and `eru-http` errors are documented separately. `RequestError` renders through `ErrorSanitizer.production` by default (`ErrorSanitizer.development` is explicit opt-in) with M24 composite accumulation: extraction and body entries share one `errors` array, status is 400 when any extraction, parse, decode, or body-missing error exists, and 422 only for validation-only failures.
- Response content negotiation: declaring a `Header[Accept]` parameter builds a `ResponseNegotiator` from the encoders that exist for the body type (`Encoder[A, JsonValue]` baseline; `Encoder[A, XmlNode]` / `Encoder[A, YamlValue]` opt-in). Q-value dispatch per RFC 9110 §12.5.1, most-specific range determines each offered type's effective quality so exact `q=0` excludes that type even with a wildcard, server preference on ties, and 406 problem+json when nothing matches. A missing or empty `Accept` header defaults to JSON and passes `Accept("application/json")` to the handler. Routes without `Header[Accept]` keep the zero-overhead JSON path.
- Decode warnings: `X-Melian-Warnings: <n> decode warning(s)` on responses when lenient body parsing recovered anything; the same list reaches Endpoint handlers via `RequestContext.warnings`. OpenAPI currently documents response headers only for `Created`, `SeeOther`, `Unauthorized`, and `TooManyRequests`, not this warning header.
- Protocol matrix: `EventStream[A]`, `StreamResponse`, and `BodyStream` work over HTTP/1.1 and HTTP/2. Plaintext listeners serve HTTP/1.1 plus prior-knowledge h2c when `enableHttp2` is true; HTTP/1.1 `Upgrade: h2c` stays HTTP/1.1; TLS listeners offer ALPN `h2` then `http/1.1`; `enableHttp2 = false` disables HTTP/2 on both; HTTP/3 is out of scope. `maxRequestSize`, `responseWriteTimeout`, and `TrailerLimits.default` (64 fields, 8 KiB) apply across both protocols.
- WebSocket endpoints: `websocket(path, handler)` registers a typed `WebSocketEndpoint[In, Out]` (session with `receive`/`send`/`close`; inbound messages strictly decoded and validated, rejection closes with 1003, and inbound JSON shares the 64-level nesting limit). Upgrade via eru-http's RFC 6455 support under `GET`; plain GETs answer 426.

## OpenAPI

`melian-openapi` materializes an OpenAPI 3.1 spec from the same compile-time metadata that generates the extractors. The generated schema has known open and lossy mappings:

- Parameters (path/query/header), request bodies with per-marker media types, and response schemas are derived from types. `Map` and unsupported or unknown types emit inline open `{}` schemas, `BigInt`/`BigDecimal` emit `DoubleSchema` (`number`) without precision modeling, `Body`/`Ok[Body]` emit open `{}`, and `StreamResponse`/`BodyStream` emit open `*/*` content with `{}` schema.
- Components reject duplicate resolved names and the reserved names `FieldError` and `ProblemDetails`; nested component fields reference the assembled component registry.
- Response headers are documented where the framework sets them (`Location` for `Created`/`SeeOther`, `WWW-Authenticate` for `Unauthorized`, `Retry-After` for `TooManyRequests`); the `X-Melian-Warnings` header is not yet documented in generated response headers.
- Every operation documents its standard error responses (`400`, `404`, `405`, `422`, `500`) with the RFC 9457 `ProblemDetails` schema under `application/problem+json`, plus conditional `406`, `415`, and `426` responses where applicable.
- Top-level `servers` come from `OpenApiSpec.Info`; per-operation `summary`, `description`, and `tags` come from the builder (`get("/p", h, summary = "...", description = "...", tags = "a, b")`).
- `operationId` per operation: explicit via the builder's `operationId` parameter, otherwise derived deterministically from the method and path template (`getWorkspacesByWorkspaceId`). This is the contract `arda_openapi` pins.
- `QUERY` operations are emitted under the `x-query` path-item extension field; negotiating routes document every offered response media type; WebSocket routes are marked with `x-websocket: true`.
- `OpenApiRoutes` serves the spec plus a Swagger UI page as composable middleware.
- M16 and M17 tests validate the emitted specification shape, including the open mappings and component rules above.

## Release

Every upstream item from the ecosystem review landed before the monorepo import; nothing was
published to Maven Central from the old repository, and the old tag/release sequence was not
completed:

- eru-http 1.0.0-alpha.2: client address on `Request` (attributes channel + `clientAddress` with
  provenance); ACME → `TlsConfig` (new `eru-http-acme` module); `Response.tooManyRequests`; the
  full RFC StatusCode registry; `Response.addCookie`; the WebSocket pending-handler registry leak
  fix; `CanEqual` givens next to the opaque types.
- rumil: `JsonLanguage` + `JsonLossless.parseJsonLossless` + `jsonReparseable` (unblocks melian's
  GreenNode/RedTree mode).

(Finding 6 — shutdown concurrency — was withdrawn after source review: `NativeHttpServer.shutdown`
is CAS-guarded idempotent and the drain is tested in the hostile suite.)

Melian adopted the upstream surface with the 1.0.0-alpha.2 bump: the interim `Equality.scala`
givens are deleted, the 422/406/426 workarounds use the registry constants, `RateLimit` keys on
the resolved client address by default and answers 429 via `tooManyRequests`, Csrf/Session issue
cookies through `Response.addCookie`, `RequestContext` surfaces `clientAddress`, and
`MelianServer.withAcme` (DESIGN.md 14.1) wires ACME provisioning. The `Status[Code, A]` macro-time
status resolution remains for arbitrary registered-range literals — it is no longer a
missing-constant workaround.

Publication followed the monorepo record in `arda-scala/docs/MIGRATION.md`: `v1.1.0-alpha.2` was released on 2026-12-28 from annotated tag `v1.1.0-alpha.2` (tag object `9efd3c00f85097244d3ec2a648abebbdb22a3679`) on commit `16f2af4c33078593e574fa19c933364862765ba0`, through release workflow run `52309182561` (`preflight`, `ci / build`, and `publish` succeeded). The 21 expected artifacts are published on Maven Central, including the five Melian modules (`melian-core`, `melian-router`, `melian-openapi`, `melian-server`, `melian-test`), and passed the POM, signature, and consumer resolution checks in `docs/MIGRATION.md`. The old `hakimjonas/*` repositories are archived and no dual publishing occurs. Closeout does not cut a new tag or publish a new version.

## Planned

### Lossless parsing mode (unblocked)

DESIGN.md §5, Stage 4 describes a GreenNode/RedTree mode for editor-style endpoints (live parse feedback, incremental reparse, source-position mapping). Rumil now ships the JSON increment (`JsonLanguage`, `JsonLossless.parseJsonLossless`, `jsonReparseable`); the Melian-side marker and endpoint mode is the remaining feature work.

### Definition of done

Each feature ships with tests, a CHANGELOG entry, and its DESIGN.md marker flipped from Planned to implemented; `sbt -batch melianDocCoverage` and the root lint gate must pass. Notes for the session: sbt 2 caches plain `test`, so use `sbt "melianRouter/Test/testOnly ..."` or a clean build for a full run; scalafix `DisableSyntax` bans `asInstanceOf`, `var`, `null`, and `throw`, so the documented erase-then-recover cast pattern carries a `// scalafix:ok DisableSyntax.asInstanceOf` suppression.

## Benchmark

A micro-benchmark compares Melian's dispatch against an equivalent hand-rolled `eru-http` handler, with an interpreter breakdown:

```
sbt "melianRouter/Test/runMain org.ardaproject.melian.router.RouterBenchmark"
```

Last run (re-baselined after the planned-work cycle): the compiled router costs ~1.13 µs/op (no-param ~0.80 µs/op) against ~81 ns/op for the raw handler. The interpreter breakdown still shows the overhead is **not** `flatMap` (Eru's slow path is only ~39 ns/op); the multi-parameter `attempt.flatMap` error-accumulation pattern costs ~200 ns/op, and the rest of the gap is the effectful Sarati JSON encoding and the generated node count. Single-parameter routes take a fast path that skips the extraction `attempt` and its `asInstanceOf`; what remains is dominated by the response-encoding path (`withEncodedBody` + `formatJson`), which is effectful by design (encode errors and header validation are real failure modes). The response-encoding path gained an `X-Melian-Warnings` header check, which short-circuits to a no-op when there are no warnings. Worth revisiting only if per-request throughput becomes load-bearing.

## Known gaps

`asInstanceOf` remains in `RouteMacros.scala`, all in the same irreducible type-erasure category: values are erased to `Any` in the heterogeneous multi-parameter extraction chain and recovered by the `Type` carried alongside (the erase-then-recover pattern of Valar's named-tuple access). The single-parameter fast path is cast-free. The casts are, in the multi-parameter base case:

1. `v.asInstanceOf[a]`: non-body result-value recovery.
2. `v.asInstanceOf[DecodeResult[a]].value` and `.warnings`: JSON body value and decode-warning recovery.

Plus one unrelated cast: `None.asInstanceOf[A]` for an absent optional query parameter, where the macro typer does not propagate the `A =:= Option[t]` proof into the emitted term.

The former `Endpoint` (`?=>`) → `Function1` boundary is resolved with zero casts. The `Strict[Json[A]]` marker is likewise cast-free: the wrapper alias normalizes to the decoded type, so the handler parameter needs no marker conjunct recovery.
