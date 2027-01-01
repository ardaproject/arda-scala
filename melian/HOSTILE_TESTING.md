# Hostile testing guide

Melian includes an opt-in suite of hostile tests: adversarial workloads that exercise symlinks and path traversal, deep payloads, rate-limit key floods, sanitizer and credential reflection, CSRF token handling, route conflicts, OpenAPI generation, WebSocket and SSE framing, and shutdown and drain. They are gated because they use live sockets, resource snapshots, and larger workloads that would slow the normal development loop.

## Running

Run from the monorepo root:

```bash
# CI command: all five Melian library modules (melianDocTool has no hostile suite)
HOSTILE=true sbt -batch "melianCore/Test/testFull; melianRouter/Test/testFull; melianOpenapi/Test/testFull; melianServer/Test/testFull; melianTest/Test/testFull"

# One spec by fully qualified class name
HOSTILE=true sbt -batch 'melianServer/Test/testOnly org.ardaproject.melian.server.hostile.StaticFilesHostileSpec'
```

`build.sbt` forwards `HOSTILE` to the forked Melian test JVMs through `Test / envVars`, and forwards `-Dhostile` through `Test / javaOptions`, in `melianModuleSettings`. `HostileTestBase` reads the environment variable or system property. Without either switch, every hostile test calls `requireHostileMode()` and MUnit reports it as skipped ("Skipped", not "Passed"); a green normal test run does not imply hostile coverage.

Run `sbt shutdown` before and after the hostile command, matching CI. A running sbt server keeps the environment it was started with, so an existing server started without `HOSTILE=true` will not forward the variable to forked test JVMs.

## Layout and pattern

Hostile specs extend `org.ardaproject.eru.http.hostile.HostileTestBase` from the `eruHttpCore` test tree, exposed to the Melian modules through the test-only `eruHttpCore % "test->test"` dependency in `build.sbt`. `ResourceSnapshot` comes from the same package, `org.ardaproject.eru.http.hostile`.

Melian hostile specs (package `...hostile`):

```
melian/melian-router/src/test/scala/org/ardaproject/melian/router/hostile/
  RoutingHostileSpec.scala              — RoutingHostileSpec
  ErrorSanitizerHostileSpec.scala       — ErrorSanitizerHostileSpec
  DepthGuardHostileSpec.scala           — DepthGuardHostileSpec
  WebSocketSseHostileSpec.scala         — WebSocketSseHostileSpec

melian/melian-openapi/src/test/scala/org/ardaproject/melian/openapi/hostile/
  OpenApiHostileSpec.scala              — OpenApiHostileSpec

melian/melian-server/src/test/scala/org/ardaproject/melian/server/hostile/
  StaticFilesHostileSpec.scala          — StaticFilesHostileSpec
  RateLimitHostileSpec.scala            — RateLimitHostileSpec
  CsrfHostileSpec.scala                 — CsrfHostileSpec
  ShutdownDrainHostileSpec.scala        — ShutdownDrainHostileSpec
```

## Hostile coverage

Every spec below is hostile-gated: each test calls `requireHostileMode()` as its first line and is skipped unless `HOSTILE=true` or `-Dhostile=true`.

### 1. Symlinks and traversal

| Spec | Module | Scenario and assertions |
|---|---|---|
| `StaticFilesHostileSpec` | `melian-server` | Temporary base with regular file, file symlink to outside, directory symlink, internal file and directory symlinks, dangling symlink, missing path, and size-capped files. Direct middleware: `/../`, nested `..`, `//etc/passwd`, and all symlink paths answer 400 with no outside or internal bytes; missing file and directory pass through to the fallback; normal file returns 200 with `Content-Type: text/plain; charset=utf-8` and `ETag`, `Cache-Control`, `Last-Modified`; HEAD serves and POST passes through; `maxFileSize = 16` serves the 16-byte file and answers 413 `Content Too Large` above it without file bytes. Live scoped server: 100 concurrent requests across 7 attack paths over 8 worker threads all answer 400 with no outside or internal bytes, a live control returns 200, and `ResourceSnapshot` heap/thread/FD deltas stay within bounds. |

### 2. Deep payloads

| Spec | Module | Scenario and assertions |
|---|---|---|
| `DepthGuardHostileSpec` | `melian-router` | Compiled JSON, Coded XML, Coded YAML, and WebSocket routes. Iteratively built 15,000-level JSON, XML, and YAML payloads answer 400 `application/problem+json` with `"stage":"decode"` and `nesting depth exceeds limit of 64`, and no 500, never `StackOverflowError`; 64-level controls succeed with `ok:true`. A 15,000-level WebSocket message closes 1003 with the depth detail, and a fresh 64-level control succeeds afterwards. Repeated deep HTTP and WebSocket requests (10 rounds of 3 formats plus 4 WebSocket rejects) stay within `ResourceSnapshot` heap, thread, and FD bounds. |

### 3. Rate-limit key flood

| Spec | Module | Scenario and assertions |
|---|---|---|
| `RateLimitHostileSpec` | `melian-server` | `InMemoryRateLimitStore(maxTrackedKeys = 64, nanoTime = ...)` with an injected clock: 1,200 distinct keys beyond a filled 64-key store each answer `Limited` with a positive digit `Retry-After`; `trackedKeys` never exceeds 64; existing tracked windows keep their counts across cap rejections; advancing the clock past the window evicts expired windows and admits new keys; `maxTrackedKeys <= 0` throws `IllegalArgumentException`. Middleware answers 429 with digit `Retry-After` and `Content-Type: text/plain; charset=utf-8` for new keys at cap without invoking the inner handler, while an existing tracked key passes. A bounded 1,200-task virtual-thread flood admits 64 keys, limits the rest, and keeps every sampled `trackedKeys <= 64`. |

### 4. Sanitizer and credential reflection

| Spec | Module | Scenario and assertions |
|---|---|---|
| `ErrorSanitizerHostileSpec` | `melian-router` | Production-default router responses: `Header[BearerToken]`, secret path/query/header values (including a test-local failing `FromHeader`), malformed percent-encoding, malformed and unsupported `Content-Type`, unsupported `Accept`, validation codes, and composite extraction+parse/decode/unsupported-media errors. Production hides every secret and client value, clears `expected`/`actual`, strips `code` while keeping `path` and `message`, replaces parse/decode details with `"Malformed request body"`/`"Invalid request body structure"`, renders 415 as `unknown/unknown` (missing stays absent) and 406 as `[redacted]`. `ErrorSanitizer.development` shows detailed messages while still never reflecting `BearerToken` values. Default handler-propagated `HttpError`/`PayloadTooLarge` renders as 500 problem+json with the generic fallback and no credential; a test-local `ErrorRenderer[HttpError]` maps `PayloadTooLarge` to 413 and network errors to a mapped body. Bounded adversarial repetitions stay within `ResourceSnapshot` bounds. |

### 5. CSRF

| Spec | Module | Scenario and assertions |
|---|---|---|
| `CsrfHostileSpec` | `melian-server` | 20 repetitions of missing cookie, missing header, mismatched pair, wrong-length pair, invalid cookie characters, and duplicate cookie with a mismatching first value all answer 403 with a fixed body and no token header, without invoking the inner handler; a matching pair invokes it and answers 200. Documented gap checks: duplicate `__csrf=tok123; __csrf=evil` with header `tok123` passes and invokes the handler (first-match lookup), reversed order answers 403; a mismatched cross-path token pair answers 403, while a matching cookie+header pair issued at another path answers 200 because tokens are not path-bound. Safe GET issues `Secure; HttpOnly; SameSite=Strict` cookie and matching `X-CSRF-Token`; existing cookie returns no new cookie; `httpOnly = false, tokenResponseHeader = None` omits both; invalid `tokenResponseHeader` fails at request time with `HttpError.InvalidResponse` (`rfc = "CSRF token response header"`) and does not echo a known token. Bounded repetitions stay within `ResourceSnapshot` bounds. |

### 6. Route conflicts

| Spec | Module | Scenario and assertions |
|---|---|---|
| `RoutingHostileSpec` | `melian-router` | Duplicate template parameter names rejected by `Router.fromRoutes` and `PathTemplate.parse`; same-method duplicate routes and parameter-renamed structural duplicates rejected at build. Literal priority (`/users/me/settings`), parameter backtracking (`/users/me/profile` -> `param-profile:me`), method fallback from literal POST to parameter DELETE, and combined 405 `Allow` (`GET, HEAD, POST, DELETE` on `/users/me/profile`; `GET, HEAD` on `/users/me/settings`); 404 for no branch match. Malformed percent escapes, invalid UTF-8, `%2F`, and `%5C` answer 400 without handler dispatch; development mode shows the exact malformed, invalid UTF-8, and encoded-separator details. `+` stays literal (`a+b` and `a%2Bb` both `dispatched:a+b`). A 4096-character segment, 1024-segment path, and 1024-segment path under a parameter route answer 404 repeatedly without crash or dispatch. HEAD strips the body while preserving `Content-Length` and `Content-Type`. |

### 7. OpenAPI

| Spec | Module | Scenario and assertions |
|---|---|---|
| `OpenApiHostileSpec` | `melian-openapi` | Punctuation-distinct derived `operationId` values (`/a-b` -> `getAX2DB`, `/a_b` -> `getAX5FB`); duplicate explicit and derived-vs-explicit `operationId` rejected with `IllegalArgumentException`. Duplicate component name with different shapes and reserved `FieldError`/`ProblemDetails` names rejected; identical components deduplicate. Recursive dangling-`$ref` validator over operations covering `Instant`/`BigDecimal`/`Map`/`Set`/`Byte`/`Float` schemas, `Body`/`Ok[Body]`, `BodyStream`, `StreamResponse`, `FromHeader` header names (`Authorization`, `Accept`, `Content-Type`), `QUERY` -> `x-query`, conditional 406/415/426 responses, and `ProblemDetails`/`FieldError` shapes; a spec with `Ref("Missing")` proves the validator detects a dangling ref. `X-Melian-Warnings` is asserted absent from generated response headers (documented gap). A 200-route set generates three times with identical compact JSON, 200 paths, 200 distinct operation ids, and no dangling refs. |

### 8. WebSocket and SSE

| Spec | Module | Scenario and assertions |
|---|---|---|
| `WebSocketSseHostileSpec` | `melian-router` | Raw RFC 6455 client over live sockets: malformed JSON, validation failure (`text must not be empty`), and 65-level JSON close with wire code 1003 and the matching detail; a valid connection echoes `echo:hello`. With `WebSocketServerConfig(maxMessageSize = 16)`, a 47-byte message makes the handler observe `MessageTooLarge(47,16)`, the client observes an unclean close with no close frame and no 1009, and a fresh valid connection succeeds (documented upstream gap). Eight repeats of six hostile/valid connections stay within `ResourceSnapshot` heap, thread, and FD bounds. SSE: typed and raw `EventStream` routes frame a payload containing `\r\n\r\n` and injected `data:` lines as one event with one `data:` prefix per line and no injected event boundary; a 1,000-event raw flood is delivered in order; an early client disconnect on a 1,000,000-event source stops pulls below 100,000, each cleanup cycle stays under 5 seconds, five cycles stay within `ResourceSnapshot` bounds, and a valid control event decodes afterwards. |

### 9. Shutdown and drain

| Spec | Module | Scenario and assertions |
|---|---|---|
| `ShutdownDrainHostileSpec` | `melian-server` | Live `MelianServer.start` with `ShutdownConfig(gracePeriod = 2.seconds)`: blocked `/slow` handler starts, `stop` marks the server draining and clears `isRunning` before the in-flight drain completes, the blocked request socket is cut within 3 seconds, `stop` returns under 4 seconds, and after stop `isDraining = true`/`isRunning = false` with the blocked handler not completed. Production `drainAwareHandler` live over `HttpServer.scoped`: flipping the draining flag makes GET `/health` answer 503 `text/plain; charset=utf-8` `draining`, POST `/health` and GET `/app` pass through, custom `healthPath = "/readyz"` answers 503 only at `/readyz`, and `healthDuringDrain = true` leaves `/health` to the handler. Ten repeated start/stop cycles stay within `ResourceSnapshot` heap, thread, and FD bounds. Documented live-stop limitation: `HttpServer.shutdown` closes listeners and active client sockets before draining handler fibers, so a live GET `/health` during `MelianServer.stop` cannot reach the 503 branch. |

## Writing new hostile tests

1. Extend `HostileTestBase` and call `requireHostileMode()` as the first line of every test body, before any setup.
2. Use exact assertions (close codes, statuses, header values, counts, exact JSON fragments) rather than percentage thresholds.
3. Keep every workload bounded: fixed iteration counts, live sockets with bounded timeouts, scoped servers, and no sleeps in Melian test sources. Blocking primitives with timeouts such as `CountDownLatch.await(timeout, unit)` or socket read timeouts are preferred.
4. When measuring resources with `ResourceSnapshot`, warm up first, capture before/after around the workload, assert heap deltas in MB (under 50 MB in this suite), and check `ResourceSnapshot.fdCountSupported` before asserting FD deltas. `ResourceSnapshot.capture()` performs two GC hints and a 50 ms settle sleep inside `eru-http` test support; that support sleep is not a Melian timing assertion.
5. Use raw `java.net.Socket` clients for byte-level protocol tests so every test socket is closed explicitly and the wire outcome is observed directly; `WebSocketSseHostileSpec` includes a raw RFC 6455 client for this reason.
6. Keep the suite bounded for the 15-minute `Test Melian hostile suites` CI step.

## CI integration

`.github/workflows/ci.yml` adds one step, `Test Melian hostile suites`, after `Test Melian` and before `Test eru-http`, with `timeout-minutes: 15`:

```yaml
      - name: Test Melian hostile suites
        run: |
          sbt shutdown
          HOSTILE=true sbt -batch "melianCore/Test/testFull; melianRouter/Test/testFull; melianOpenapi/Test/testFull; melianServer/Test/testFull; melianTest/Test/testFull"
          sbt shutdown
        timeout-minutes: 15
```

The normal `Test Melian` step is unchanged and still runs the 419 non-hostile Melian tests; the 39 hostile tests are reported as skipped there. No existing step was weakened or reordered.

Measured local hostile run on one machine (2027-01-01, forked test JVMs, `sbt shutdown` before and after, `-Dsbt.cache_test_result=false`): the full command completed in 12 s wall including sbt startup and test execution (`melianCore` 14 tests, `melianRouter` 247 tests including 21 hostile, `melianOpenapi` 57 tests including 4 hostile, `melianServer` 118 tests including 14 hostile, `melianTest` 4 tests; 440 tests, 0 failed, 0 skipped). The measured main `build` job was 23m09s; the added step is small locally, and its 15-minute timeout matches the other hostile step. Upstream `eru-http` hostile flakes and transient `sbt shutdown` cleanup disconnects are tracked in `SECURITY.md` and are not Melian defects.

## Related non-hostile timing test

`Http1ProtocolLiveSpec.scala:149` contains the only `Thread.sleep` in Melian sources: a bounded 1500 ms `responseWriteTimeout` stall in the normal HTTP/1.1 live protocol suite. It remains in the normal `Test Melian` step. `ResourceSnapshot.capture()` in the `eru-http` test support uses its internal settle sleep and is not a Melian timing assertion.
