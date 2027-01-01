# Melian: Architecture Design Document

> Status: this document describes the full design, including features that are not yet implemented.
> A section or subsection marked **Planned** is design intent, not current behavior. ROADMAP.md lists
> what is done and what remains. Sections without a marker describe the implementation as it ships.

## 1. Vision

Melian is a zero-reflection, compile-time web framework for Scala 3 built on the Arda ecosystem. Named after the Maia who wove the protective Girdle around Doriath, Melian is a type-safe boundary between the untrusted external web and your business logic.

The framework enforces correctness in both directions:

- **Inbound**: Raw HTTP requests pass through a strict extraction and validation pipeline (eru-http -> Rumil -> Sarati -> Valar). Malformed, malicious, or invalid requests are rejected before business logic executes. What reaches the developer is a guaranteed-valid, fully-typed domain object.

- **Outbound**: Response types carry HTTP protocol semantics from eru-http's typed status codes. The compiler enforces that 201 Created includes a Location header, that 204 No Content carries no body, and that GET handlers don't declare request bodies. Protocol violations are compile errors, not runtime bugs.

Melian eliminates the historical tradeoff between ergonomic developer experience and performance by using Scala 3's metaprogramming (`inline`, `Quotes`, `Expr`) to generate the imperative extraction and encoding pipelines at compile time.

## 2. Foundation: eru-http's Typed Protocol Semantics

eru-http already encodes HTTP protocol knowledge into its type system, and Melian reads it at compile time.

### Method Semantics

eru-http's `Method` is an opaque type with semantic extension methods:

```scala
// These are properties of the HTTP method itself, not configuration
method.isSafe            // GET, HEAD, OPTIONS, TRACE, QUERY
method.isIdempotent      // GET, HEAD, PUT, DELETE, OPTIONS, TRACE, QUERY
method.allowsRequestBody // false for GET, HEAD, DELETE, TRACE; true for POST, PUT, PATCH, QUERY, OPTIONS
method.isCacheable       // GET, HEAD, QUERY (POST needs explicit freshness information)
```

`eru-http` exposes no body-required or HEAD response-body predicate. Melian applies
the method constraints in `RouteMacros.verifyMethodConstraints`, which hardcodes allows-body
false for `GET`, `HEAD`, `DELETE`, and `TRACE`, and requires-body true for `POST`, `PUT`,
`PATCH`, and `QUERY`:
- `POST /workspaces` requires a request-body marker (`Json[A]`, `Coded[A]`, `Form[A]`, or `BodyStream`)
- `GET /workspaces/:id` rejects every request-body marker at compile time
- a handler declares at most one request-body marker among `Json[A]`, `Coded[A]`, `Form[A]`, and `BodyStream` (M26)
- `HEAD` responses are derived from `GET`, and `Router.toHandler` strips the response body at runtime while preserving `Content-Length` (RFC 9110 Section 9.3.2); there is no compile-time response-body predicate for `HEAD`

### StatusCode Semantics

eru-http's `StatusCode` carries protocol constraints:

```scala
status.allowsResponseBody    // false for 204, 304, 1xx
status.requiredHeaders       // 201 -> Set("Location"), 401 -> Set("WWW-Authenticate"),
                             // 405 -> Set("Allow"), 416 -> Set("Content-Range")
status.requiredHeaderChoices // 304 -> Set("ETag", "Cache-Control", "Content-Location", "Date", "Vary")
status.isRetryable           // 408, 429, 500, 502, 503, 504
status.isCacheable           // 200, 203, 204, 206, 300, 301, 404, 405, 410, 414, 501
```

Melian maps return types to status codes and enforces their constraints at compile time. When a handler returns `Created[Workspace]`, the framework knows status 201 requires a Location header and generates the appropriate response construction.

### Response Factory Alignment

eru-http already provides protocol-correct response constructors:

```scala
Response.created(location: Uri, body: Body)           // 201 - requires Location
Response.unauthorized(challenge: String, body: Body)   // 401 - requires WWW-Authenticate
Response.methodNotAllowed(allowedMethods: Set[Method]) // 405 - requires Allow
Response.tooManyRequests(retryAfter: String, body: Body) // 429 - requires Retry-After
Response.noContent                                     // 204 - no body
```

Melian's response types compile down to these constructors, inheriting their protocol correctness.

## 3. The Developer Experience

### 3.1 Endpoint Definition

Endpoints are pure Scala functions. Type-level markers tell the compiler where each parameter comes from:

```scala
import org.ardaproject.melian.*

def createWorkspace(
  workspaceId: Path[UUID],
  auth:        Header[Authorization],
  cmd:         Json[CreateWorkspaceCommand]
): Endpoint[DomainError, Created[Workspace]] = {
  Database.insert(workspaceId, cmd).map(Created(_))
}

def getWorkspace(
  workspaceId: Path[UUID],
  accept:      Header[Accept]
): Endpoint[DomainError, Ok[Workspace]] = {
  Database.findById(workspaceId).map(Ok(_))
}

def deleteWorkspace(
  workspaceId: Path[UUID],
  auth:        Header[Authorization]
): Endpoint[DomainError, NoContent] = {
  Database.delete(workspaceId).as(NoContent)
}

def listWorkspaces(
  page:  Query[Option[Int]],
  limit: Query[Option[Int]],
  auth:  Header[Authorization]
): Endpoint[DomainError, Ok[List[Workspace]]] = {
  Database.list(page.getOrElse(1), limit.getOrElse(20)).map(Ok(_))
}
```

Note what is absent: no `Request` object to destructure, no manual parsing, no status code literals, no header manipulation.

### 3.2 Source Markers

Transparent type aliases instruct the compile-time extractor where to source each parameter:

```scala
type Path[A]    = A   // Extracted from URI path segments
type Query[N, A] = A  // Extracted from URI query parameters, named by the N literal
type Header[A]  = A   // Extracted from HTTP headers
type Json[A]    = A   // Body: Rumil parse -> Sarati decode -> Valar validate (JSON only)
type Coded[A]   = A   // Body: Content-Type dispatch across JSON, XML, YAML
type Form[A]    = A   // Body: form-urlencoded extraction -> Valar validate
```

`BodyStream` is a class marker with `chunks: Eru[Nothing, ChunkStream]`,
`trailers: InboundTrailers`, `mediaType: Option[MediaType]`, and
`contentLength: Option[Long]`; it is the pull-driven request-body marker described in Section 5,
Stage 4.

Bodies parse resiliently by default; `Strict[Json[A]]` (or `Strict[Coded[A]]`) opts out -- see
Section 5, Stage 4.

Each handler declares at most one request-body marker among `Json`, `Coded`, `Form`, and
`BodyStream`; the macro rejects more than one at compile time (Section 3.4, Phase 2).

At runtime these are zero-cost (erased to `A`). At compile time the macro inspects parameter types via `TypeRepr` to determine the extraction strategy.

### 3.3 Response Types

Response types encode HTTP status semantics:

```scala
// 2xx - Success
type Ok[A]          // 200 - body required
type Created[A]     // 201 - body + Location from matched path template and parameters, or explicit Uri
type Accepted[A]    // 202 - body, no Location needed
type NoContent      // 204 - no body allowed

// 3xx - Redirection
type SeeOther       // 303 - Location header required, no body
type NotModified    // 304 - no body allowed

// Streaming
type EventStream[A]  // 200 - SSE stream, typed events encoded via Encoder[A, JsonValue]
type StreamResponse  // 200 - pull-driven byte stream with optional media type, content length, and trailers

// 4xx / 429 with protocol-required data on the wrapper itself
type Unauthorized[A]     // 401 - challenge becomes WWW-Authenticate, body encoded like Ok
type TooManyRequests[A]  // 429 - retryAfter becomes Retry-After (delta-seconds)

// Any other status with a body, via a phantom literal
type Status[Code <: Int & Singleton, A]  // e.g. Status[203, Report]
```

The compiler maps each response type to its eru-http `StatusCode` and enforces `allowsResponseBody` and `requiredHeaders` constraints. For example:

- `Created[A]` -> status 201 -> `requiredHeaders = Set("Location")` -> Location derived from the matched path template and substituted path parameters, or taken unchanged from an explicit `Uri` (see Section 10.1)
- `NoContent` -> status 204 -> `allowsResponseBody = false` -> parameterized `NoContent[A]` is a compile error
- `Ok[A]` -> status 200 -> body is encoded via `Encoder[A, JsonValue]` and serialized
- `EventStream[A]` -> status 200 -> sets `Content-Type: text/event-stream`, `Cache-Control: no-cache`, `Connection: keep-alive`
- `StreamResponse` -> status 200 -> `Body.Stream` or `Body.StreamWithTrailers`: `chunks: Eru[Nothing, ChunkStream]` is pull-driven, `mediaType` becomes `Content-Type` when present (no header when `None`), `contentLength = Some(n)` writes fixed-length framing and `None` writes chunked framing, and `trailers = Some(...)` writes response trailers and requires `contentLength = None` (RFC 9112 Section 7.1.2). Upstream `eru-http` validates trailer fields with `TrailerLimits.default` (64 fields, 8 KiB); chunk and trailer producer failures occur after response headers. `EventStream[A]` remains the typed SSE wrapper and `StreamResponse` is the general byte-stream and trailer wrapper; `Ok[Body]` and raw `Body` remain the open-schema escape hatch.

### 3.4 Router Binding

```scala
val app = Router.builder
  .post("/workspaces/:workspaceId", createWorkspace)
  .get("/workspaces/:workspaceId", getWorkspace)
  .delete("/workspaces/:workspaceId", deleteWorkspace)
  .get("/workspaces", listWorkspaces)
  .build
```

Each `.post(...)`, `.get(...)` etc. is an `inline def` that triggers the compile-time pipeline.

### 3.5 Context Functions

Ambient request state (request ID, raw request, raw headers) is threaded via Scala 3 context functions without polluting business logic signatures:

```scala
type Endpoint[E, A] = RequestContext ?=> Eru[E, A]

// RequestContext provides:
trait RequestContext {
  def requestId: UUID
  def rawRequest: Request[Body]
  def rawHeaders: Headers
  def startTime: Long
}

// Accessed implicitly in business logic:
def createWorkspace(...): Endpoint[DomainError, Created[Workspace]] = {
  val ctx = summon[RequestContext]
  Logger.info(s"[${ctx.requestId}] Creating workspace")
  // ...
}
```

Note that `rawRequest` is available for escape-hatch scenarios where the typed extraction model doesn't cover a use case.

## 4. The Compile-Time Pipeline

When the compiler encounters `Router.builder.post("/workspaces/:workspaceId", createWorkspace)`, an `inline def` backed by a `Quotes` macro executes the following phases:

### Phase 1: Path Verification

The macro receives the path string as a literal `Expr[String]` and the handler as an `Expr[Function]`. It:

1. Parses the path string at compile time, extracting segments and parameter placeholders (`:workspaceId`)
2. Inspects the handler's `TypeRepr` to find all `Path[T]` parameters and their names
3. Verifies a 1:1 correspondence between path placeholders and `Path[T]` parameters
4. Verifies that a `FromPathSegment[T]` given instance exists for each `Path[T]`

Mismatches are compile errors following the Arda ecosystem convention (header + details + hint):

```
error: Cannot bind POST /workspaces/:workspaceId to createWorkspace:
       path parameter ':workspaceId' has no corresponding Path[_] parameter.

  Found Path parameters: [orgId: Path[UUID]]
  Expected: workspaceId

  Hint: Rename the parameter or update the path template.
```

### Phase 2: Method Constraint Verification

The macro knows the HTTP method from the router method (`.post(...)` -> `POST`).
`RouteMacros.verifyMethodConstraints` hardcodes `allowsBody = false` for `GET`, `HEAD`,
`DELETE`, and `TRACE` and `requiresBody = true` for `POST`, `PUT`, `PATCH`, and `QUERY`:

- A disallowed body marker (for example `Json[A]`, `Coded[A]`, `Form[A]`, or `BodyStream` on `GET`) is a compile error
- A required body marker missing from `POST`, `PUT`, `PATCH`, or `QUERY` is a compile error
- A handler declares at most one request-body marker among `Json[A]`, `Coded[A]`, `Form[A]`, and `BodyStream`; more than one is a compile error that lists the markers and suggests moving other values to path, query, or header parameters (M26)
- `HEAD` response bodies are stripped at runtime by `Router.toHandler` with `Content-Length` preserved, not rejected by a compile-time response-body predicate

The M23 increments add request streaming through `BodyStream`, the first-class response
streaming/trailer wrapper `StreamResponse`, middleware-aware `start` and `withAcme` overloads, and
the live HTTP/1.1 and HTTP/2 protocol matrix. `Ok[Body]` and `RequestContext.rawRequest` remain the
open-schema and raw escape-hatch paths.

Violations are compile errors:
```
error: Cannot bind GET /workspaces/:workspaceId to getWorkspace:
       GET does not allow a request body, but handler declares 'cmd: Json[CreateWorkspaceCommand]'.

  Hint: Use POST or PUT for endpoints that accept a request body.
```

### Phase 3: Instance Validation

Before generating any code, the macro validates that all required typeclass instances exist, following the upfront validation pattern used throughout the Arda ecosystem (Valar's `Derivation.scala`, Sarati's `Decoder`):

- `FromPathSegment[T]` for every `Path[T]`
- `FromQueryParam[T]` for every `Query[T]`
- `FromHeader[T]` for every `Header[T]`
- `Decoder[JsonValue, T]` for every `Json[T]`
- `Validator[T]` for every `Json[T]` and `Form[T]`
- `Encoder[A, JsonValue]` for the response body type `A`

All missing instances are collected and reported together:

```
error: Cannot bind POST /workspaces/:workspaceId to createWorkspace:
       missing typeclass instances for 2 parameters.

  1. Parameter 'cmd: Json[CreateWorkspaceCommand]'
     Missing: Decoder[JsonValue, CreateWorkspaceCommand]
     Add: given Decoder[JsonValue, CreateWorkspaceCommand] = Decoder.derived

  2. Parameter 'cmd: Json[CreateWorkspaceCommand]'
     Missing: Validator[CreateWorkspaceCommand]
     Add: given Validator[CreateWorkspaceCommand] = Validator.derive
```

### Phase 4: Extractor Generation

For each handler parameter, the macro generates extraction code based on its marker type:

**Path[T]**: Extracts the string segment from the matched URI position, percent-decodes it as UTF-8 per RFC 3986, and passes the decoded value to `FromPathSegment[T].parse(segment)`. eru-http delivers raw byte-faithful paths; decoding runs once in the router after the trie matches the path and method, so `+` stays a literal plus. A malformed percent escape, invalid UTF-8, or a decoded `/` or `\` (`%2F`, `%5C`) produces a 400 path extraction error, and the handler does not run. Automatic `Created` Location derivation re-encodes substituted path parameters as RFC 3986 path segments.

**Query[T]**: Extracts from `Uri.queryParam(name)`, passes to `FromQueryParam[T].parse(value)`. `Query[Option[T]]` makes the parameter optional.

**Header[T]**: Extracts from `Headers.getFirst(name)`, passes to `FromHeader[T].parse(value)`. Header name derived from the `FromHeader[T].headerName` method.

**Json[T]**: Generates the full Girdle pipeline:
1. Read body string from `Request[Body]` via eru-http's `Body` type
2. Parse JSON via Rumil's `parseJson` -> `Result[ParseError, JsonValue]`
3. Decode AST via Sarati's `Decoder[JsonValue, T].decode` -> `Result[DecodeError, T]`
4. Validate via Valar's `Validator[T].validate` -> `ValidationResult[T]`

Each stage short-circuits on failure, accumulating errors into the unified error type.

### Phase 5: Response Encoder Generation

The macro inspects the return type (`Created[Workspace]`, `Ok[Workspace]`, `NoContent`, etc.) and generates:

1. Status code selection from the response type
2. Body encoding via Sarati's `Encoder[A, JsonValue]` (when `allowsResponseBody`)
3. Required header injection (Location for 201, etc.)
4. Content-Type header (`application/json` for JSON-encoded bodies)

### Phase 6: OpenAPI Schema Extraction

The same macro invocation that generates extractors also generates OpenAPI metadata:

1. Path template and method from the router binding
2. Request parameter schemas from `Path[T]`, `Query[T]`, `Header[T]` types via `Mirror`
3. Request body schema from `Json[T]` via `Mirror.ProductOf[T]` field traversal
4. Response schema from the response type's body parameter via `Mirror`
5. Error response schemas from the endpoint's error type (`E` in `Endpoint[E, A]`)

This metadata is accumulated into a compile-time registry and materialized as an OpenAPI 3.1 specification. The schema is generated from the same types the compiler enforces, with known open and lossy mappings: `Map` and unsupported or unknown types emit an inline open `{}` schema; `BigInt` and `BigDecimal` emit `DoubleSchema` (`number`) without precision modeling; raw `Body` and `Ok[Body]` emit an open `{}` schema; `StreamResponse` and `BodyStream` emit open `*/*` content with a `{}` schema. Components reject duplicate names and the reserved names `FieldError` and `ProblemDetails`, and nested component fields reference the assembled component registry. M16 and M17 tests validate the emitted specification; the generated spec does not claim exact mappings for those open or lossy cases.

Schemas can be enriched with descriptions, examples, and constraints via Scala 3 annotations:

```scala
case class CreateWorkspaceCommand(
  @description("Display name for the workspace") name: String,
  @description("Optional description") @example("My project workspace") description: Option[String]
)
```

## 5. The Girdle: Inbound Request Pipeline

The Girdle is the multi-stage validation pipeline that transforms raw HTTP bytes into validated domain objects. Each stage produces structured errors that are accumulated and unified.

### Stage 1: eru-http (Transport)

eru-http's `NativeHttpServer` handles TCP, TLS, HTTP/1.1 and HTTP/2 parsing, and dispatches `Request[Body]` on a Virtual Thread. By the time Melian receives the request, HTTP protocol parsing is complete and the request is a fully-typed eru-http value with opaque-typed `Method`, `StatusCode`, `Uri`, and `Headers`. Protocol selection (plaintext HTTP/1.1 with prior-knowledge h2c, TLS ALPN `h2` preference with HTTP/1.1 fallback) and streaming transport limits are described in Section 9.

### Stage 2: Melian Router (Dispatch)

The compiled router matches the request path and method together against registered route templates and selects the handler. At each segment the trie tries its literal child before its parameter child and backtracks when a branch has no handler for the requested method. If no branch matches the path, the router returns 404. If at least one branch matches the path but none has the requested method, the router returns 405 with an `Allow` header listing the combined methods of every matching branch (using `Response.methodNotAllowed(allowedMethods)`).

### Stage 3: Melian Extractor (Structural)

The compile-time-generated extractor pulls path segments, query parameters, and headers from the typed `Request[Body]`. eru-http delivers raw byte-faithful paths; the router percent-decodes each matched path parameter as UTF-8 per RFC 3986 before `FromPathSegment[T]` runs, so extraction receives decoded values and `+` stays a literal plus. Malformed escapes, invalid UTF-8, and encoded path separators (`%2F`, `%5C`) answer 400 path extraction errors without invoking the handler. Automatic `Created` Location derivation re-encodes substituted path parameters as RFC 3986 path segments.

### Stage 4: Rumil (Syntax)

For `Json[A]` / `Coded[A]` parameters, the request `Content-Type` is validated first (see Section 10.2), then the request body string is parsed via Rumil:

```
String -> Result[ParseError, JsonValue]   (or XmlNode, YamlDocument)
```

Rumil produces Sarati's AST types directly (they share types -- e.g., `org.ardaproject.sarati.ast.json.JsonValue`). Parse errors carry line, column, and offset information via Rumil's `Location` type. After parsing, JSON, XML, and YAML request bodies are checked iteratively against a shared maximum nesting depth of 64; deeper payloads fail with a typed `DecodeFailed` (HTTP 400 `application/problem+json`) without a `StackOverflowError`.

**Resilient parsing mode** (implemented). JSON body parsing is resilient by default: a syntax error is recovered at structural boundaries (object members, array elements), producing `Result.Partial(value, errors, consumed)` -- a best-effort AST *and* the syntax errors in one pass. Subsequent Sarati and Valar stages process the partial AST and add their own errors, so a single malformed request returns comprehensive feedback across all three pipeline stages. Recovered errors surface as decode warnings (`RequestContext.warnings` for Endpoint handlers, `X-Melian-Warnings` on the response).

For endpoints that require strict parsing (reject on any error), wrap the marker in `Strict`:

```scala
def importData(
  data: Strict[Json[ImportPayload]]  // strict mode: no recovery, fail on first error
): Endpoint[ImportError, Ok[ImportResult]] = { ... }
```

The wrapper is a transparent alias (`type Strict[Body] = Body`), so the handler's parameter type
stays the decoded type itself and the marker exists only for the compile-time extractor. The
original design sketched a two-argument `Json[A, Strict]`; Scala 3 has no default type arguments for
type aliases, so that spelling would have forced `Json[A, Resilient]` onto every existing route (or
a value-level cast to satisfy a marker conjunct). The wrapping alias costs neither.

**Lossless parsing mode** (planned; unblocked -- rumil 1.0.0-alpha.5 ships the JSON increment: a `Language` instance for JSON and the batch lossless entry `JsonLossless.parseJsonLossless` with an incremental-reparse bundle). For advanced use cases (custom DSL endpoints, interactive editors, live validation), Rumil can produce a `GreenNode` lossless syntax tree instead of an AST value. GreenNode preserves all source text including whitespace, comments, and error regions (`TokenKind.Error`). The `RedTree` wrapper provides position-aware navigation (`nodeAt(offset)`, parent/sibling traversal, `validate` to collect all errors). This enables applications like:

- Live parsing feedback via SSE or WebSocket (parse as the user types, push errors back)
- Incremental re-parsing (only reparse the edited subtree via `findReparseRegion`)
- Source-position mapping between parse errors and the original input

GreenNode/RedTree is not part of the default Girdle pipeline -- it's an opt-in capability for endpoints that need it.

Note: Rumil parses the complete body string, not a stream. This is the standard model for structured request bodies. For streaming request bodies (large uploads, chunked transfers), declare a `BodyStream` parameter: the extractor passes a `BodyStream` handle carrying the upstream `Body` and `InboundTrailers`, with `chunks: Eru[Nothing, ChunkStream]`, `mediaType`, and `contentLength`; `RequestContext.rawRequest` remains the escape hatch. `BodyStream` does not buffer the body, validate `Content-Type`, or parse and decode it. `eru-http` enforces `maxRequestSize` and HTTP/2 receive-window flow control. The handler pulls `ChunkStream.pull` to clean `None`, which is required for keep-alive reuse and trailer availability; stopping early discards the connection as eru-http specifies. Request trailers are read through `BodyStream.trailers.read`: `read` is a non-blocking snapshot that reports `Unavailable` until clean `None`, then `Available(fields)` with validated fields in input order (or `Available(Nil)` for fixed-length and bodyless requests), and reports `Failed(error)` after an observed failed pull. Trailer validation uses eru-http `TrailerLimits.default` (64 fields, 8 KiB). Unconsumed or partially consumed streaming bodies remain `Unavailable`.

### Stage 5: Sarati (Structure)

The `JsonValue` AST is decoded into the target case class via Sarati's macro-derived `Decoder[JsonValue, T]`:

```
JsonValue -> Result[DecodeError, T]
```

Sarati reports missing fields, type mismatches, and invalid values with field paths. The `AstStruct[JsonValue]` typeclass bridges the JSON AST to Sarati's format-agnostic decoding logic, meaning the same decoder derivation works for YAML and XML ASTs. TOML exists as an upstream Rumil parser and Sarati AST capability, not as a Melian request-body pipeline format: Melian's `Coded[A]` dispatch supports JSON, XML, and YAML only.

### Stage 6: Valar (Domain)

The decoded case class is validated via Valar's macro-derived `Validator[T]`:

```
T -> ValidationResult[T]
```

Valar accumulates all constraint violations (non-empty strings, ranges, custom business rules) with field paths and error codes. Constraints are opt-in per Valar 0.6.0 semantics -- built-in validators are pass-through by default, and constraint validators (`nonEmpty`, `inRange`, `regexMatch`, etc.) are composed explicitly.

### Error Unification

All pipeline errors are unified into a single response type following RFC 9457 (Problem Details for HTTP APIs):

```scala
enum RequestError {
  case ExtractionFailed(errors: Vector[ExtractionError])  // path/query/header
  case ParseFailed(errors: List[String])                  // Rumil: malformed body
  case DecodeFailed(errors: List[String])                 // Sarati: structural mismatch
  case ValidationFailed(errors: Vector[FieldError])       // Valar: constraint violations
  case BodyMissing                                        // Body required but absent
  case UnsupportedMediaType(expected: List[MediaType], actual: Option[MediaType])
  case NotAcceptable(supported: List[MediaType], acceptHeader: String)
  case Composite(extraction: Vector[ExtractionError], body: Vector[RequestError])
}
```

Errors from all pipeline stages coexist in a single response. Path, query, and header extraction errors are collected in parallel. Body errors accumulate across Rumil, Sarati, and Valar stages. `RequestError.combine` flattens the extraction entries and keeps body errors in order; when only extraction errors or a single body error are present, the response uses that group's individual case, and otherwise it uses `Composite(extraction, body)`. A single malformed request returns comprehensive feedback in one round-trip. Extraction entries render first, in parameter order, and body entries follow in body-error order tagged with `in: "body"` and a `stage` of `parse`, `decode`, `validation`, `body_missing`, or `unsupported_media_type`:

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "detail": "3 error(s)",
  "errors": [
    {"in": "path", "field": "workspaceId", "detail": "Invalid UUID"},
    {"in": "header", "field": "Authorization", "detail": "Missing required header: Authorization"},
    {"in": "body", "stage": "decode", "detail": "Decode failed: ..."}
  ]
}
```

A validation entry carries `{"in": "body", "stage": "validation", "path": "email", "detail": "must not be empty"}` and an optional `code`. The status is 400 when any extraction, parse, decode, or body-missing error exists. It is 422 only when the body parsed and decoded and every failure is a validation error. Unsupported media types answer 415 and unacceptable `Accept` headers answer 406. OpenAPI `ProblemDetails` and `FieldError` schemas align with these entry variants (M16).

Routers and server entry points render `RequestError` through `ErrorSanitizer.production` by default: `Router.builder...build` and `Router.fromRoutes` default to it, and `MelianServer` entry points serve `router.toHandler` without replacing the router's sanitizer. `ErrorSanitizer.development` is an explicit opt-in value, not an implicit given: pass `build(using ErrorSanitizer.development)` or `fromRoutes(routes)(using ErrorSanitizer.development)`.

Production sanitization replaces each extraction message with its generic source message (`Invalid path parameter`, `Invalid query parameter`, `Invalid header value`) and clears `expected` and `actual` while keeping `source` and `field`; replaces parse and decode details with `Malformed request body` and `Invalid request body structure`; strips validation `code` while keeping `path` and `message`; leaves `BodyMissing` and `UnsupportedMediaType(expected, None)` unchanged; replaces a client media type in `UnsupportedMediaType(expected, Some(_))` with `MediaType("unknown", "unknown")` while keeping `expected`; replaces the `Accept` header in `NotAcceptable` with `[redacted]` while keeping `supported`; and recurses into every `Composite` body error. `Header[BearerToken]` parse errors carry `actual = None` and the fixed `Bearer <token>` format hint in both sanitizer modes, so the client Authorization value does not appear in error data.

## 6. The Reverse Girdle: Outbound Response Pipeline

### Encoding

When business logic returns a value (e.g., `Created(workspace)`), the framework:

1. Determines the status code from the response type wrapper (Created -> 201)
2. Encodes the body via Sarati's `Encoder[A, JsonValue]` -> `JsonValue`
3. Serializes the `JsonValue` to a JSON string
4. Constructs the eru-http `Response[Body]` with appropriate headers

### Protocol Enforcement

The response construction uses eru-http's protocol-correct factory methods directly:

- `Created[A]` -> `Response.created(locationUri, body)` which sets both status 201 and the Location header
- `NoContent` -> `Response.noContent` which sets status 204 with no body
- `Ok[A]` -> `Response.ok(body)` with Content-Type from the encoder

For status codes with `requiredHeaders` (401 -> WWW-Authenticate, 405 -> Allow, 429 -> Retry-After), the response type must carry the required data. The wrappers:

```scala
Unauthorized("Bearer realm=\"api\"", body)      // 401 - challenge becomes WWW-Authenticate
TooManyRequests(90.seconds, body)               // 429 - duration becomes Retry-After
// 405 - the allowed methods are derived from the router (all methods registered for the path)
// This is automatic -- the router knows which methods are bound
```

Any other body-carrying status is served by the phantom-typed `Status[Code, A]`, whose literal code
the macro validates at compile time: the code must be in 100-599, must allow a response body, and
must not require headers (statuses with mandatory headers have the dedicated wrappers above, and 405
is router-derived).

### Error Rendering

Implemented as a three-tier precedence model.

```scala
// 1. Endpoint tier: an ErrorRenderer[E] given in scope at the route's registration site wins.
given ErrorRenderer[DomainError] with {
  def render(error: DomainError): Eru[Nothing, Response[Body]] = error match {
    case DomainError.NotFound(id) => Eru.succeed(Response(StatusCode.NotFound, Headers.empty, Body.text(s"Resource $id not found")))
    case DomainError.Conflict(msg) => Eru.succeed(Response(StatusCode.Conflict, Headers.empty, Body.text(msg)))
  }
}

// 2. Group/global tier: the builder-level renderer active where the route is registered. It is a
//    PartialFunction over the (type-erased) error; errors it does not claim fall through to tier 3.
val app = Router.builder
  .errorRenderer { case e: DomainError.NotFound => renderNotFound(e) }  // tier for later routes
  .get("/workspaces/:id", getWorkspace)
  .build

// 3. Built-in fallback: RFC 9457 problem+json 500 without any error detail. Always available.
```

Precedence: endpoint-level given > builder-level renderer > built-in problem details. The
`errorRenderer` call is a cursor on the builder: it applies to routes registered after it, so a
renderer set before a section of routes acts as that group's tier, and one set before everything
acts as the global tier.

`ErrorRenderer[Nothing]` still covers infallible handlers (their error channel is uninhabited).

The default `ProblemDetailsRenderer` produces RFC 9457 JSON:

```json
{
  "type": "about:blank",
  "status": 404,
  "title": "Not Found",
  "detail": "Workspace abc-123 does not exist"
}
```

`Router` renders `RequestError` through `ProblemDetails.render` after applying the router's `ErrorSanitizer`: `ErrorSanitizer.production` by default, with `ErrorSanitizer.development` an explicit opt-in for detailed diagnostics. `ProblemDetails.render` itself does not sanitize; the production redaction markers (`unknown/unknown` and `[redacted]`) render through the ordinary detail fields.

Handler-propagated `HttpError` values follow the domain-error path: the endpoint `ErrorRenderer[E]` given, the builder renderer when defined for the value, or the built-in 500 problem+json fallback. Without an explicit `ErrorRenderer[HttpError]` given, a handler-propagated `HttpError.PayloadTooLarge` therefore renders as the built-in 500 response; a caller that wants a specific status supplies a renderer (the M23 live cap test uses a test-local `ErrorRenderer[HttpError]` for 413). Server-level parser and `eru-http` errors, such as HTTP/2 `RST_STREAM` handling or server-level `PayloadTooLarge` mapping, are documented in `eru-http`.

## 7. Execution Model

Melian has no async state machines, reactive streams, or callback chains. The entire pipeline executes synchronously on a Virtual Thread managed by eru-http's `NativeHttpServer`:

1. eru-http accepts a TCP connection and spawns a Virtual Thread
2. HTTP request is parsed into `Request[Body]`
3. The compiled router matches the path and method
4. Melian's generated extractor runs the Girdle pipeline synchronously
5. The developer's `Eru` business logic executes, potentially forking fibers or suspending
6. The response is encoded and written back

This model scales to 100K+ concurrent connections via Virtual Threads (~10KB per thread) without the complexity of reactive programming.

### Backpressure

For endpoints that produce streaming responses (`EventStream[A]`), backpressure is inherent in the model: the Virtual Thread blocks on socket writes when the client can't keep up. No explicit flow control mechanism is needed.

For endpoints that consume large inputs, declare a `BodyStream` parameter and pull `ChunkStream.pull` for demand-driven consumption; `RequestContext.rawRequest` remains the escape hatch. `BodyStream` does not buffer the body, and `eru-http` enforces `maxRequestSize` and HTTP/2 flow control; request trailers follow the `Unavailable`/`Available(fields)`/`Failed(error)` semantics in Section 5, Stage 4. Most endpoints use `Json[A]`, which reads the complete body.

## 8. Typeclasses

### Extraction Typeclasses

```scala
// Parse a path segment string into a typed value
trait FromPathSegment[A] {
  def parse(segment: String, paramName: String): Eru[ExtractionError, A]
}
// Built-in: String, UUID, Int, Long, Boolean

// Parse a query parameter string into a typed value
trait FromQueryParam[A] {
  def parse(value: String, paramName: String): Eru[ExtractionError, A]
}
// Built-in: String, Int, Long, Boolean, Double, UUID, Option[A]

// Parse a header value into a typed value
trait FromHeader[A] {
  def headerName: String
  def parse(value: String): Eru[ExtractionError, A]
}
// Built-in: Authorization, BearerToken, Accept, ContentType
```

### Body Pipeline Typeclasses (from Arda ecosystem)

These already exist and are reused directly:

```scala
// Rumil: String -> AST
parseJson(input: String): Result[ParseError, JsonValue]

// Sarati: AST -> typed value (macro-derived)
trait Decoder[From, +To] {
  def decode(value: From): Result[DecodeError, To]
}

// Sarati: typed value -> AST (macro-derived)
trait Encoder[-A, To] {
  def encode(value: A): To
}

// Valar: typed value -> validated typed value (macro-derived)
trait Validator[A] {
  def validate(a: A): ValidationResult[A]
}
```

### Error Rendering Typeclass

```scala
trait ErrorRenderer[E] {
  def render(error: E): Eru[Nothing, Response[Body]]
}
```

## 9. Streaming and Real-Time Endpoints

### Server-Sent Events

eru-http has first-class SSE support with `ServerSentEvent`, `Response.sse`, and `ChunkStream`. Melian provides a typed wrapper:

```scala
def orderUpdates(
  orderId: Path[UUID],
  auth:    Header[Authorization]
): Endpoint[DomainError, EventStream[OrderEvent]] = {
  EventSource.subscribe(orderId).map(EventStream(_))
}
```

The generated response code:
1. Sets status 200 with `Content-Type: text/event-stream`, `Cache-Control: no-cache`, `Connection: keep-alive`
2. Each event is encoded via `Encoder[A, JsonValue]` and wrapped as a `ServerSentEvent.data`
3. Events are pushed through eru-http's `ChunkStream` using `ServerSentEvent.toChunk`

The `EventStream[A]` type wraps a pull-based `EventSource[A]`: each event is encoded via
`Encoder[A, JsonValue]` and emitted as a `ServerSentEvent.data`; a source whose element type is
`ServerSentEvent` passes through verbatim for full control of `event:`/`id:` fields. Backpressure
is natural -- the Virtual Thread blocks on writes when the client falls behind. A source failure
terminates the stream mid-flight (status and headers are already on the wire), and there is no
completion or disconnect hook -- sources backed by producers must be bounded or self-cleaning.

SSE endpoints enable any push-based pattern: live notifications, progress tracking, dashboard updates, streaming computation results, or real-time validation feedback.

### Response streams and trailers

`StreamResponse` carries a general 200 OK byte stream with optional metadata:

```scala
def download(
  id: Path[UUID]
): Endpoint[DomainError, StreamResponse] =
  Eru.succeed(
    StreamResponse(
      chunks = Eru.succeed(ChunkStream.fromString("data")),
      mediaType = Some(MediaType.applicationOctetStream),
      contentLength = None,
      trailers = Some(Eru.succeed(List("X-Checksum" -> "abc123"))),
    )
  )
```

`chunks` is a pull-driven `Eru[Nothing, ChunkStream]`: the wrapper and route encoding do not evaluate or buffer it, and upstream `eru-http` pulls chunks with backpressure and `responseWriteTimeout` write deadlines. `mediaType` becomes the `Content-Type` header when present and adds no header when `None`. `contentLength = Some(n)` writes fixed-length framing and `None` writes chunked framing. `trailers = Some(...)` supplies an `Eru[HttpError, List[(String, String)]]` producer evaluated after the chunk stream reaches clean `None`; it requires `contentLength = None` and route encoding rejects `contentLength = Some` with `HttpError.InvalidResponse` without pulling chunks or evaluating the trailer effect. Upstream `eru-http` validates trailer fields with `TrailerLimits.default` (64 fields, 8 KiB), and chunk or trailer failures occur after response headers are sent.

`StreamResponse` maps directly to upstream `Body.Stream` (no trailers) or `Body.StreamWithTrailers` (trailers). SchemaGen and OpenAPI document the response as open `*/*` content with schema `{}` and omit the conditional 406 because the response does not negotiate `Accept`. `EventStream[A]` stays the typed SSE wrapper; `Ok[Body]` and raw `Body` remain the open-schema escape hatch for source compatibility.

### Protocol matrix and transport limits

Protocol negotiation and transport limits are owned by upstream `eru-http`'s `NativeHttpServer`,
`HttpWriter`, `H2ServerConnection`, and `HttpServerConfig`; the live tests pin the Melian
integration without duplicating the transport implementation.

Plaintext listeners serve ordinary HTTP/1.1 clients and prior-knowledge h2c. When `enableHttp2` is
`true` (the default), a connection whose bytes match the 24-byte HTTP/2 client connection preface is
routed to HTTP/2; other connections stay on HTTP/1.1, including HTTP/1.1 `Upgrade: h2c` requests
(cleartext upgrade is not implemented, so those requests remain HTTP/1.1). With
`enableHttp2 = false`, a full h2c preface is rejected as an invalid HTTP/1.1 request (400) while
ordinary HTTP/1.1 requests continue to serve.

TLS listeners offer ALPN `h2` then `http/1.1` when `enableHttp2` is `true` (the default): a client
offering both negotiates `h2`, and a client offering only `http/1.1` negotiates `http/1.1`. Setting
`enableHttp2 = false` offers only `http/1.1`, forcing HTTP/1.1 even when the client prefers `h2`.
HTTP/3 is a later upstream protocol preference and is out of scope here.

`EventStream[A]` (SSE), `StreamResponse` (pull-driven chunks, fixed or chunked framing, and
response trailers), and `BodyStream` (streaming request bodies and request trailers) work over both
HTTP/1.1 and HTTP/2. Over HTTP/1.1, `StreamResponse` with `contentLength = None` and response
trailers use chunked framing, and `trailers = Some(...)` requires `contentLength = None`; request
bodies and request trailers arrive through the upstream chunked parser. Over HTTP/2, streaming
responses use DATA frames and optional trailing HEADERS with END_STREAM, and streaming request
bodies use DATA frames with request trailers arriving as a trailing HEADERS frame. Both directions
validate trailer fields with `TrailerLimits.default` (64 fields, 8 KiB).

`maxRequestSize` bounds streaming request bodies in both protocols (the HTTP/1.1 parser stream and
HTTP/2 DATA/SETTINGS accumulation); an oversized pull fails with `HttpError.PayloadTooLarge`, and
the HTTP/2 server resets the stream with `RST_STREAM(ENHANCE_YOUR_CALM)`. HTTP/2 receive-window and
send-window flow control apply to streaming request and response bodies. `responseWriteTimeout`
bounds a pending response write or flow-control wait rather than stream lifetime: headers, body
chunks, trailers, and error responses on HTTP/1.1 and response frames plus send-window waits on
HTTP/2 expire and close the connection, while healthy SSE idle gaps with no pending write do not
start the deadline (upstream `eru-http` `HttpServerConfig.responseWriteTimeout` and
`ResponseWriteTimeoutSpec`). Melian-level security rows belong to [`SECURITY.md`](SECURITY.md) in this directory; transport,
TLS, HTTP/1.1, HTTP/2, and generic limits are documented in [`../eru-http/SECURITY.md`](../eru-http/SECURITY.md).

### WebSocket Endpoints

Implemented on top of eru-http's RFC 6455 support (`WebSocketHandshake`, `WebSocketFrame`,
`WebSocketMessage`, `WebSocketHandler`):

```scala
def liveSession(
  sessionId: Path[UUID],
  auth:      Header[Authorization]
): WebSocketEndpoint[ClientMessage, ServerMessage] = {
  session => sessionService.handleConnection(sessionId, session)
}

Router.builder.websocket("/live/:sessionId", liveSession).build
```

`WebSocketEndpoint[In, Out]` is a function from the typed session to
`Eru[WebSocketError | HttpError, Unit]`. `WebSocketSession[In, Out]` exposes `receive` (decodes the
next inbound message via `Decoder[JsonValue, In]` and `Validator[In]`), `send` (encodes via
`Encoder[Out, JsonValue]` to a text frame), `close`, `isOpen`, `subprotocol`, and `upgradeRequest`.

Dispatch: WebSocket routes register under `GET` -- the upgrade request is a GET. When the matched
request carries a valid upgrade, the route's marked parameters are extracted by the same Girdle
machinery (a failed extraction answers 400 problem+json before the upgrade), then the RFC 6455
handshake is performed by eru-http. A plain GET to a WebSocket path answers 426 Upgrade Required.

Inbound messages are decoded strictly: a message that fails parsing, decoding, or validation closes
the connection with 1003 (Unsupported Data) and fails `receive` with a
`WebSocketError.ProtocolViolation` carrying the detail, so a malformed peer cannot feed garbage into
business logic unbounded. Inbound WebSocket JSON messages share the 64-level nesting limit used by
request bodies; deeper messages are rejected as decode failures, closing the connection with 1003
and failing `receive`.

WebSocket endpoints support bidirectional, low-latency communication for interactive applications: collaborative editing, live dashboards, streaming queries, or any use case where request-response is insufficient.

### Combining Parsing with Real-Time

Rumil's resilient parser and lossless syntax trees (GreenNode/RedTree) compose naturally with SSE and WebSocket. An application can accept user input over WebSocket, parse it resiliently on each keystroke, and push structured feedback (errors, completions, partial results) back to the client in real time. The framework provides the transport and typed encoding -- the application defines what gets parsed and how results are streamed back.

## 10. Design Decisions

### 10.1 Location Header for 201 Created

**Decision: Automatic derivation from the matched template, with explicit override.**

Automatic `Created` Location derivation uses the matched path template and the decoded request path parameter values. Each template parameter is replaced by its request value, percent-encoded as an RFC 3986 path segment; literal template segments are copied unchanged. A template with no path parameters, such as `POST /workspaces`, derives `/workspaces`. No response-body identifier extraction exists: the macro does not read the `Created[A]` body to build the `Location` header.

For a resource URI that differs from the creation path, or when the response should carry scheme, authority, query, or fragment, the handler passes an explicit `Uri`:

```scala
def createWorkspace(...): Endpoint[DomainError, Created[Workspace]] = {
  Database.insert(workspaceId, cmd).map { ws =>
    val location = Uri.parse(s"https://example.com/workspaces/${ws.id}/dashboard").unsafeRunSync()
    Created(ws, location = Some(location))
  }
}
```

An explicit `Created(body, location = Some(uri))` overrides automatic derivation and preserves the supplied `Uri` unchanged, including scheme, authority, path, query, and fragment. `Response.withLocation` writes `uri.value`; `Uri.value` omits default ports 80 for `http` and 443 for `https`.

### 10.2 Content Negotiation

**Decision: JSON by default, opt-in multi-format via a declared `Header[Accept]`.**

Implemented. A `Coded[A]` request body dispatches on `Content-Type` across JSON, XML, and YAML; response-side negotiation engages when a handler declares an `Accept` header parameter.

Request bodies validate `Content-Type` before decoding. `Json[A]` accepts only `application/json`; `Coded[A]` accepts `application/json`, `application/xml`, and `application/yaml` and dispatches on the parsed media type; `Form[A]` accepts only `application/x-www-form-urlencoded`. The header is parsed with `MediaType.parse`, which trims the value and lowercases the type, subtype, and parameter names with `Locale.ROOT`; matching compares the parsed type and subtype against the declared media types and ignores parameters, so `Application/JSON` and `application/json; charset=utf-8` match `application/json`, while `text/plain; x=json`, `application/notjson`, and `application/xmlfoo` do not. A missing header or a parsed media type outside the declared list answers 415 `RequestError.UnsupportedMediaType`; malformed syntax answers 400 `RequestError.DecodeFailed` with a message naming `Content-Type`. An empty body answers 400 `RequestError.BodyMissing` before `Content-Type` validation. A missing `Coded[A]` `Content-Type` does not default to JSON.

- **Default**: All endpoints encode responses as `application/json` via `Encoder[A, JsonValue]`
- **Opt-in**: Endpoints that need multiple formats declare it via an `Accept` header parameter:

```scala
def getWorkspace(
  workspaceId: Path[UUID],
  accept:      Header[Accept]    // Triggers content negotiation
): Endpoint[DomainError, Ok[Workspace]] = { ... }
```

When `Header[Accept]` is present on a body-carrying route, the macro builds a `ResponseNegotiator`
from the encoders that exist for the body type: `Encoder[A, JsonValue]` is the baseline (required),
`Encoder[A, XmlNode]` and `Encoder[A, YamlValue]` are opt-in. A missing Accept header defaults to
JSON: negotiation selects `application/json`, and the `Header[Accept]` parameter receives
`Accept("application/json")`. An empty or whitespace-only Accept header also negotiates as missing.
For a present header, selection follows RFC 9110 Sections 12.5.1 and 12.5.2: for each offered media
type, the most specific matching media range determines its effective quality (an exact `type/subtype`
range beats `type/*`, which beats `*/*`; equally specific ranges resolve to the highest q-value). An
exact `application/json;q=0` range therefore makes JSON unacceptable even when `*/*;q=0.5` or
`application/*;q=0.5` is present. Offered types with effective quality above zero are selected by
effective quality, then specificity of the determining range, then server preference order (JSON,
XML, YAML). When no offered type has effective quality above zero, the answer is 406 Not Acceptable
as an RFC 9457 problem+json via the Girdle's `RequestError.NotAcceptable`. The negotiated media type
becomes the response's Content-Type.

Because the offered types are derived from encoder existence, the OpenAPI response documents exactly
the media types the endpoint can produce (see Section 6 of the OpenAPI module: multi-content
responses).

If no `Header[Accept]` parameter is declared, content negotiation is skipped entirely -- zero overhead.

### 10.3 Middleware Interop

**Decision: Compiled Melian routes produce eru-http `RequestHandler` values. Middleware wraps at the eru-http level.**

A compiled `Router` produces a `RequestHandler` (i.e., `Request[Body] => Eru[HttpError, Response[Body]]`). This is the exact type eru-http middleware operates on. Therefore:

```scala
val melianApp: RequestHandler = Router.builder
  .post("/workspaces/:workspaceId", createWorkspace)
  .get("/workspaces/:workspaceId", getWorkspace)
  .build
  .toHandler

// eru-http middleware wraps normally
val app = Middleware.logging(println)
  .andThen(Middleware.corsPermissive)
  .andThen(Middleware.requestId("X-Request-ID"))
  .andThen(Middleware.compressionDefault)
  .apply(melianApp)

// Mount on eru-http server
HttpServer.scoped(config)(app) { server => ... }
```

Melian does not introduce its own middleware abstraction. eru-http's `Middleware` type is simple, composable, and already has conditional application (`forPath`, `forMethod`, `when`). Duplicating this would add complexity without value.

For typed cross-cutting concerns (authentication, authorization), Melian uses context functions and the `Header[T]` extraction mechanism rather than middleware:

```scala
// Authentication is extracted and validated like any other parameter
def createWorkspace(
  auth: Header[BearerToken]  // Extracted, validated, typed
): Endpoint[DomainError, Created[Workspace]] = {
  val user = auth.claims  // Already validated by FromHeader[BearerToken]
  // ...
}
```

### 10.4 405 Method Not Allowed

**Decision: Automatic, derived from the router.**

When a request path matches one or more route templates but none has the registered method, the router automatically returns 405 with the combined `Allow` header. Lookup tries literal branches before parameter branches and backtracks, so the allowed methods are the union across every branch that matches the request path:

```scala
// Router knows: GET, POST, DELETE are bound to /workspaces/:workspaceId
// PUT /workspaces/abc-123 -> 405 with Allow: GET, POST, DELETE
```

This uses `Response.methodNotAllowed(allowedMethods: Set[Method])` from eru-http, which already sets the `Allow` header correctly.

## 11. Macro Conventions

Melian's macros follow the patterns established across the Arda ecosystem (Valar, Sarati, Rumil):

### Field Extraction

Use `Mirror.ProductOf[T]` with type-level recursive tuple descent:

```scala
Type.of[Labels] match {
  case '[EmptyTuple] => Nil
  case '[label *: rest] =>
    TypeRepr.of[label] match {
      case ConstantType(StringConstant(name)) =>
        name :: extractLabels[rest]
    }
}
```

### Instance Summoning

Validate ALL required instances upfront before generating any code. Collect all missing instances and report them together:

```scala
val missing = fields.flatMap { field =>
  Expr.summon[Decoder[JsonValue, field.tpe]] match {
    case Some(_) => None
    case None => Some(MissingInstance(field.name, field.tpe, suggestion))
  }
}
if missing.nonEmpty then
  report.errorAndAbort(formatError(missing), Position.ofMacroExpansion)
```

### Error Messages

Three-part format: header + numbered details + hint:

```
error: Cannot bind POST /path to handler: missing instances for N parameters.

  1. Field 'name' of type String
     Missing: Validator[String]
     Add: given Validator[String] = Validator.derive

  2. ...

Hint: Sarati and Valar provide derive methods for case classes.
```

### Reconstruction

Use the standard Arda pattern for assembling case classes from macro-extracted fields:

```scala
mirror.fromProduct(Tuple.fromArray(fieldValues.toArray))
```

## 12. Module Structure

```
melian/
  melian-core/       Type alias markers (Path, Query, Header, Json, Coded, Form, Strict),
                     response types (Ok, Created, NoContent, SeeOther, NotModified, EventStream,
                     StreamResponse, Unauthorized, TooManyRequests, Status), Endpoint and
                     WebSocketEndpoint types,
                     WebSocketSession/transport, RequestContext trait,
                     RequestError enum, ErrorRenderer typeclass,
                     extraction typeclasses (FromPathSegment, FromQueryParam, FromHeader, FormDecoder)

  melian-router/     Compile-time macro engine: inline Router methods,
                     path parsing, method constraint verification,
                     instance validation, extractor code generation,
                     response encoder generation (with content negotiation),
                     WebSocket upgrade dispatch, OpenAPI metadata extraction

  melian-openapi/    OpenAPI 3.1 spec materialization from compile-time metadata,
                     JSON Schema generation via Mirror traversal,
                     annotation support (@description, @example),
                     operationId emission, Swagger UI serving endpoint

  melian-server/     MelianServer entry points (serve / serveWith / start with drain),
                     middleware: StaticFiles, SecurityHeaders, ErrorPages, Health,
                     Csrf, Session, RateLimit

  melian-test/       MelianTestKit for calling endpoints directly without
                     a running server, request construction and response inspection
```

### Dependency Graph

```
melian-core  (depends on: eru-http-core)
     |
     v
melian-router  (depends on: melian-core, rumil-parsers, sarati, valar-core, eru-http-server)
     |
     +---> melian-openapi  (depends on: melian-core, sarati)
     |
     +---> melian-server  (depends on: melian-core, melian-router, eru-http-server)
     |
     +---> melian-test  (depends on: melian-core, melian-router)
```

## 13. Non-Goals

- **Templating / HTML rendering**: Melian is a general-purpose API/backend framework. Frontend rendering belongs to Rem (Dart) or any SPA framework. Static file serving is handled via the convenience layer (Section 14).
- **Compatibility with other effect systems**: Melian is built for Eru. No cats-effect or ZIO bridges.
- **Fluent builder API for middleware**: descoped. Middleware composition stays with `eru-http`'s `Middleware` and `MelianServer.serveWith`; `RouterBuilder` remains routes-only. CORS, logging, and health are composed through those, not registered on the builder.

## 14. Convenience Layer

Melian is the ergonomic way to use eru-http. Beyond the core Girdle (extraction, validation, encoding), a real web project needs infrastructure that isn't strictly HTTP but that every production deployment requires. Melian provides these as composable helpers that produce eru-http's canonical types and never wrap or replace them.

Status of the subsections below: static files, health/readiness, CSRF protection, session management, rate limiting, and the graceful-shutdown wrapper are implemented as `melian-server` middleware. CORS, request logging, request IDs, authentication, error handling, compression, and body limits are provided by `eru-http`'s `Middleware`; the fluent builder API sketched in the section bodies is descoped (see Section 13) -- compose these middlewares through `MelianServer.serveWith` instead. ACME is provisioned by eru-http's `eru-http-acme` module (1.1.0-alpha.2; TLS is that library's domain); Melian wires the result via `MelianServer.withAcme`.

### 14.1 Let's Encrypt / ACME Provisioning

**Implemented** in `melian-server` on top of eru-http's `eru-http-acme` module (1.1.0-alpha.2), which owns the protocol; Melian wires the result into `HttpServerConfig.withTls`.

```scala
MelianServer.withAcme(
  MelianServer.AcmeSettings(
    domain = "api.example.com",
    contactEmail = "admin@example.com",
    staging = false,                // true for Let's Encrypt staging
    storePath = Path.of("./certs"), // persistent certificate storage
    keyStorePassword = sys.env("ACME_KEYSTORE_PASSWORD"), // required, no default
  ),
  HttpServerConfig.localhost,
  router,
) { (server, acme) =>
  // acme.challengeAddress: the HTTP-01 listener; acme.provisioner.tlsConfig: the produced config
  server.start.map(println)
}
```

`keyStorePassword` is required and has no default. Construction rejects an empty or whitespace-only value with `IllegalArgumentException`, and `withAcme` forwards the caller-supplied password to `eru-http-acme`'s `AcmeConfig`.

Under the hood: `eru-http-acme` runs the RFC 8555 client (ES256 JWS, nonce management), persists the account key and issued material, and builds a PKCS12 keystore; the renewal loop re-issues before expiry and swaps the produced `TlsConfig`. The HTTP-01 challenge responder answers `/.well-known/acme-challenge/<token>` on the listener `withAcme` starts on `http01Port` (ACME validates on port 80). A still-valid stored certificate is reused without ACME traffic, so restarts are cheap. Melian doesn't manage TLS itself.

A middleware-aware overload `withAcme(acme, config, router, middleware)` applies `middleware(router.toHandler)` to the TLS application server only. The HTTP-01 challenge listener keeps the unwrapped `AcmeHttp01.challengeHandler`, and the existing no-middleware `withAcme(acme, config, router)` signature remains source compatible.

### 14.2 CORS Configuration

Provided by `eru-http`'s `Middleware.cors`; Melian does not reimplement it. Compose it with `MelianServer.serveWith`.

Declarative cross-origin resource sharing:

```scala
val app = Router.builder
  .cors(CorsConfig(
    allowOrigins = List("https://example.com", "https://app.example.com"),
    allowMethods = List(Method.GET, Method.POST, Method.PUT, Method.DELETE),
    allowHeaders = List("Authorization", "Content-Type"),
    maxAge = 3600.seconds,
  ))
  .post("/api/users", createUser)
  .build
```

Produces eru-http middleware that handles preflight `OPTIONS` requests and sets the appropriate `Access-Control-*` headers. Uses eru-http's `Method` and `HeaderName` types directly.

### 14.3 Health and Readiness Endpoints

Implemented as the `Health` object in `melian-server`: `Health.livenessHandler`, `Health.readinessHandler`, and `Health.middleware`.

Standard health check endpoints for orchestrators (Kubernetes, Docker, load balancers):

```scala
val app = Health.middleware(
  Health.Config(livenessPath = "/health", readinessPath = "/ready"),
  isReady = () => Eru.succeed(true)
)(router.toHandler)
```

`livenessHandler` answers 200 with plain text `ok` at the liveness path for `GET`; `readinessHandler` answers 200 with plain text `ok` when the readiness check returns `true` and 503 with plain text `not ready` when it returns `false`. `Health.middleware` runs liveness and readiness ahead of the router handler and passes unmatched requests through. The responses are plain `eru-http` handlers and set `Content-Type` from `Body.mediaType`.

### 14.4 Structured Request Logging

Provided by `eru-http`'s `Middleware.logging` and `Middleware.loggingSimple`; Melian does not reimplement it.

Automatic request/response logging with structured output:

```scala
val app = Router.builder
  .requestLogging(LogConfig(
    format = LogFormat.json,          // or LogFormat.common, LogFormat.combined
    includeHeaders = List("User-Agent", "Accept"),
    excludePaths = List("/health"),   // don't log health checks
    slowThreshold = 500.millis,       // flag slow requests
  ))
  .post("/api/users", createUser)
  .build
```

Logs request method, path, status, duration, request ID. Produces eru-http middleware: logging wraps the handler, not replaces it.

### 14.5 Static File Serving

Implemented as `StaticFiles` in `melian-server`, including ETag and conditional requests (`If-None-Match`, `If-Modified-Since`).

Serve static assets with cache headers and ETag support:

```scala
val app = Router.builder
  .staticFiles("/assets", Path.of("./static"),
    cacheControl = "public, max-age=31536000, immutable",
    etag = true,
  )
  .get("/api/data", getData)
  .build
```

Produces eru-http handler for matching paths. Sets `Content-Type` from file extension, `Cache-Control`, `ETag`, `Last-Modified`.

The middleware resolves the base directory when it is built and rejects a base directory that cannot be resolved or is not a directory. Each path component from the resolved base to the requested file is checked: every symlink under the resolved base answers 400, including dangling symlinks and symlinks whose target is inside the base. Lexical escapes answer 400. Missing files and directories pass through to the inner handler. Only regular files within `maxFileSize` (default 64 MiB, `StaticFiles.Config` field) are served, and larger files answer 413.

Conditional requests evaluate `If-None-Match` first with weak ETag comparison and ignore `If-Modified-Since` when `If-None-Match` is present. `If-Modified-Since` comparison truncates both instants to seconds. 304 responses carry `ETag` (when enabled), `Cache-Control`, and `Last-Modified`.

### 14.6 CSRF Protection

Implemented as `Csrf` in `melian-server` (double-submit cookie pattern):

```scala
val app = Csrf.middleware(Csrf.Config(
  cookieName = "__csrf",
  headerName = "X-CSRF-Token",
  secureCookie = true,
  sameSite = SameSite.Strict,
  httpOnly = true,
  tokenResponseHeader = Some("X-CSRF-Token"),
))(router.toHandler)
```

Safe requests (GET, HEAD, OPTIONS, TRACE, QUERY) pass through. When the browser has no CSRF cookie
yet, a cryptographically random token is issued via `Set-Cookie` (`Secure`, `HttpOnly` when
`httpOnly` is true, `SameSite`). When `tokenResponseHeader` is `Some(name)`, safe responses carry
the current or newly issued token in that header, so a single-page app can read the token and
return it in `headerName`; the token response header is set on safe responses only. State-changing
requests must present the same token in the cookie and in `headerName`; anything else answers 403
Forbidden. The comparison is constant-time.

`httpOnly` defaults to `true`. Setting `httpOnly = false` and `tokenResponseHeader = None` lets
JavaScript read the CSRF cookie directly (readable-cookie mode); this removes the `HttpOnly` XSS
mitigation for the token.

`Csrf.Config` does not validate `tokenResponseHeader` at construction. An invalid header name or
value fails when the middleware sets the response header with `HttpError.InvalidResponse` on a safe
request.

### 14.7 Session Management

Implemented as `Session` in `melian-server`:

```scala
val app = Session.middleware(Session.Config(
  cookieName = "sid",
  maxAge = 24.hours,
  secure = true,
  httpOnly = true,
  sameSite = SameSite.Lax,
  store = Session.InMemorySessionStore(maxEntries = 10_000),  // or a custom SessionStore (Redis, JDBC, ...)
))(router.toHandler)
```

Session data is accessed through the per-request handle:

```scala
def getMe: Endpoint[DomainError, Ok[User]] = {
  val session = Session.current.getOrElse(Eru.fail(DomainError.Unauthorized))
  session.getAs[User]("user")
    .map(user => Ok(user))
    .getOrElse(Eru.fail(DomainError.Unauthorized))
}
```

Values are JSON-encoded via Sarati codecs (`set`/`getAs` with `Encoder`/`Decoder`), so anything with
derived codecs stores round-trips losslessly. Sessions are lazy: the cookie is issued exactly when
the session is persisted (first write, or a write refreshing an existing one) or invalidated -- a
request that never touches the session neither stores nor sends anything. A client-presented id the
store does not know is never reused: the session is minted under a fresh id when first written
(session-fixation hygiene). `Handle.invalidate()` drops the store entry and expires the cookie. The
handle is scoped to the request's virtual thread (`Session.current`) rather than the
`RequestContext`: the context is built inside the generated route closure, which runs after the
middleware has resolved the session, and each request executes on its own virtual thread, so the
scoping is per-request by construction.

The in-memory store is bounded: `Session.InMemorySessionStore(maxEntries = 10_000)` accepts
`maxEntries` (default `10_000`) and an optional `nanoTime` clock hook used for expiry checks.
Expired entries are removed lazily on `load`. A `save` for an existing id replaces the entry in
place and succeeds at the cap. A `save` for a new id at the cap first sweeps expired entries; when
no expired entry can be evicted, the save fails the request with `HttpError.NetworkError` naming
the capacity and live entries are retained. `maxEntries` must be positive, and
`Session.Config.maxAge` must be positive and finite; construction rejects invalid values with
`IllegalArgumentException`.

The middleware resets `Session.current` to `None` on every request outcome: success, typed
failure, a synchronous throw while constructing the handler, and a defect escaping the handler
effect. Persistence and cookie updates run after `Session.current` is cleared, so store operations
do not observe the handle.

`Session.Config.maxAge` is validated at construction, but direct calls to
`InMemorySessionStore.save` with a non-positive or non-finite `ttl` are not validated by the store;
the middleware path supplies the validated `maxAge`. The store's hard entry cap and cleanup
guarantee are derived from the implementation (atomic slot reservation and the request finalizer),
not from a concurrency stress measurement.

### 14.8 Rate Limiting

Implemented as `RateLimit` in `melian-server` (fixed window per key):

```scala
val app = RateLimit.middleware(RateLimit.Config(
  limit = 100,
  window = 1.minute,
  keyExtractor = _.headers.getFirst("X-Api-Key").map(_.value).getOrElse("anonymous"),
  store = RateLimit.InMemoryRateLimitStore(), // or a custom RateLimitStore (Redis, ...)
))(router.toHandler)
```

Over-limit requests answer 429 Too Many Requests via eru-http's `Response.tooManyRequests`, with a
`Retry-After` header carrying the seconds left in the window. The key is whatever the `keyExtractor`
derives; the default keys on the resolved client address that eru-http exposes as
`Request.clientAddress` (TCP peer, PROXY-protocol-derived, or trusted-XFF-derived), falling back to a
global key for requests without one. The in-memory store enforces `maxTrackedKeys` (default 65536)
as a hard cap on tracked keys. When a new key arrives at the cap, the store first evicts windows
whose last hit is at least one full window old. If no expired window can be evicted, the request
answers 429 `Limited` with `Retry-After` set to the seconds until the earliest tracked window can be
evicted, and the new key is not inserted. Existing tracked windows keep their counts across cap
rejections and unrelated evictions. `maxTrackedKeys` on `InMemoryRateLimitStore` must be positive,
`limit` must be positive, and `window` must be positive and finite; construction rejects other
values with `IllegalArgumentException`. The rejection-versus-eviction policy may become
configurable later.

### 14.9 Graceful Shutdown

Implemented as `MelianServer.start`, returning a `RunningServer` with explicit lifecycle control:

```scala
val running = MelianServer.start(
  config = serverConfig,
  router = router,
  shutdown = ShutdownConfig(
    gracePeriod = 30.seconds,     // bound on the in-flight wait (gracefulShutdownTimeout)
    healthDuringDrain = false,    // /health returns 503 during drain
  ),
)

// later, explicitly:
running.stop
```

A JVM shutdown hook performs the same drain on SIGTERM/SIGINT: stop accepting new connections, let
in-flight requests complete (up to the grace period), then shut down. While draining, the health
path answers 503 so orchestrators stop routing traffic first (`healthDuringDrain = true` leaves the
health path untouched). `running.isDraining` exposes the state for custom readiness logic. The
bracket-scoped `serve`/`serveWith` entry points remain the right choice when the server's lifetime
is bounded by a resource scope.

Middleware-aware overloads `start(config, router, middleware)` and
`start(config, router, middleware, shutdown)` compose the handler as
`middleware(router.toHandler)`, matching `serveWith`; existing `start` signatures remain source
compatible. The drain-health wrapper stays logically outside the composed handler: when
`healthDuringDrain = false`, a draining `GET` to `healthPath` answers 503 before the middleware and
router run; when `healthDuringDrain = true`, the composed middleware-wrapped handler is used
directly.

### Design principle

Every convenience feature in this section:
- **Produces eru-http types** (`Response[Body]`, middleware, `RequestHandler`) and never wraps them
- **Is composable** via `.builder` chaining; features combine without interference
- **Is optional**; none are required, none have side effects at import time
- **Has sensible defaults**; zero-config works for development, explicit config for production

## 15. Ecosystem Integration

### Melian + Rem

The client generator is `arda_openapi`, a separate Dart project: its increment 1 (the OpenAPI 3.1 reader) is complete, and its tests pin the Melian spec shape. Melian emits a stable `operationId` per operation: one given explicitly on the route (`get("/p", h, operationId = "getUser")`) or, when omitted, derived deterministically from the method and path template (`GET /workspaces/:workspaceId` becomes `getWorkspacesByWorkspaceId`). Melian stays frontend-agnostic: the OpenAPI spec is the contract, and any client tooling can consume it.

Melian is the backend, Rem is the frontend. They share the Arda ecosystem but have zero dependency on each other.

**Independent use**:
- Melian serves any frontend (React, Vue, htmx, mobile apps) via standard HTTP + JSON
- Rem works with any backend (Melian, shelf, Express, Rails) or no backend (static site generation)

**Integrated use**:
- Melian generates OpenAPI 3.1 from endpoint types at compile time
- A Dart code generator reads the OpenAPI spec and produces typed client functions
- Rem components consume the typed data directly
- Both sides derive from the same endpoint types, so the OpenAPI contract tracks the implementation; the known open and lossy schema mappings listed in Section 4, Phase 6 remain

```
Melian endpoint types  ──compile──>  OpenAPI 3.1 spec
                                          │
                                     code generator
                                          │
                                     Dart client    ──>  Rem components
```

The integration point is the OpenAPI spec, a standard format that any tool can consume. The Arda-specific optimization is that both ends use Rumil parsers and Sarati codecs, so most type mappings align directly; OpenAPI generation still applies the open and lossy mappings listed in Section 4, Phase 6. But a React frontend reading the same OpenAPI spec works equally well.

### Melian + eru-http

Melian is the ergonomic layer over eru-http. It consumes eru-http's types directly:

- `Request[Body]`: not a Melian request type
- `Response[Body]`: not a Melian response type
- `Method`, `StatusCode`, `Uri`, `Headers`: eru-http's opaque types, used as-is
- `RequestHandler`: Melian routes compile to this type, so middleware composes directly
- `TlsConfig`: Melian's ACME provisioner produces this, eru-http's server consumes it

Melian adds extraction, validation, encoding, and convenience on top. It does not add a new HTTP abstraction.

### Shared parsing (Rumil)

Both ecosystems use Rumil parsers for the same formats:

| Format | Scala (Rumil) | Dart (rumil_parsers) |
|--------|--------------|---------------------|
| JSON | `parseJson` | `parseJson` |
| YAML | `parseYaml` | `parseYaml` |
| TOML | `parseToml` | `parseToml` |
| XML | `parseXml` | `parseXml` |
| Markdown | none | `parseMarkdown` (652/652 CommonMark) |

The parsers produce typed ASTs (`JsonValue`, `YamlDocument`, `MdDocument`, etc.) that both ecosystems consume directly. Sarati decodes these ASTs into application types on both sides. TOML appears here as an upstream Rumil parser and Sarati AST capability; Melian's `Coded[A]` request-body dispatch supports JSON, XML, and YAML only and has no TOML body marker.

## 16. Additional Design Decisions (Resolved via Codebase Analysis)

### 16.1 Format-Agnostic Body Decoding

**Discovery: Sarati's `Decoder` is format-agnostic by design.**

`Decoder.derived[From, To]` works for any AST type with an `AstStruct[From]` instance. Sarati provides `AstStruct` for four formats:

- `AstStruct[JsonValue]` -- field access from `Object(Map[String, JsonValue])`
- `AstStruct[TomlValue]` -- field access from `InlineTable(Map[String, TomlValue])`
- `AstStruct[YamlValue]` -- field access from `Mapping(Map[String, YamlValue])`
- `AstStruct[XmlNode]` -- field access from child `Element` by `localName`

Rumil has parsers producing each of these AST types:

- `org.ardaproject.rumil.parsers.json.parseJson` -> `Result[ParseError, JsonValue]`
- `org.ardaproject.rumil.parsers.xml.parseXml` -> `Result[ParseError, XmlDocument]`
- `org.ardaproject.rumil.parsers.toml.parseToml` -> `Result[ParseError, TomlDocument]`
- `org.ardaproject.rumil.parsers.yaml.parseYaml` -> `Result[ParseError, YamlDocument]`

And both ecosystems have formatters for the reverse direction (`formatJson`, `formatXml`, `formatTomlValue`).

**Decision: keep `Json[A]` as a JSON-only marker and `Coded[A]` as Content-Type dispatch.**

`Json[A]` remains a separate JSON-only marker and requires `application/json`; it is not an alias for
`Coded[A]`. `Coded[A]` tells the framework to decode the body through the Rumil -> Sarati -> Valar
pipeline, dispatching on `Content-Type`. At runtime:

```
Content-Type: application/json -> parseJson -> Decoder[JsonValue, A]
Content-Type: application/xml  -> parseXml  -> Decoder[XmlNode, A]
Content-Type: application/yaml -> parseYaml -> Decoder[YamlValue, A]
```

The header is parsed with `MediaType.parse` and matched case-insensitively on type and subtype with
parameters ignored. A missing header or an unsupported media type answers 415
`UnsupportedMediaType`; malformed syntax answers 400 `DecodeFailed`. A missing `Coded[A]`
`Content-Type` does not default to JSON.

At compile time, `Coded[A]` requires all three decoders (JSON, XML, and YAML). They can be bundled
as `CodedDecoder[A]` (derive with `CodedDecoder.derived`, or wrap explicit decoders with
`CodedDecoder.fromDecoders`), or supplied as the three individual `Decoder` instances, which the
macro bundles as a fallback. Because `Decoder.derived` uses the same macro for all formats,
`CodedDecoder.derived` derives all three from one case class:

```scala
case class CreateWorkspaceCommand(name: String, description: Option[String])

given CodedDecoder[CreateWorkspaceCommand] = CodedDecoder.derived
```

`Form[A]` requires `application/x-www-form-urlencoded`, answering 415 when the header is missing or
names another media type and 400 when the syntax is malformed. Melian's `Coded` request-body
pipeline supports JSON, XML, and YAML only. TOML appears in the Sarati `AstStruct` and Rumil parser
lists as an upstream parser capability; Melian has no TOML body marker or `Coded` dispatch.

For response encoding, the same principle applies: `Encoder[A, JsonValue]` is the baseline. If
`Encoder[A, XmlNode]` exists and the client sends `Accept: application/xml`, the framework
dispatches accordingly. Rumil's `formatJson`/`formatXml` handle serialization to strings.

Sarati's `FieldTransformer` (SnakeCase, KebabCase, ScreamingSnakeCase) is also available for field
name mapping when the wire format uses a different convention than Scala camelCase.

### 16.2 Router Data Structure

**Decision: Radix trie adapted from Rumil's `RadixNode`.**

Rumil already implements a `RadixNode` -- a compressed trie with bit-masked hashing that does O(m) string matching. The same structure can be adapted for path segment matching, where `:param` segments become wildcard nodes:

```
Router trie for:
  GET  /workspaces/:workspaceId
  POST /workspaces/:workspaceId
  GET  /workspaces
  GET  /users/:userId/posts/:postId

         root
        /    \
  "workspaces"  "users"
     /    \        \
   [end]  :workspaceId  :userId
   GET    GET,POST,DELETE   \
                          "posts"
                             \
                           :postId
                           GET
```

Each node stores the set of (method, handler) pairs. Path matching is a trie walk. The trie is built at `Router.build` time from entries generated at compile time, giving O(m) dispatch at runtime (m = number of path segments, independent of total route count).

### 16.3 Route conflict detection

Implemented at router-build time: `Router.build` rejects a duplicate path+method, including routes that differ only in parameter name. The check runs when the trie is built, not at compile time, so it surfaces as a `Left` from `build`. Duplicate parameter names within one path template are rejected when the template is parsed, which aborts the route macro at compile time and makes `Router.build` return `Left`.

**Decision: Literal-priority backtracking and build-time duplicate rejection.**

Literal and parameter branches that match the same concrete path are valid and are resolved at lookup time. The trie tries the literal child first, backtracks to the parameter child when the literal branch has no handler for the requested method, and combines the allowed methods of every matching branch for a 405 response:

```
GET /users/me/settings   (literal)
GET /users/:id/profile   (parameter)

GET /users/me/profile  -> GET /users/:id/profile with id = me
GET /users/me/settings -> literal GET /users/me/settings
```

### 16.4 Partial Body Decoding

Implemented for all body markers: decode warnings surface in `RequestContext.warnings` for Endpoint handlers, and the `X-Melian-Warnings` response header (value: `<n> decode warning(s)`) is attached to responses when the Girdle produced any. `Coded[A]` bodies surface recovered parse/decode errors from the Rumil and Sarati stages; `Form[A]` bodies surface form keys outside the decoder's declared `FormDecoder.knownFields` (hand-written decoders opt in by declaring the fields they consume; the empty default disables the check).

**Decision: Treat `Result.Partial` as success with warnings.**

Both Rumil and Sarati support `Result.Partial(value, errors, consumed)` -- a result that decoded successfully but encountered non-fatal issues. Sarati's derived decoder even reconstructs the full product type from partial data (a missing non-Option field generates an error but doesn't prevent other fields from decoding).

The framework surfaces partial results as follows:

- The decoded value is passed to business logic normally
- Non-fatal errors are attached to the `RequestContext` as warnings
- A response header (`X-Melian-Warnings: 2 decode warnings`) signals the client
- OpenAPI currently documents response headers only for `Created`, `SeeOther`, `Unauthorized`, and `TooManyRequests`; `X-Melian-Warnings` is attached at runtime and is not yet documented in generated OpenAPI response headers (tracked for M20/closeout)

This enables lenient APIs (e.g., ignoring unknown fields, coercing types) while still giving developers visibility into data quality issues. For strict APIs, developers can check `ctx.warnings` and reject explicitly.

### 16.5 Rate Limiting

**Decision: ship `RateLimit` in `melian-server` with a pluggable store.**

Rate limiting is a cross-cutting infrastructure concern, not a per-endpoint type-level concern.
`melian-server` provides `RateLimit.middleware` and the `RateLimitStore` trait; the default
`InMemoryRateLimitStore` enforces `maxTrackedKeys` as a hard cap and fails closed with 429
`Retry-After` for new keys when no expired window can be evicted, while existing tracked windows
keep their counts (Section 14.8). `RateLimit.Config` validates positive `limit` and positive,
finite `window`; `InMemoryRateLimitStore` validates positive `maxTrackedKeys`. The default key is
the resolved client address, and a custom `RateLimitStore` can adapt a shared backend such as Redis.

`eru-http`'s `Middleware` remains usable for custom composition, and `Response.tooManyRequests(retryAfter, body)` sets the `Retry-After` header.

## 17. Resolved: Upstream Changes (formerly Open Questions)

The three open questions have been resolved through codebase analysis and cross-ecosystem research. All three are upstream changes in Sarati/Rumil, documented in Addendum B.

## Addendum A: Persistence and the Arda Ecosystem

Melian itself is persistence-agnostic -- endpoint business logic returns `Eru[E, A]` regardless of where state lives. However, the broader Arda ecosystem needs a persistence story, and Melian's documentation and examples should assume one.

### The eru-nats Pattern

eru-nats establishes the convention for accessing external state in the Arda ecosystem:

- **Trait-based abstractions**: `DistributedQueue[T]`, `DistributedRefMap[K, V]` -- generic interfaces, nothing NATS-specific in the signatures
- **Eru effects** for all operations with typed error enums (`NatsError`)
- **Sarati codecs** for serialization (`SaratiCodec[T]` for binary encoding)
- **Scoped resources** via `bracket` (`NatsClient.scoped(url)(use)`)
- **Optimistic concurrency** via CAS retry loops (`NatsRefMap.update`)
- **Blocking Java interop** via `Eru.interruptibleBlocking`

Any persistence library in the ecosystem should follow these conventions.

### Open Question: One Library or Many?

**Option A: Multiple specific libraries** (extend the eru-nats model)

```
eru-nats/       NATS JetStream + KV (exists)
eru-redis/      Redis (strings, hashes, lists, streams)
eru-postgres/   PostgreSQL (SQL, transactions, connection pooling)
eru-sqlite/     SQLite (embedded, local-first)
```

Each library wraps a specific backend. Simple, focused, no abstraction tax. But traits like `DistributedQueue[T]` get duplicated or aren't shared.

**Option B: Shared trait library + backend implementations**

```
eru-data/        Shared traits + in-memory implementations (for testing)
  Queue[T]
  KeyValueStore[K, V]
  Repository[T, ID]
  Transaction[A]

eru-nats/        NATS implementations of eru-data traits
eru-redis/       Redis implementations of eru-data traits
eru-postgres/    PostgreSQL implementations of eru-data traits
```

`eru-data` would be thin -- traits, error types, in-memory implementations. Same role `eru-http-core` plays for HTTP types. Backends are swappable; tests use in-memory.

**Option C: Two levels -- simple state + query DSL**

- **eru-data**: Key-value, queue, simple CRUD (the eru-nats pattern generalized)
- **Strongbow**: Relational query DSL (`Dataset[T]`, `Expr[Row, A]`) -- could gain an RDBMS interpreter alongside the existing in-memory and Spark interpreters

These serve different use cases: "store this, fetch by ID" vs "join, aggregate, filter."

### Relationship to Melian

Regardless of which option is chosen:

- Melian core has zero dependency on persistence
- Melian's documentation and examples use the blessed persistence library (like Phoenix uses Ecto)
- The persistence library follows Arda conventions (Eru effects, Sarati codecs, typed errors, bracket scoping)
- The choice does not block Melian's design or implementation

## Addendum B: Sarati and Rumil Upstream Changes

Melian depends on capabilities that need to be added or reorganized in Sarati and Rumil before framework implementation begins. This addendum captures the finalized plan for those changes.

### B.1 Formatter Relocation: Rumil -> Sarati

**Problem**: Formatting functions are split inconsistently. `formatTomlValue` lives in Sarati (correct), but `formatJson` and `formatXml` live in Rumil (wrong -- they operate on Sarati's types, and the config types like `JsonFormatConfig` are already defined in Sarati).

**Change**: Move formatters to Sarati, next to the AST types they operate on.

| Function | Current location | Target location |
|----------|-----------------|-----------------|
| `formatJson` | `org.ardaproject.rumil.parsers.json.JsonParser` (Rumil) | `org.ardaproject.sarati.ast.json` (Sarati) |
| `formatXml`, `formatXmlDocument` | `org.ardaproject.rumil.parsers.xml.XmlParser` (Rumil) | `org.ardaproject.sarati.ast.xml` (Sarati) |
| `formatTomlValue` | `org.ardaproject.sarati.ast.toml` (Sarati) | No change |
| `formatYaml` | Does not exist | Add to `org.ardaproject.sarati.ast.yaml` (Sarati) |

**Downstream impact**:

- **Aule** -- 10+ source files import `org.ardaproject.rumil.parsers.json.formatJson`. Mechanical import change to `org.ardaproject.sarati.ast.json.formatJson`. No logic changes.
- **Strongbow** -- 1 file (`ExprInterpreter.scala`) imports `org.ardaproject.rumil.parsers.json.{formatJson, parseJson}`. Split into two imports: `formatJson` from Sarati, `parseJson` from Rumil.
- **Rumil** -- own tests import the formatters. Update imports.
- **eru-diagnostics** -- no impact (uses `rumil-core` only, no formatters).
- **eru-nats** -- no impact (uses `SaratiCodec` only).

### B.2 AstBuilder: Format-Agnostic Encoding

**Problem**: Sarati's `Decoder` is format-agnostic via `AstStruct[AST]`, but `Encoder.derived` is hardcoded to `JsonValue`. This asymmetry prevents Melian's format-agnostic response encoding.

**Change**: Add `AstBuilder[AST]` trait to Sarati as the encoding mirror of `AstStruct[AST]`.

```scala
// org.ardaproject.sarati.codec.AstBuilder
trait AstBuilder[AST] {
  def createObject(fields: Map[String, AST]): AST
  def createArray(elements: List[AST]): AST
  def fromString(s: String): AST
  def fromNumber(n: Double): AST
  def fromBoolean(b: Boolean): AST
  def fromNull: AST
}
```

**Given instances** for all four AST types:

- `AstBuilder[JsonValue]` -- direct mapping (Object, Array, Str, Number, Bool, Null)
- `AstBuilder[YamlValue]` -- direct mapping (Mapping, Sequence, String, Float, Boolean, Null)
- `AstBuilder[TomlValue]` -- direct mapping (InlineTable, Array, String, Float, Boolean). Note: TOML has no null.
- `AstBuilder[XmlNode]` -- sensible default: fields as child elements, primitives as text content

**XML default mapping**:

```scala
given AstBuilder[XmlNode] with {
  def createObject(fields: Map[String, XmlNode]) =
    XmlNode.Element(qname("object"), List.empty,
      fields.map { case (k, v) =>
        XmlNode.Element(qname(k), List.empty, List(v))
      }.toList)
  def createArray(elements: List[XmlNode]) =
    XmlNode.Element(qname("array"), List.empty, elements)
  def fromString(s: String) = XmlNode.Text(s)
  def fromNumber(n: Double) = XmlNode.Text(if n.isWhole then n.toLong.toString else n.toString)
  def fromBoolean(b: Boolean) = XmlNode.Text(b.toString)
  def fromNull = XmlNode.Text("")
}
```

This default handles config files, data exchange, and simple API payloads. For XML-specific concerns (attributes, namespaces, text vs element content), the encoder can be hand-written or extended in the future with Scala 3 annotations (`@xmlAttribute`, `@xmlTextContent`). This follows the same evolutionary path as JAXB, serde_xml_rs, and Go's encoding/xml -- all of which ship a sensible default and add annotation-driven customization based on demand.

**Cross-ecosystem validation**: Format-agnostic encoding that includes XML is a proven pattern in JAXB (Java), Jackson XML (Java), serde + serde_xml_rs (Rust), encoding/xml (Go), kotlinx.serialization (Kotlin), and System.Xml.Serialization (C#/.NET).

### B.3 Encoder.derived Becomes Format-Agnostic

**Change**: Replace the hardcoded JSON encoder generation with `AstBuilder`-based generation.

Current (`Encoder.scala` lines 36-44):
```scala
TypeRepr.of[To].typeSymbol.fullName match {
  case "org.ardaproject.sarati.ast.json.JsonValue" =>
    generateJsonEncoder[A](...)
  case other =>
    report.errorAndAbort(s"Encoder derivation supports JsonValue. Got $other")
}
```

Target:
```scala
val astBuilderExpr = Expr.summon[AstBuilder[To]].getOrElse(
  report.errorAndAbort(
    s"Encoder derivation requires an AstBuilder[${TypeRepr.of[To].show}] instance. " +
      "Supported types: JsonValue, TomlValue, YamlValue, XmlNode."
  )
)
// Generate using astBuilder.createObject, astBuilder.fromString, etc.
```

The generated encoder calls `astBuilder.createObject(fields)` instead of `JsonValue.Object(fields)`. Same macro pattern, generic over AST type.

### B.4 FieldTransformer Integration

**Problem**: `FieldTransformer` (SnakeCase, KebabCase, ScreamingSnakeCase) is defined in Sarati but unused by `Decoder.derived` and `Encoder.derived`. Field name matching is always exact.

**Change**: Wire `FieldTransformer` into both `Decoder.derived` and `Encoder.derived` via a given parameter with a default.

```scala
// Default given in sarati.codec package
given defaultFieldTransformer: FieldTransformer = IdentityFieldTransformer

// Decoder.derived picks it up
inline def derived[From, To](
  using m: Mirror.ProductOf[To], ft: FieldTransformer
): Decoder[From, To]

// Encoder.derived picks it up
inline def derived[A, To](
  using m: Mirror.ProductOf[A], ft: FieldTransformer
): Encoder[A, To]
```

In the generated decoder: `struct.getField(value, ft.transformFieldName(fieldName))`.
In the generated encoder: the field map uses `ft.transformFieldName(fieldName)` as keys.

Users who work with snake_case APIs override the given in scope:

```scala
given FieldTransformer = FieldTransformers.SnakeCase

// All derived codecs in this scope now transform camelCase <-> snake_case
given Decoder[JsonValue, MyApiResponse] = Decoder.derived
given Encoder[MyApiResponse, JsonValue] = Encoder.derived
```

### B.5 Rumil: Resilient JSON Parser Variant

**Problem**: The current `parseJson` stops at the first syntax error. Melian's Girdle needs accumulated errors across all pipeline stages.

**Change**: Add `parseJsonResilient` to Rumil's `org.ardaproject.rumil.parsers.json` package. Uses `recover` combinators at object-member and array-element boundaries to continue past syntax errors.

```scala
// Existing -- strict, fails on first error
def parseJson(input: String): Result[ParseError, JsonValue]

// New -- resilient, accumulates errors via Result.Partial
def parseJsonResilient(input: String): Result[ParseError, JsonValue]
```

The resilient variant wraps structural boundaries (object members, array elements) with Rumil's `recover` combinator. On syntax error, it records the error, skips to the next recoverable point (`,` or closing delimiter), and continues. Returns `Result.Partial(bestEffortAst, allErrors, consumed)`.

The same pattern can be applied to XML, TOML, and YAML parsers as demand arises.

### B.6 Summary: Change Scope

| Change | Library | Size | Breaks downstream? |
|--------|---------|------|-------------------|
| Move formatters | Sarati (gain), Rumil (lose) | ~150 lines moved | Import changes only (Aule, Strongbow) |
| Add `AstBuilder` trait + 4 givens | Sarati | ~60 lines new | No |
| Make `Encoder.derived` generic | Sarati | ~30 lines changed | No (existing `Encoder[A, JsonValue]` derivations still work) |
| Wire `FieldTransformer` into codecs | Sarati | ~10 lines changed | No (default is `IdentityFieldTransformer`) |
| Add `parseJsonResilient` | Rumil | ~50 lines new | No (additive) |
| Add `formatYaml` | Sarati | ~40 lines new | No (additive) |

Total: ~340 lines of changes across Sarati and Rumil, no breaking changes to downstream consumers beyond import path updates for the formatter relocation.
