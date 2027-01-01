# Melian

A web framework for Scala 3 with no runtime reflection. Routing, request extraction, validation, response encoding, and OpenAPI generation are decided at compile time.

Melian is part of the Arda ecosystem and depends on [`eru`](https://github.com/ardaproject/arda-scala/tree/main/eru) (effects on Java virtual threads), [`eru-http`](https://github.com/ardaproject/arda-scala/tree/main/eru-http) (HTTP/1.1, HTTP/2, TLS, WebSocket), [`sarati`](https://github.com/ardaproject/arda-scala/tree/main/sarati) (codecs), [`rumil`](https://github.com/ardaproject/arda-scala/tree/main/rumil) (parsers), and [`valar`](https://github.com/ardaproject/arda-scala/tree/main/valar) (validation).

## What it does

- A route is a function. Its parameters say where request data comes from: `Path[A]`, `Query[name, A]`, `Header[A]`, `Json[A]`, `Coded[A]`, `Form[A]`, and the `BodyStream` request-body handle (at most one body marker per handler). The macro generates the extraction and the validation pipeline. JSON bodies parse resiliently by default (recovered errors become warnings); `Strict[Json[A]]` (or `Strict[Coded[A]]`) rejects on the first error.
- The return type carries HTTP semantics. `Created[A]` is 201 and must have a `Location` header; `NoContent` is 204 and has no body; `Unauthorized[A]` emits `WWW-Authenticate`; `TooManyRequests[A]` emits `Retry-After`; `Status[Code, A]` serves any other status via a phantom literal, checked at compile time. A violation is a compile error.
- Streaming endpoints: `EventStream[A]` (SSE), `StreamResponse` (pull-driven chunks and response trailers), and the `BodyStream` request marker (streaming request bodies and request trailers) work over HTTP/1.1 and HTTP/2. Plaintext listeners serve HTTP/1.1 plus prior-knowledge h2c when `enableHttp2` is true (the default); HTTP/1.1 `Upgrade: h2c` requests stay HTTP/1.1. TLS listeners offer ALPN `h2` then `http/1.1`, so HTTP/2 is preferred with HTTP/1.1 fallback; `enableHttp2 = false` disables HTTP/2 on both. HTTP/3 is out of scope.
- Extraction and body errors accumulate into one RFC 9457 problem-details response, with extraction entries and tagged body entries in one `errors` array. The status is 400 when any extraction, parse, decode, or body-missing error exists, and 422 only when the body parsed and decoded and every failure is a validation error. Routers and server entry points apply production-safe error sanitization by default; pass `ErrorSanitizer.development` explicitly to opt into detailed diagnostics, and `Header[BearerToken]` errors never echo the Authorization value. Domain errors render through a three-tier error model: an `ErrorRenderer[E]` given (endpoint), a builder-level renderer (group), and a built-in problem-details fallback.
- Declaring a `Header[Accept]` parameter enables response content negotiation (JSON by default, XML/YAML by encoder presence, RFC 9110 q-value dispatch, 406 when nothing matches). A missing or empty `Accept` header defaults to JSON, and an exact `q=0` range excludes that type even when a wildcard matches.
- Typed WebSocket endpoints via `Router.builder.websocket`: a `WebSocketSession` with typed `receive`/`send`, strictly validated inbound messages, and the RFC 6455 upgrade handled by eru-http.
- OpenAPI 3.1 is generated from the same compile-time types the compiler checks, and every operation carries a stable `operationId`. Known open or lossy mappings remain: `Map` and unsupported or unknown types emit inline open `{}` schemas, `BigInt`/`BigDecimal` emit `number` (`DoubleSchema`) without precision modeling, `Body`/`Ok[Body]` emit open `{}`, and `StreamResponse`/`BodyStream` emit open `*/*` content with `{}` schema. Components reject duplicate and reserved names, nested references use the assembled component registry, and M16/M17 tests validate the emitted spec.
- `HEAD` is derived from `GET` (RFC 9110 §9.3.2). `QUERY` (RFC 10008) is supported.

## Requirements

- JDK 25
- sbt 2.1.4 or later
- Scala 3.9.0

## Quickstart

```scala
// build.sbt
libraryDependencies += "org.ardaproject" %% "melian-server" % "1.1.0-alpha.2"
```

```scala
import org.ardaproject.eru.{Eru, EruRuntime}
import org.ardaproject.melian.*
import org.ardaproject.melian.router.{Router, SaratiBridge}
import org.ardaproject.melian.server.MelianServer
import org.ardaproject.sarati.codec.JsonEncoders

object Main {
  import JsonEncoders.given
  import SaratiBridge.given

  def main(args: Array[String]): Unit = {
    given runtime: EruRuntime = EruRuntime.shared

    val hello: Path[String] => Eru[Nothing, Ok[String]] =
      (name: Path[String]) => Eru.succeed(Ok(s"hello, $name"))

    val router = Router.builder
      .get("/hello/:name", hello)
      .build
      .getOrElse(sys.error("route build failed"))

    MelianServer
      .serve(router) { server =>
        server.start.map(addr => println(s"listening on $addr"))
      }
      .unsafeRunSync()
  }
}
```

`Ok[String]` needs a `BodyEncoder[String]`, which comes from `SaratiBridge` once an `Encoder[String, JsonValue]` is in scope (`JsonEncoders.given`). For a case class, derive it:

```scala
import org.ardaproject.melian.*
import org.ardaproject.melian.extraction.FormDecoder
import org.ardaproject.sarati.codec.{Decoder, Encoder}
import org.ardaproject.valar.Validator

case class CreateUser(name: String, age: Int)

given Decoder[org.ardaproject.sarati.ast.json.JsonValue, CreateUser] = Decoder.derived
given Encoder[CreateUser, org.ardaproject.sarati.ast.json.JsonValue] = Encoder.derived
given Validator[CreateUser] = Validator.derive

val create: Json[CreateUser] => Eru[Nothing, Created[CreateUser]] =
  (user: Json[CreateUser]) => Eru.succeed(Created(user))
```

A `Coded[A]` body accepts JSON, XML, and YAML and dispatches on `Content-Type`. A `Form[A]` body decodes `application/x-www-form-urlencoded`; derive `FormDecoder.derived` for case classes.

## Beyond hello world

**WebSockets** are typed sessions. The upgrade request's parameters go through the same extraction pipeline, inbound messages are decoded and validated (a rejected message closes the connection with 1003), and outbound messages are encoded to JSON text frames:

```scala
case class ClientMsg(text: String)
case class ServerMsg(reply: String)
// given Decoder[JsonValue, ClientMsg], Validator[ClientMsg], Encoder[ServerMsg, JsonValue]

val live: Path[String] => WebSocketEndpoint[ClientMsg, ServerMsg] =
  (room: Path[String]) => session =>
    for {
      msg <- session.receive()
      _ <- session.send(ServerMsg(s"[$room] ${msg.text}"))
    } yield ()

Router.builder.websocket("/ws/:room", live)
```

**Content negotiation**: declare a `Header[Accept]` parameter and provide the encoders you support; the response format is selected per RFC 9110 q-values (JSON is the baseline, XML and YAML are opt-in, no match answers 406):

```scala
given Encoder[Report, org.ardaproject.sarati.ast.xml.XmlNode] = Encoder.derived // adds application/xml

val report: (Path[UUID], Header[Accept]) => Eru[Nothing, Ok[Report]] =
  (id, accept) => Eru.succeed(Ok(buildReport(id)))
```

**Protocol-correct wrappers**: `Unauthorized[A]` emits `WWW-Authenticate`, `TooManyRequests[A]` emits `Retry-After`, and `Status[Code, A]` serves any other body-carrying status via a phantom literal that the compiler validates:

```scala
val deny: Header[BearerToken] => Eru[Nothing, Unauthorized[String]] =
  _ => Eru.succeed(Unauthorized("Bearer realm=\"api\"", "denied"))
```

**Cross-cutting middleware** composes at the eru-http level and wraps the router via `MelianServer.serveWith`:

```scala
import org.ardaproject.melian.server.{Csrf, RateLimit}

val app = Csrf.middleware() andThen RateLimit.middleware(RateLimit.Config(limit = 100))
MelianServer.serveWith(router, app) { server => server.start.map(println) }
```

## Modules

| Module | Purpose |
| --- | --- |
| `melian-core` | Markers, response types, error model, extraction typeclasses, WebSocket session |
| `melian-router` | The compile-time router, macro, body decoding, and WebSocket upgrade dispatch |
| `melian-openapi` | OpenAPI 3.1 generation and Swagger UI |
| `melian-server` | `MelianServer` entry points, static files, security headers, error pages, health, CSRF, sessions, rate limiting |
| `melian-test` | `MelianTestKit` for testing routers without a server |

CORS, request logging, request IDs, authentication, error handling, compression, and body limits are provided by `eru-http`'s `Middleware` and compose with `MelianServer.serveWith`.

## Development

From the monorepo root:

```bash
sbt -batch "ardaCheckVersions; compile"
sbt -batch "ardaCheckVersions; scalafixAll --check; scalafmtCheckAll; scalafmtSbtCheck"
sbt -batch melianDocCoverage
sbt -batch melianTestAll
```

### Documentation coverage

`melianDocCoverage` runs a pana-style scaladoc ratchet over `src/main/scala` in the five library
modules (`melian-core`, `melian-router`, `melian-openapi`, `melian-server`, `melian-test`). It
counts public classes, objects, traits, enums, enum cases, defs, vars, vals, types, and
extension methods. Overrides, givens, exports, private and protected members, and test sources
are exempt. A counted member is documented when a non-empty `/** */` scaladoc is attached to it.

The checked-in `doc-coverage.json` records a per-file baseline, so existing baseline gaps are
tolerated and the gate does not require every public member to be documented immediately. The
gate fails when a file's undocumented count grows: a new undocumented member or a removed doc
raises the count above the baseline. A file absent from the snapshot has an implicit baseline
of zero undocumented members, so any undocumented member in a new file fails the check.
Documenting members never fails, and `melianDocCoverageSnapshot` regenerates the baseline after
intentional doc work.

```bash
sbt -batch melianDocCoverage            # ratchet check
sbt -batch melianDocCoverageSnapshot    # regenerate the baseline after intentional doc work
```

## Documentation

- [DESIGN.md](DESIGN.md): architecture and design decisions
- [SECURITY.md](SECURITY.md): Melian-level security posture and documented gaps
- [HOSTILE_TESTING.md](HOSTILE_TESTING.md): opt-in hostile test suite guide
- [ROADMAP.md](ROADMAP.md): current state and plan

## License

Melian is licensed under the [GNU Lesser General Public License v3.0 or later](https://www.gnu.org/licenses/lgpl-3.0.txt).
