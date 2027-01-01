package org.ardaproject.melian.router

import munit.FunSuite

import java.util.UUID

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*
import org.ardaproject.melian.*
import org.ardaproject.melian.extraction.FormDecoder
import org.ardaproject.melian.extraction.FromHeader.BearerToken
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.{Decoder, Encoder}
import org.ardaproject.valar.ValidationErrors.ValidationError
import org.ardaproject.valar.{ValidationResult, Validator}

class RouterBuilderSpec extends FunSuite {

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  case class CreateCommand(name: String)
  case class Workspace(id: UUID, name: String)

  given Decoder[JsonValue, CreateCommand] with {
    def decode(value: JsonValue): org.ardaproject.sarati.Result[org.ardaproject.sarati.DecodeError, CreateCommand] =
      value match {
        case JsonValue.Object(fields) =>
          fields.get("name") match {
            case Some(JsonValue.Str(n)) =>
              org.ardaproject.sarati.Result.Success(CreateCommand(n), 0)
            case _ =>
              org.ardaproject.sarati.Result.Failure(
                List(org.ardaproject.sarati.DecodeError.MissingField("name", (line = 1, column = 1, offset = 0))),
                (line = 1, column = 1, offset = 0)
              )
          }
        case _ =>
          org.ardaproject.sarati.Result.Failure(
            List(
              org.ardaproject.sarati.DecodeError.TypeMismatch("Object", "other", (line = 1, column = 1, offset = 0))
            ),
            (line = 1, column = 1, offset = 0)
          )
      }
  }

  given Encoder[Workspace, JsonValue] with {
    def encode(value: Workspace): JsonValue = JsonValue.Object(
      Map(
        "id" -> JsonValue.Str(value.id.toString),
        "name" -> JsonValue.Str(value.name)
      )
    )
  }

  given Validator[CreateCommand] = Validator.derive

  import SaratiBridge.given

  /** Run a full request through the handler at the edge. */
  private def run(handler: Request[Body] => Eru[HttpError, Response[Body]], request: Request[Body]): Response[Body] =
    handler(request).unsafeRunSync()

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

  private def contentType(response: Response[Body]): Option[String] =
    response.headers.getFirst("Content-Type").map(_.value)

  private def requestWith(
    method: Method,
    path: String,
    body: Body = Body.empty,
    headerPairs: List[(String, String)] = Nil
  ): Request[Body] = {
    val base = Request(method = method, uri = Uri.http("localhost", path = path), headers = Headers.empty, body = body)
    headerPairs
      .foldLeft[Eru[Any, Request[Body]]](Eru.succeed(base)) { case (acc, (name, value)) =>
        acc.flatMap(_.addHeader(name, value))
      }
      .unsafeRunSync()
  }

  private def requestWithQuery(
    method: Method,
    pathAndQuery: String,
    headerPairs: List[(String, String)] = Nil
  ): Request[Body] = {
    val uri = pathAndQuery.indexOf('?') match {
      case -1 => Uri.http("localhost", path = pathAndQuery)
      case i =>
        Uri
          .http("localhost", path = pathAndQuery.substring(0, i))
          .withQuery(pathAndQuery.substring(i + 1))
    }
    val base = Request(method = method, uri = uri, headers = Headers.empty, body = Body.empty)
    headerPairs
      .foldLeft[Eru[Any, Request[Body]]](Eru.succeed(base)) { case (acc, (name, value)) =>
        acc.flatMap(_.addHeader(name, value))
      }
      .unsafeRunSync()
  }

  // --- Phase 2: GET + Path ---

  test("GET with path param extracts UUID and returns JSON") {
    val handler: Path[UUID] => Eru[Nothing, Ok[String]] =
      (id: Path[UUID]) => Eru.succeed(Ok(s"user-${id}"))

    val router = Router.builder.get("/users/:id", handler).build.getOrElse(fail("build failed"))
    val testId = "550e8400-e29b-41d4-a716-446655440000"
    val response = run(router.toHandler, requestWith(Method.GET, s"/users/$testId"))

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains(s"user-$testId"))
  }

  test("GET to unknown path returns 404") {
    val handler: Path[UUID] => Eru[Nothing, Ok[String]] =
      (id: Path[UUID]) => Eru.succeed(Ok(s"user-${id}"))

    val router = Router.builder.get("/users/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/unknown"))

    assertEquals(response.status, StatusCode.NotFound)
    assertEquals(contentType(response), Some("text/plain; charset=utf-8"))
  }

  test("POST to GET-only route returns 405") {
    val handler: Path[UUID] => Eru[Nothing, Ok[String]] =
      (id: Path[UUID]) => Eru.succeed(Ok(s"user-${id}"))

    val router = Router.builder.get("/users/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.POST, "/users/550e8400-e29b-41d4-a716-446655440000"))

    assertEquals(response.status, StatusCode.MethodNotAllowed)
    assertEquals(contentType(response), None)
  }

  test("duplicate route is rejected at build time") {
    val handler: Path[String] => Eru[Nothing, Ok[String]] =
      (id: Path[String]) => Eru.succeed(Ok(id))

    val result = Router.builder
      .get("/users/:id", handler)
      .get("/users/:id", handler)
      .build

    assert(result.isLeft, "A duplicate path and method must be rejected")
  }

  test("structurally-identical routes with different parameter names are rejected") {
    val handler: Path[String] => Eru[Nothing, Ok[String]] =
      (id: Path[String]) => Eru.succeed(Ok(id))

    val result = Router.builder
      .get("/users/:id", handler)
      .get("/users/:name", handler)
      .build

    assert(result.isLeft, "Routes differing only in parameter name must be rejected")
  }

  test("multiple routes dispatch correctly") {
    val getUser: Path[UUID] => Eru[Nothing, Ok[String]] =
      (id: Path[UUID]) => Eru.succeed(Ok(s"get-${id}"))

    val getItem: Path[Int] => Eru[Nothing, Ok[String]] =
      (id: Path[Int]) => Eru.succeed(Ok(s"item-${id}"))

    val router = Router.builder
      .get("/users/:id", getUser)
      .get("/items/:id", getItem)
      .build
      .getOrElse(fail("build failed"))

    val userBody =
      bodyText(run(router.toHandler, requestWith(Method.GET, "/users/550e8400-e29b-41d4-a716-446655440000")))
    val itemBody = bodyText(run(router.toHandler, requestWith(Method.GET, "/items/42")))

    assert(userBody.contains("get-550e8400"))
    assert(itemBody.contains("item-42"))
  }

  // --- Phase 3: POST + Path + Header + Json ---

  test("POST with path param, header, and JSON body") {
    val handler: (Path[UUID], Header[BearerToken], Json[CreateCommand]) => Eru[Nothing, Ok[Workspace]] =
      (id, auth, cmd) => { val _ = auth; Eru.succeed(Ok(Workspace(id, cmd.name))) }

    val testId = "550e8400-e29b-41d4-a716-446655440000"
    val router = Router.builder.post("/workspaces/:id", handler).build.getOrElse(fail("build failed"))

    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        s"/workspaces/$testId",
        body = Body.text("""{"name":"My Workspace"}""", MediaType.applicationJson),
        headerPairs = List("Authorization" -> "Bearer test-token-123", "Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.Ok)
    val body = bodyText(response)
    assert(body.contains(testId), s"Missing ID: $body")
    assert(body.contains("My Workspace"), s"Missing name: $body")
  }

  test("POST with missing Authorization header returns error") {
    val handler: (Path[UUID], Header[BearerToken], Json[CreateCommand]) => Eru[Nothing, Ok[Workspace]] =
      (id, auth, cmd) => { val _ = auth; Eru.succeed(Ok(Workspace(id, cmd.name))) }

    val router = Router.builder.post("/workspaces/:id", handler).build.getOrElse(fail("build failed"))

    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/workspaces/550e8400-e29b-41d4-a716-446655440000",
        body = Body.text("""{"name":"test"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assert(response.status.value >= 400, s"Expected error, got: ${response.status}")
  }

  test("POST with malformed JSON body returns error") {
    val handler: (Path[UUID], Header[BearerToken], Json[CreateCommand]) => Eru[Nothing, Ok[Workspace]] =
      (id, auth, cmd) => { val _ = auth; Eru.succeed(Ok(Workspace(id, cmd.name))) }

    val router = Router.builder.post("/workspaces/:id", handler).build.getOrElse(fail("build failed"))

    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/workspaces/550e8400-e29b-41d4-a716-446655440000",
        body = Body.text("not json", MediaType.applicationJson),
        headerPairs = List("Authorization" -> "Bearer token", "Content-Type" -> "application/json")
      )
    )

    assert(response.status.value >= 400, s"Expected error, got: ${response.status}")
  }

  // --- Endpoint (context function) tests ---

  test("handler returning Endpoint gets RequestContext with requestId") {
    val handler: Path[UUID] => Endpoint[Nothing, Ok[String]] =
      (id: Path[UUID]) => {
        val ctx = summon[RequestContext]
        Eru.succeed(Ok(s"${id}:${ctx.requestId}"))
      }

    val router = Router.builder.get("/users/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/users/550e8400-e29b-41d4-a716-446655440000"))

    assertEquals(response.status, StatusCode.Ok)
    val body = bodyText(response)
    assert(body.contains("550e8400"), s"Missing user ID: $body")
    // requestId is a UUID; check it's present (36 chars with dashes)
    assert(body.length > 40, s"Body too short to contain requestId: $body")
  }

  test("Endpoint handler receives decode warnings via RequestContext") {
    case class Cmd(name: String)

    given Decoder[JsonValue, Cmd] with {
      def decode(value: JsonValue): org.ardaproject.sarati.Result[org.ardaproject.sarati.DecodeError, Cmd] =
        value match {
          case JsonValue.Object(fields) =>
            fields.get("name") match {
              case Some(JsonValue.Str(n)) =>
                org.ardaproject.sarati.Result.Partial(
                  Cmd(n),
                  List(org.ardaproject.sarati.DecodeError.Custom("unknown field", (line = 1, column = 1, offset = 0))),
                  0
                )
              case _ =>
                org.ardaproject.sarati.Result.Failure(
                  List(org.ardaproject.sarati.DecodeError.MissingField("name", (line = 1, column = 1, offset = 0))),
                  (line = 1, column = 1, offset = 0)
                )
            }
          case _ =>
            org.ardaproject.sarati.Result.Failure(
              List(
                org.ardaproject.sarati.DecodeError.TypeMismatch("Object", "other", (line = 1, column = 1, offset = 0))
              ),
              (line = 1, column = 1, offset = 0)
            )
        }
    }

    given Validator[Cmd] = Validator.derive

    val handler: Json[Cmd] => Endpoint[Nothing, Ok[String]] =
      (cmd: Json[Cmd]) => {
        val ctx = summon[RequestContext]
        Eru.succeed(Ok(s"${cmd.name}:${ctx.warnings.size}"))
      }

    val router = Router.builder.post("/warn", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/warn",
        body = Body.text("""{"name":"x"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains(":1"), s"Expected one decode warning, got: ${bodyText(response)}")
  }

  // --- ErrorRenderer tests ---

  enum DomainError derives CanEqual {
    case NotFound(id: UUID)
    case Forbidden(reason: String)
  }

  given ErrorRenderer[DomainError] with {
    def render(error: DomainError): Eru[Nothing, org.ardaproject.eru.http.Response[Body]] = error match {
      case DomainError.NotFound(id) =>
        Eru.succeed(
          Response(
            StatusCode.NotFound,
            Headers.empty,
            Body.text(s"""{"error":"not found","id":"$id"}""", MediaType.applicationJson)
          )
        )
      case DomainError.Forbidden(reason) =>
        Eru.succeed(
          Response(
            StatusCode.Forbidden,
            Headers.empty,
            Body.text(s"""{"error":"forbidden","reason":"$reason"}""", MediaType.applicationJson)
          )
        )
    }
  }

  test("domain error rendered via ErrorRenderer") {
    val handler: Path[UUID] => Eru[DomainError, Ok[String]] =
      (id: Path[UUID]) => Eru.fail(DomainError.NotFound(id))

    val router = Router.builder.get("/users/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/users/550e8400-e29b-41d4-a716-446655440000"))

    assertEquals(response.status, StatusCode.NotFound)
    val body = bodyText(response)
    assert(body.contains("not found"), s"Body: $body")
    assert(body.contains("550e8400"), s"Body missing ID: $body")
  }

  test("extraction error returns RFC 9457 problem+json") {
    val handler: (Path[UUID], Header[BearerToken], Json[CreateCommand]) => Eru[Nothing, Ok[Workspace]] =
      (id, auth, cmd) => { val _ = auth; Eru.succeed(Ok(Workspace(id, cmd.name))) }

    val router = Router.builder.post("/workspaces/:id", handler).build.getOrElse(fail("build failed"))

    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/workspaces/not-a-uuid",
        body = Body.text("""{"name":"test"}""", MediaType.applicationJson),
        headerPairs = List("Authorization" -> "Bearer token", "Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    val body = bodyText(response)
    assert(body.contains("\"type\":\"about:blank\""), s"Missing RFC 9457 type: $body")
    assert(body.contains("\"title\":\"Bad Request\""), s"Missing title: $body")
    assert(body.contains("\"errors\""), s"Missing errors array: $body")
    assert(body.contains("\"in\":\"path\""), s"Missing extraction source: $body")
  }

  test("POST with missing header AND malformed body surfaces decode error") {
    // M24/M21: melian-closeout-decisions-2026-12-30.md and melian-audit-findings-v2-2026-12-30.md
    // require one composite response carrying both extraction and body entries.
    val handler: (Path[UUID], Header[BearerToken], Json[CreateCommand]) => Eru[Nothing, Ok[Workspace]] =
      (id, auth, cmd) => { val _ = auth; Eru.succeed(Ok(Workspace(id, cmd.name))) }

    val router = Router.builder.post("/workspaces/:id", handler).build.getOrElse(fail("build failed"))

    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/workspaces/550e8400-e29b-41d4-a716-446655440000",
        body = Body.text("not json", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    val body = bodyText(response)
    assert(
      body.contains("parse") || body.contains("Decode") || body.contains("decode"),
      s"Should mention body error: $body"
    )
    assert(body.contains("\"in\":\"header\""), s"Missing header extraction entry: $body")
    assert(body.contains("Authorization"), s"Missing Authorization extraction field: $body")
    assert(body.contains("\"in\":\"body\""), s"Missing body error entry: $body")
    assert(
      body.contains("\"stage\":\"parse\"") || body.contains("\"stage\":\"decode\""),
      s"Missing body parse/decode stage: $body"
    )
  }

  test("POST with missing header AND valid body accumulates extraction error") {
    val handler: (Path[UUID], Header[BearerToken], Json[CreateCommand]) => Eru[Nothing, Ok[Workspace]] =
      (id, auth, cmd) => { val _ = auth; Eru.succeed(Ok(Workspace(id, cmd.name))) }

    val router = Router.builder.post("/workspaces/:id", handler).build.getOrElse(fail("build failed"))

    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/workspaces/550e8400-e29b-41d4-a716-446655440000",
        body = Body.text("""{"name":"test"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    val body = bodyText(response)
    assert(body.contains("Authorization") || body.contains("header"), s"Should mention missing header: $body")
  }

  // --- QUERY (RFC 10008) ---

  test("QUERY with JSON body dispatches") {
    val handler: Json[CreateCommand] => Eru[Nothing, Ok[String]] =
      (cmd: Json[CreateCommand]) => Eru.succeed(Ok(s"query-${cmd.name}"))

    val router = Router.builder.query("/search", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.QUERY,
        "/search",
        body = Body.text("""{"name":"needle"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("query-needle"))
  }

  test("QUERY to a path with a non-QUERY route returns 405") {
    val handler: Json[CreateCommand] => Eru[Nothing, Ok[String]] =
      (cmd: Json[CreateCommand]) => Eru.succeed(Ok(cmd.name))

    val router = Router.builder.post("/search", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.QUERY,
        "/search",
        body = Body.text("""{"name":"x"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.MethodNotAllowed)
  }

  // --- Query extraction ---

  test("GET with required query param extracts value") {
    val handler: Query["page", Int] => Eru[Nothing, Ok[String]] =
      (page: Query["page", Int]) => Eru.succeed(Ok(s"page-$page"))

    val router = Router.builder.get("/items", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWithQuery(Method.GET, "/items?page=3"))

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("page-3"))
  }

  test("GET with missing required query param returns error") {
    val handler: Query["page", Int] => Eru[Nothing, Ok[String]] =
      (page: Query["page", Int]) => Eru.succeed(Ok(s"page-$page"))

    val router = Router.builder.get("/items", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWithQuery(Method.GET, "/items"))

    assertEquals(response.status, StatusCode.BadRequest)
    val body = bodyText(response)
    assert(body.contains("page"), s"Should mention missing param: $body")
  }

  test("GET with invalid query param type returns error") {
    val handler: Query["page", Int] => Eru[Nothing, Ok[String]] =
      (page: Query["page", Int]) => Eru.succeed(Ok(s"page-$page"))

    val router = Router.builder.get("/items", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWithQuery(Method.GET, "/items?page=abc"))

    assertEquals(response.status, StatusCode.BadRequest)
    val body = bodyText(response)
    assert(body.contains("page"), s"Should mention param name: $body")
  }

  test("GET with optional query param present extracts Some") {
    val handler: Query["status", Option[String]] => Eru[Nothing, Ok[String]] =
      (status: Query["status", Option[String]]) => Eru.succeed(Ok(s"status-${status.getOrElse("none")}"))

    val router = Router.builder.get("/items", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWithQuery(Method.GET, "/items?status=active"))

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("status-active"))
  }

  test("GET with optional query param absent returns None") {
    val handler: Query["status", Option[String]] => Eru[Nothing, Ok[String]] =
      (status: Query["status", Option[String]]) => Eru.succeed(Ok(s"status-${status.getOrElse("none")}"))

    val router = Router.builder.get("/items", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWithQuery(Method.GET, "/items"))

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("status-none"))
  }

  test("query parameter preserves a literal plus character") {
    val handler: Query["q", String] => Eru[Nothing, Ok[String]] =
      (q: Query["q", String]) => Eru.succeed(Ok(s"q-$q"))

    val router = Router.builder.get("/search", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWithQuery(Method.GET, "/search?q=a+b"))

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("q-a+b"), s"Expected literal plus, got: ${bodyText(response)}")
  }

  test("malformed percent-encoding in a query parameter does not crash") {
    val handler: Query["q", String] => Eru[Nothing, Ok[String]] =
      (q: Query["q", String]) => Eru.succeed(Ok(s"q-$q"))

    val router = Router.builder.get("/search", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWithQuery(Method.GET, "/search?q=%ZZ"))

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("q-%ZZ"), s"Expected literal fallback, got: ${bodyText(response)}")
  }

  test("GET with path param and multiple query params") {
    val handler: (Path[UUID], Query["page", Int], Query["limit", Int]) => Eru[Nothing, Ok[String]] =
      (id, page, limit) => Eru.succeed(Ok(s"$id:page=$page:limit=$limit"))

    val router = Router.builder.get("/users/:id/items", handler).build.getOrElse(fail("build failed"))
    val testId = "550e8400-e29b-41d4-a716-446655440000"
    val response = run(router.toHandler, requestWithQuery(Method.GET, s"/users/$testId/items?page=2&limit=50"))

    assertEquals(response.status, StatusCode.Ok)
    val body = bodyText(response)
    assert(body.contains(testId), s"Missing ID: $body")
    assert(body.contains("page=2"), s"Missing page: $body")
    assert(body.contains("limit=50"), s"Missing limit: $body")
  }

  // --- Valar validation ---

  case class ValidatedCommand(name: String, count: Int)

  given Decoder[JsonValue, ValidatedCommand] with {
    def decode(value: JsonValue): org.ardaproject.sarati.Result[org.ardaproject.sarati.DecodeError, ValidatedCommand] =
      value match {
        case JsonValue.Object(fields) =>
          (fields.get("name"), fields.get("count")) match {
            case (Some(JsonValue.Str(n)), Some(JsonValue.Number(c, _))) =>
              org.ardaproject.sarati.Result.Success(ValidatedCommand(n, c.toInt), 0)
            case _ =>
              org.ardaproject.sarati.Result.Failure(
                List(org.ardaproject.sarati.DecodeError.MissingField("name/count", (line = 1, column = 1, offset = 0))),
                (line = 1, column = 1, offset = 0)
              )
          }
        case _ =>
          org.ardaproject.sarati.Result.Failure(
            List(
              org.ardaproject.sarati.DecodeError.TypeMismatch("Object", "other", (line = 1, column = 1, offset = 0))
            ),
            (line = 1, column = 1, offset = 0)
          )
      }
  }

  given Validator[ValidatedCommand] with {
    def validate(a: ValidatedCommand): ValidationResult[ValidatedCommand] = {
      val nameResult =
        if a.name.nonEmpty then ValidationResult.Valid(a.name)
        else
          ValidationResult.Invalid(
            Vector(ValidationError(message = "name must not be empty", fieldPath = List("name")))
          )
      val countResult =
        if a.count > 0 then ValidationResult.Valid(a.count)
        else
          ValidationResult.Invalid(
            Vector(ValidationError(message = "count must be positive", fieldPath = List("count")))
          )
      (nameResult, countResult) match {
        case (ValidationResult.Valid(n), ValidationResult.Valid(c)) =>
          ValidationResult.Valid(ValidatedCommand(n, c))
        case _ =>
          val errors = List(nameResult, countResult).collect { case ValidationResult.Invalid(errs) =>
            errs
          }.flatten.toVector
          ValidationResult.Invalid(errors)
      }
    }
  }

  test("POST with valid body passes validation") {
    val handler: (Header[BearerToken], Json[ValidatedCommand]) => Eru[Nothing, Ok[String]] =
      (auth, cmd) => { val _ = auth; Eru.succeed(Ok(s"${cmd.name}:${cmd.count}")) }

    val router = Router.builder.post("/commands", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/commands",
        body = Body.text("""{"name":"deploy","count":3}""", MediaType.applicationJson),
        headerPairs = List("Authorization" -> "Bearer token", "Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("deploy:3"))
  }

  test("POST with invalid body returns 422 with validation errors") {
    val handler: (Header[BearerToken], Json[ValidatedCommand]) => Eru[Nothing, Ok[String]] =
      (auth, cmd) => { val _ = auth; Eru.succeed(Ok(s"${cmd.name}:${cmd.count}")) }

    val router = Router.builder.post("/commands", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/commands",
        body = Body.text("""{"name":"","count":-1}""", MediaType.applicationJson),
        headerPairs = List("Authorization" -> "Bearer token", "Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode(422).unsafeRunSync())
    val body = bodyText(response)
    assert(body.contains("Unprocessable Entity"), s"Missing title: $body")
    assert(body.contains("name"), s"Missing field path for name: $body")
    assert(body.contains("count"), s"Missing field path for count: $body")
  }

  test("POST validation errors accumulate across fields") {
    val handler: (Header[BearerToken], Json[ValidatedCommand]) => Eru[Nothing, Ok[String]] =
      (auth, cmd) => { val _ = auth; Eru.succeed(Ok(s"${cmd.name}:${cmd.count}")) }

    val router = Router.builder.post("/commands", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/commands",
        body = Body.text("""{"name":"","count":-1}""", MediaType.applicationJson),
        headerPairs = List("Authorization" -> "Bearer token", "Content-Type" -> "application/json")
      )
    )

    val body = bodyText(response)
    assert(body.contains("2 validation error"), s"Should have 2 errors: $body")
  }

  // --- Coded body (Content-Type dispatch) ---

  test("Coded body dispatches on Content-Type: JSON, XML, YAML") {
    import org.ardaproject.sarati.codec.JsonDecoders.given
    import org.ardaproject.sarati.codec.XmlDecoders.given
    import org.ardaproject.sarati.codec.YamlDecoders.given

    given Validator[String] with {
      def validate(a: String): ValidationResult[String] = ValidationResult.Valid(a)
    }

    val handler: Coded[String] => Eru[Nothing, Ok[String]] =
      (s: Coded[String]) => Eru.succeed(Ok(s"got:$s"))

    val router = Router.builder.post("/coded", handler).build.getOrElse(fail("build failed"))

    val jsonResp = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/coded",
        body = Body.text("\"hello\"", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(jsonResp.status, StatusCode.Ok, s"JSON response: ${jsonResp.status} body=${bodyText(jsonResp)}")
    assert(bodyText(jsonResp).contains("hello"), s"JSON body: ${bodyText(jsonResp)}")

    val xmlResp = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/coded",
        body = Body.text("<root>world</root>", MediaType.applicationXml),
        headerPairs = List("Content-Type" -> "application/xml")
      )
    )
    assertEquals(xmlResp.status, StatusCode.Ok)
    assert(bodyText(xmlResp).contains("world"), s"XML body: ${bodyText(xmlResp)}")

    val yamlResp = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/coded",
        body = Body.text("yamlValue"),
        headerPairs = List("Content-Type" -> "application/yaml")
      )
    )
    assertEquals(yamlResp.status, StatusCode.Ok)
    assert(bodyText(yamlResp).contains("yamlValue"), s"YAML body: ${bodyText(yamlResp)}")
  }

  // --- Form body (urlencoded) ---

  test("Form body decodes urlencoded fields") {
    case class LoginForm(username: String, password: String)

    given FormDecoder[LoginForm] with {
      def decode(form: Map[String, String]): Either[Vector[FieldError], LoginForm] =
        (form.get("username"), form.get("password")) match {
          case (Some(u), Some(p)) => Right(LoginForm(u, p))
          case _ => Left(Vector(FieldError("form", "missing username or password", None)))
        }
    }

    given Validator[LoginForm] with {
      def validate(a: LoginForm): ValidationResult[LoginForm] = ValidationResult.Valid(a)
    }

    val handler: Form[LoginForm] => Eru[Nothing, Ok[String]] =
      (f: Form[LoginForm]) => Eru.succeed(Ok(s"user:${f.username}"))

    val router = Router.builder.post("/login", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/login",
        body = Body.text("username=alice&password=secret"),
        headerPairs = List("Content-Type" -> "application/x-www-form-urlencoded")
      )
    )

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("user:alice"), s"Form body: ${bodyText(response)}")
  }

  test("Coded body with derived CodedDecoder decodes a case class") {
    import org.ardaproject.sarati.codec.JsonDecoders.given
    import org.ardaproject.sarati.codec.XmlDecoders.given
    import org.ardaproject.sarati.codec.YamlDecoders.given

    case class Payload(name: String, count: Int)

    given CodedDecoder[Payload] = CodedDecoder.derived
    given Validator[Payload] = Validator.derive

    val handler: Coded[Payload] => Eru[Nothing, Ok[String]] =
      (p: Coded[Payload]) => Eru.succeed(Ok(s"${p.name}:${p.count}"))

    val router = Router.builder.post("/payload", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/payload",
        body = Body.text("""{"name":"widget","count":3}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("widget:3"), s"Body: ${bodyText(response)}")
  }

  test("Coded body with unsupported Content-Type returns 415") {
    import org.ardaproject.sarati.codec.JsonDecoders.given
    import org.ardaproject.sarati.codec.XmlDecoders.given
    import org.ardaproject.sarati.codec.YamlDecoders.given

    given Validator[String] with {
      def validate(a: String): ValidationResult[String] = ValidationResult.Valid(a)
    }

    val handler: Coded[String] => Eru[Nothing, Ok[String]] =
      (s: Coded[String]) => Eru.succeed(Ok(s))

    val router = Router.builder.post("/coded", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/coded",
        body = Body.text("whatever"),
        headerPairs = List("Content-Type" -> "text/csv")
      )
    )

    assertEquals(response.status, StatusCode.UnsupportedMediaType)
  }

  test("Form body with derived FormDecoder") {
    case class LoginForm(username: String, count: Int, note: Option[String])

    given FormDecoder[LoginForm] = FormDecoder.derived
    given Validator[LoginForm] with {
      def validate(a: LoginForm): ValidationResult[LoginForm] = ValidationResult.Valid(a)
    }

    val handler: Form[LoginForm] => Eru[Nothing, Ok[String]] =
      (f: Form[LoginForm]) => Eru.succeed(Ok(s"${f.username}:${f.count}:${f.note.getOrElse("none")}"))

    val router = Router.builder.post("/login2", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/login2",
        body = Body.text("username=bob&count=7"),
        headerPairs = List("Content-Type" -> "application/x-www-form-urlencoded")
      )
    )

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("bob:7:none"), s"Body: ${bodyText(response)}")
  }

  test("Form body with derived FormDecoder rejects missing required field") {
    case class LoginForm(username: String, count: Int)

    given FormDecoder[LoginForm] = FormDecoder.derived
    given Validator[LoginForm] with {
      def validate(a: LoginForm): ValidationResult[LoginForm] = ValidationResult.Valid(a)
    }

    val handler: Form[LoginForm] => Eru[Nothing, Ok[String]] =
      (f: Form[LoginForm]) => Eru.succeed(Ok(f.username))

    val router = Router.builder.post("/login3", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/login3",
        body = Body.text("username=bob"),
        headerPairs = List("Content-Type" -> "application/x-www-form-urlencoded")
      )
    )

    assertEquals(response.status, StatusCode(422).unsafeRunSync())
  }

  // --- HEAD auto-generation (RFC 9110 9.3.2) ---

  test("HEAD auto-generated from GET returns status and headers without body") {
    val handler: Path[UUID] => Eru[Nothing, Ok[Workspace]] =
      (id: Path[UUID]) => Eru.succeed(Ok(Workspace(id, "name")))

    val router = Router.builder.get("/users/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.HEAD, "/users/550e8400-e29b-41d4-a716-446655440000"))

    assertEquals(response.status, StatusCode.Ok)
    assert(response.body.isEmpty, s"HEAD must have an empty body, got: ${response.body}")
    assert(
      response.headers.contentTypeRaw.exists(_.contains("json")),
      "HEAD must preserve the GET response's Content-Type"
    )
  }

  test("HEAD preserves the GET response's Content-Length") {
    val handler: Path[UUID] => Eru[Nothing, Ok[Workspace]] =
      (id: Path[UUID]) => Eru.succeed(Ok(Workspace(id, "name")))

    val router = Router.builder.get("/users/:id", handler).build.getOrElse(fail("build failed"))
    val path = "/users/550e8400-e29b-41d4-a716-446655440000"

    val getResponse = run(router.toHandler, requestWith(Method.GET, path))
    val headResponse = run(router.toHandler, requestWith(Method.HEAD, path))

    val headLength = headResponse.headers.getFirst("Content-Length").map(_.value.toLong)
    assertEquals(headLength, getResponse.body.contentLength, "HEAD must report the GET body length")
  }

  test("explicit HEAD route serves without body") {
    val handler: () => Eru[Nothing, Ok[String]] =
      () => Eru.succeed(Ok("explicit-head"))

    val router = Router.builder.head("/explicit", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.HEAD, "/explicit"))

    assertEquals(response.status, StatusCode.Ok)
    assert(response.body.isEmpty, s"Explicit HEAD must have an empty body, got: ${response.body}")
  }

  test("405 Allow header advertises HEAD for a GET route") {
    val handler: Path[UUID] => Eru[Nothing, Ok[String]] =
      (id: Path[UUID]) => Eru.succeed(Ok(s"user-${id}"))

    val router = Router.builder.get("/users/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.POST, "/users/550e8400-e29b-41d4-a716-446655440000"))

    assertEquals(response.status, StatusCode.MethodNotAllowed)
    val allow = response.headers.getFirst("Allow").map(_.value).getOrElse("")
    assert(allow.contains("GET"), s"Allow should contain GET: $allow")
    assert(allow.contains("HEAD"), s"Allow should contain HEAD: $allow")
  }

  test("route summary, description, and tags flow into the operation schema") {
    val handler: () => Eru[Nothing, Ok[String]] =
      () => Eru.succeed(Ok("ok"))

    val builder = Router.builder.get(
      "/meta",
      handler,
      summary = "A summary",
      description = "A description",
      tags = "one, two"
    )
    val schema = builder.operationSchemas.head

    assertEquals(schema.summary, Some("A summary"))
    assertEquals(schema.description, Some("A description"))
    assertEquals(schema.tags, Vector("one", "two"))
  }

  // --- Redirect / no-body status ---

  test("SeeOther response sets 303 with Location header") {
    val target = Uri.http("example.org", path = "/elsewhere")
    val handler: () => Eru[Nothing, SeeOther] =
      () => Eru.succeed(SeeOther(target))

    val router = Router.builder.get("/redirect", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/redirect"))

    assertEquals(response.status, StatusCode.SeeOther)
    assert(response.headers.getFirst("Location").exists(_.value.contains("/elsewhere")), "Missing Location header")
  }

  test("NotModified response sets 304") {
    val handler: () => Eru[Nothing, NotModified.type] =
      () => Eru.succeed(NotModified)

    val router = Router.builder.get("/cached", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/cached"))

    assertEquals(response.status, StatusCode.NotModified)
  }

  // --- EventStream / SSE ---

  test("GET returning raw EventStream produces SSE response") {
    val handler: Path[UUID] => Eru[Nothing, EventStream[ServerSentEvent]] =
      (_: Path[UUID]) => {
        val events = List(
          ServerSentEvent.data("hello"),
          ServerSentEvent.data("world")
        )
        Eru.succeed(EventStream(EventSource.fromServerSentEvents(events)))
      }

    val router = Router.builder.get("/events/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/events/550e8400-e29b-41d4-a716-446655440000"))

    assertEquals(response.status, StatusCode.Ok)
    val contentType = response.headers.contentTypeRaw
    assert(contentType.exists(_.contains("event-stream")), s"Expected text/event-stream, got: $contentType")
  }

  test("raw EventStream body contains SSE-formatted events verbatim") {
    val handler: () => Eru[Nothing, EventStream[ServerSentEvent]] =
      () =>
        Eru.succeed(
          EventStream(
            EventSource.fromServerSentEvents(
              List(
                ServerSentEvent.data("event-one"),
                ServerSentEvent.event("update", "event-two")
              )
            )
          )
        )

    val router = Router.builder.get("/feed", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/feed"))

    assertEquals(response.status, StatusCode.Ok)
    val bodyContent = response.body match {
      case s: Body.Stream => s.asString().unsafeRunSync()
      case Body.Text(text, _, _) => text
      case other => fail(s"Expected streaming body, got: $other"); ""
    }
    assert(bodyContent.contains("data: event-one"), s"Missing first event: $bodyContent")
    assert(bodyContent.contains("data: event-two"), s"Missing second event: $bodyContent")
    assert(bodyContent.contains("event: update"), s"Missing event type: $bodyContent")
  }

  test("typed EventStream JSON-encodes each event as a data frame") {
    case class Tick(n: Int)

    import org.ardaproject.sarati.codec.JsonEncoders.given
    given Encoder[Tick, JsonValue] = Encoder.derived

    val handler: () => Eru[Nothing, EventStream[Tick]] =
      () => Eru.succeed(EventStream(EventSource.fromList(List(Tick(1), Tick(2)))))

    val router = Router.builder.get("/ticks", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/ticks"))

    assertEquals(response.status, StatusCode.Ok)
    val bodyContent = response.body match {
      case s: Body.Stream => s.asString().unsafeRunSync()
      case Body.Text(text, _, _) => text
      case other => fail(s"Expected streaming body, got: $other"); ""
    }
    assert(bodyContent.contains("""data: {"n":1}"""), s"Missing encoded first event: $bodyContent")
    assert(bodyContent.contains("""data: {"n":2}"""), s"Missing encoded second event: $bodyContent")
  }

  // --- Sum types: enums and sealed hierarchies ---

  import org.ardaproject.sarati.codec.JsonDecoders.given
  import org.ardaproject.sarati.codec.JsonEncoders.given

  enum SpecStatus {
    case Active, Inactive, Archived
  }

  enum SpecShape {
    case Circle(radius: Double)
    case Rectangle(width: Double, height: Double)
  }

  sealed trait SpecPayment
  case class SpecCard(number: String) extends SpecPayment
  case class SpecCash(amount: Double) extends SpecPayment

  given Encoder[SpecShape, JsonValue] = Encoder.derived
  given Decoder[JsonValue, SpecShape] = Decoder.derived
  given Validator[SpecShape] = Validator.derive

  given Encoder[SpecPayment, JsonValue] = Encoder.derived
  given Decoder[JsonValue, SpecPayment] = Decoder.derived
  given Validator[SpecPayment] = Validator.derive

  test("GET with enum query param extracts the matching case") {
    val handler: Query["status", SpecStatus] => Eru[Nothing, Ok[String]] =
      (status: Query["status", SpecStatus]) => Eru.succeed(Ok(s"status-${status}"))

    val router = Router.builder.get("/widgets", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWithQuery(Method.GET, "/widgets?status=Active"))

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("status-Active"), s"Expected Active, got: ${bodyText(response)}")
  }

  test("GET with invalid enum query param returns a 400 naming the accepted labels") {
    val handler: Query["status", SpecStatus] => Eru[Nothing, Ok[String]] =
      (status: Query["status", SpecStatus]) => Eru.succeed(Ok(s"status-${status}"))

    // M11: this test asserts development-only accepted-label details.
    val router = Router.builder
      .get("/widgets", handler)
      .build(using ErrorSanitizer.development)
      .getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWithQuery(Method.GET, "/widgets?status=active"))

    assertEquals(response.status, StatusCode.BadRequest)
    val body = bodyText(response)
    assert(body.contains("status"), s"Should mention param name: $body")
    assert(body.contains("Active"), s"Should list accepted labels: $body")
  }

  test("POST with tagged ADT enum body decodes the _type variant") {
    val handler: Json[SpecShape] => Eru[Nothing, Ok[String]] =
      (shape: Json[SpecShape]) =>
        Eru.succeed(Ok(shape match {
          case SpecShape.Circle(r) => s"circle-$r"
          case SpecShape.Rectangle(w, h) => s"rect-$w-$h"
        }))

    val router = Router.builder.post("/shapes", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/shapes",
        body = Body.text("""{"_type":"Circle","radius":4.5}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("circle-4.5"), s"Expected decoded Circle, got: ${bodyText(response)}")
  }

  test("POST with unknown _type tag is rejected as a decode failure") {
    val handler: Json[SpecShape] => Eru[Nothing, Ok[String]] =
      (shape: Json[SpecShape]) => Eru.succeed(Ok(shape.toString))

    val router = Router.builder.post("/shapes", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/shapes",
        body = Body.text("""{"_type":"Triangle","sides":3}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    // Melian's error taxonomy reserves 422 for Valar validation failures; an unrecognized
    // discriminator is a body decode failure and surfaces as 400.
    assertEquals(response.status, StatusCode.BadRequest)
    assert(
      bodyText(response).contains("Invalid request body structure"),
      s"Expected problem+json decode failure, got: ${bodyText(response)}"
    )
  }

  test("GET returns an ADT enum response serialized with the _type tag") {
    val handler: Path[UUID] => Eru[Nothing, Ok[SpecShape]] =
      _ => Eru.succeed(Ok(SpecShape.Circle(2.5)))

    val router = Router.builder.get("/shapes/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/shapes/550e8400-e29b-41d4-a716-446655440000"))

    assertEquals(response.status, StatusCode.Ok)
    val body = bodyText(response)
    assert(body.contains("\"_type\":\"Circle\""), s"Expected _type tag, got: $body")
    assert(body.contains("\"radius\":2.5"), s"Expected radius field, got: $body")
  }

  test("GET returns a sealed trait response serialized with the _type tag") {
    val handler: Path[UUID] => Eru[Nothing, Ok[SpecPayment]] =
      _ => Eru.succeed(Ok(SpecCard("1234-5678")))

    val router = Router.builder.get("/payments/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/payments/550e8400-e29b-41d4-a716-446655440000"))

    assertEquals(response.status, StatusCode.Ok)
    val body = bodyText(response)
    assert(body.contains("\"_type\":\"SpecCard\""), s"Expected _type tag, got: $body")
    assert(body.contains("\"number\":\"1234-5678\""), s"Expected number field, got: $body")
  }

  // --- Route trie parameter binding (M1) ---

  test("M1: GET /users/:id and DELETE /users/:name keep their own parameter names") {
    val getUser: Path[String] => Eru[Nothing, Ok[String]] =
      (id: Path[String]) => Eru.succeed(Ok(s"get-$id"))
    val deleteUser: Path[String] => Eru[Nothing, Ok[String]] =
      (name: Path[String]) => Eru.succeed(Ok(s"del-$name"))

    val router = Router.builder
      .get("/users/:id", getUser)
      .delete("/users/:name", deleteUser)
      .build
      .getOrElse(fail("build failed"))

    val getResponse = run(router.toHandler, requestWith(Method.GET, "/users/42"))
    val deleteResponse = run(router.toHandler, requestWith(Method.DELETE, "/users/42"))

    assertEquals(getResponse.status, StatusCode.Ok)
    assert(bodyText(getResponse).contains("get-42"), s"GET body: ${bodyText(getResponse)}")
    assertEquals(deleteResponse.status, StatusCode.Ok)
    assert(bodyText(deleteResponse).contains("del-42"), s"DELETE body: ${bodyText(deleteResponse)}")
  }

  test("M1: reverse insertion order keeps per-route parameter names") {
    val getUser: Path[String] => Eru[Nothing, Ok[String]] =
      (id: Path[String]) => Eru.succeed(Ok(s"get-$id"))
    val deleteUser: Path[String] => Eru[Nothing, Ok[String]] =
      (name: Path[String]) => Eru.succeed(Ok(s"del-$name"))

    val router = Router.builder
      .delete("/users/:name", deleteUser)
      .get("/users/:id", getUser)
      .build
      .getOrElse(fail("build failed"))

    val getResponse = run(router.toHandler, requestWith(Method.GET, "/users/42"))
    val deleteResponse = run(router.toHandler, requestWith(Method.DELETE, "/users/42"))

    assert(bodyText(getResponse).contains("get-42"), s"GET body: ${bodyText(getResponse)}")
    assert(bodyText(deleteResponse).contains("del-42"), s"DELETE body: ${bodyText(deleteResponse)}")
  }

  test("M1: parameterized paths with different names bind their own parameter values") {
    val getA: Path[String] => Eru[Nothing, Ok[String]] =
      (x: Path[String]) => Eru.succeed(Ok(s"a-$x"))
    val getB: Path[String] => Eru[Nothing, Ok[String]] =
      (y: Path[String]) => Eru.succeed(Ok(s"b-$y"))
    val getOne: Path[String] => Eru[Nothing, Ok[String]] =
      (x: Path[String]) => Eru.succeed(Ok(s"one-$x"))
    val getTwo: Path[String] => Eru[Nothing, Ok[String]] =
      (y: Path[String]) => Eru.succeed(Ok(s"two-$y"))

    val router = Router.builder
      .get("/a/:x", getA)
      .get("/b/:y", getB)
      .get("/shared/:x/one", getOne)
      .get("/shared/:y/two", getTwo)
      .build
      .getOrElse(fail("build failed"))

    assert(bodyText(run(router.toHandler, requestWith(Method.GET, "/a/1"))).contains("a-1"))
    assert(bodyText(run(router.toHandler, requestWith(Method.GET, "/b/2"))).contains("b-2"))
    assert(bodyText(run(router.toHandler, requestWith(Method.GET, "/shared/3/one"))).contains("one-3"))
    assert(bodyText(run(router.toHandler, requestWith(Method.GET, "/shared/4/two"))).contains("two-4"))
  }

  // --- Backtracking lookup and combined method matching (M27) ---

  test("M27: literal branch backtracks to parameter route and literal route still wins") {
    val literal: () => Eru[Nothing, Ok[String]] =
      () => Eru.succeed(Ok("literal"))
    val profile: Path[String] => Eru[Nothing, Ok[String]] =
      (id: Path[String]) => Eru.succeed(Ok(s"param-$id"))

    val router = Router.builder
      .get("/users/me/settings", literal)
      .get("/users/:id/profile", profile)
      .build
      .getOrElse(fail("build failed"))

    val meProfile = run(router.toHandler, requestWith(Method.GET, "/users/me/profile"))
    assertEquals(meProfile.status, StatusCode.Ok)
    assert(bodyText(meProfile).contains("param-me"), s"Body: ${bodyText(meProfile)}")

    val meSettings = run(router.toHandler, requestWith(Method.GET, "/users/me/settings"))
    assertEquals(meSettings.status, StatusCode.Ok)
    assert(bodyText(meSettings).contains("literal"), s"Body: ${bodyText(meSettings)}")

    val bobProfile = run(router.toHandler, requestWith(Method.GET, "/users/bob/profile"))
    assertEquals(bobProfile.status, StatusCode.Ok)
    assert(bodyText(bobProfile).contains("param-bob"), s"Body: ${bodyText(bobProfile)}")
  }

  test("M27: method mismatch falls back to parameter branch and combines Allow methods") {
    val postLiteral: Json[CreateCommand] => Eru[Nothing, Ok[String]] =
      (cmd: Json[CreateCommand]) => Eru.succeed(Ok(s"post-literal-${cmd.name}"))
    val getParam: Path[String] => Eru[Nothing, Ok[String]] =
      (id: Path[String]) => Eru.succeed(Ok(s"get-param-$id"))

    val router = Router.builder
      .post("/users/me/settings", postLiteral)
      .get("/users/:id/settings", getParam)
      .build
      .getOrElse(fail("build failed"))

    val fallback = run(router.toHandler, requestWith(Method.GET, "/users/me/settings"))
    assertEquals(fallback.status, StatusCode.Ok)
    assert(bodyText(fallback).contains("get-param-me"), s"Body: ${bodyText(fallback)}")

    val literalPost = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/users/me/settings",
        body = Body.text("""{"name":"x"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(literalPost.status, StatusCode.Ok)
    assert(bodyText(literalPost).contains("post-literal-x"), s"Body: ${bodyText(literalPost)}")

    val methodNotAllowed = run(router.toHandler, requestWith(Method.DELETE, "/users/me/settings"))
    assertEquals(methodNotAllowed.status, StatusCode.MethodNotAllowed)
    val allow = methodNotAllowed.headers.getFirst("Allow").map(_.value).getOrElse("")
    assert(allow.contains("GET"), s"Allow should contain GET: $allow")
    assert(allow.contains("HEAD"), s"Allow should contain HEAD: $allow")
    assert(allow.contains("POST"), s"Allow should contain POST: $allow")
  }

  test("M27: 404 when no branch matches and 405 when one branch matches") {
    val literal: () => Eru[Nothing, Ok[String]] =
      () => Eru.succeed(Ok("literal"))
    val profile: Path[String] => Eru[Nothing, Ok[String]] =
      (id: Path[String]) => Eru.succeed(Ok(s"param-$id"))

    val router = Router.builder
      .get("/users/me/settings", literal)
      .get("/users/:id/profile", profile)
      .build
      .getOrElse(fail("build failed"))

    val notFound = run(router.toHandler, requestWith(Method.GET, "/users/me/unknown"))
    assertEquals(notFound.status, StatusCode.NotFound)

    val wrongMethod = run(router.toHandler, requestWith(Method.DELETE, "/users/bob/profile"))
    assertEquals(wrongMethod.status, StatusCode.MethodNotAllowed)
    val allow = wrongMethod.headers.getFirst("Allow").map(_.value).getOrElse("")
    assert(allow.contains("GET"), s"Allow should contain GET: $allow")
    assert(allow.contains("HEAD"), s"Allow should contain HEAD: $allow")

    val literalBranchWrongMethod = run(router.toHandler, requestWith(Method.DELETE, "/users/me/profile"))
    assertEquals(literalBranchWrongMethod.status, StatusCode.MethodNotAllowed)
    val literalAllow = literalBranchWrongMethod.headers.getFirst("Allow").map(_.value).getOrElse("")
    assert(literalAllow.contains("GET"), s"Allow should contain GET: $literalAllow")
    assert(literalAllow.contains("HEAD"), s"Allow should contain HEAD: $literalAllow")
  }

  test("duplicate template parameter names are rejected by PathTemplate.parse") {
    val result = PathTemplate.parse("/a/:id/b/:id")
    val message = result match {
      case Left(error) => error
      case Right(_) => fail("Expected duplicate parameter rejection")
    }
    assert(message.contains(":id"), s"Message should name the duplicate parameter: $message")
    assert(message.contains("/a/:id/b/:id"), s"Message should name the path: $message")
  }

  test("build rejects a route entry whose template repeats a parameter name") {
    val handler: (Path[String], Path[String]) => Eru[Nothing, Ok[String]] =
      (a: Path[String], b: Path[String]) => { val _ = b; Eru.succeed(Ok(a)) }
    val valid = Router.builder.get("/a/:x/b/:y", handler).entries.head
    val invalid = valid.copy(pathTemplate = "/a/:id/b/:id")
    val result = Router.builder.addEntry(invalid).build
    assert(result.isLeft, "RouteTrie.build must reject duplicate template parameters")
  }

  // --- M8: path parameter percent-decoding ---

  private def header(response: Response[Body], name: String): Option[String] =
    response.headers.getFirst(name).map(_.value)

  private def assertPathExtractionError(
    response: Response[Body],
    field: String,
    detailFragment: String
  ): Unit = {
    assertEquals(response.status, StatusCode.BadRequest)
    assertEquals(
      response.body.mediaType.map(_.value),
      Some("application/problem+json"),
      s"Expected application/problem+json body, got: ${response.body.mediaType}"
    )
    val body = bodyText(response)
    assert(body.contains("\"in\":\"path\""), s"Missing path source: $body")
    assert(body.contains(s"\"field\":\"$field\""), s"Missing field $field: $body")
    assert(body.contains(detailFragment), s"Missing detail '$detailFragment': $body")
  }

  test("M8: path parameter percent-decodes a space before extraction") {
    val handler: Path[String] => Eru[Nothing, Ok[String]] =
      (name: Path[String]) => Eru.succeed(Ok(s"hello $name"))

    val router = Router.builder.get("/p/:name", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/p/John%20Doe"))

    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("hello John Doe"), s"Body: ${bodyText(response)}")
  }

  test("M8: path parameter percent-decodes multibyte UTF-8") {
    val handler: Path[String] => Eru[Nothing, Ok[String]] =
      (name: Path[String]) => Eru.succeed(Ok(name))

    val router = Router.builder.get("/p/:name", handler).build.getOrElse(fail("build failed"))
    val cafe = run(router.toHandler, requestWith(Method.GET, "/p/caf%C3%A9"))
    val euro = run(router.toHandler, requestWith(Method.GET, "/p/%E2%82%AC"))

    assertEquals(cafe.status, StatusCode.Ok)
    assert(bodyText(cafe).contains("café"), s"Body: ${bodyText(cafe)}")
    assertEquals(euro.status, StatusCode.Ok)
    assert(bodyText(euro).contains("€"), s"Body: ${bodyText(euro)}")
  }

  test("M8: path parameter keeps + literal before extraction") {
    val handler: Path[String] => Eru[Nothing, Ok[String]] =
      (name: Path[String]) => Eru.succeed(Ok(name))

    val router = Router.builder.get("/p/:name", handler).build.getOrElse(fail("build failed"))
    val rawPlus = run(router.toHandler, requestWith(Method.GET, "/p/a+b"))
    val escapedPlus = run(router.toHandler, requestWith(Method.GET, "/p/a%2Bb"))

    assertEquals(rawPlus.status, StatusCode.Ok)
    assert(bodyText(rawPlus).contains("a+b"), s"Body: ${bodyText(rawPlus)}")
    assertEquals(escapedPlus.status, StatusCode.Ok)
    assert(bodyText(escapedPlus).contains("a+b"), s"Body: ${bodyText(escapedPlus)}")
  }

  test("M8: malformed path escapes answer 400 without invoking the handler") {
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val handler: Path[String] => Eru[Nothing, Ok[String]] =
      (name: Path[String]) => {
        val _ = calls.incrementAndGet()
        Eru.succeed(Ok(name))
      }

    // M11: this test asserts development-only path decoder details.
    val router = Router.builder
      .get("/p/:name", handler)
      .build(using ErrorSanitizer.development)
      .getOrElse(fail("build failed"))
    List("/p/%ZZ", "/p/%", "/p/%2").foreach { path =>
      val response = run(router.toHandler, requestWith(Method.GET, path))
      assertPathExtractionError(
        response,
        "name",
        "Malformed percent-encoding in path parameter 'name'"
      )
    }
    assertEquals(calls.get(), 0, "Handler must not run when path decoding fails")
  }

  test("M8: invalid UTF-8 percent-encoding answers 400 extraction error") {
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val handler: Path[String] => Eru[Nothing, Ok[String]] =
      (name: Path[String]) => {
        val _ = calls.incrementAndGet()
        Eru.succeed(Ok(name))
      }

    // M11: this test asserts development-only path decoder details.
    val router = Router.builder
      .get("/p/:name", handler)
      .build(using ErrorSanitizer.development)
      .getOrElse(fail("build failed"))
    List("/p/%C3%28", "/p/%FF").foreach { path =>
      val response = run(router.toHandler, requestWith(Method.GET, path))
      assertPathExtractionError(
        response,
        "name",
        "Invalid UTF-8 percent-encoding in path parameter 'name'"
      )
    }
    assertEquals(calls.get(), 0, "Handler must not run for invalid UTF-8 path parameters")
  }

  test("M8: encoded path separators answer 400 extraction error in any hex case") {
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val handler: Path[String] => Eru[Nothing, Ok[String]] =
      (name: Path[String]) => {
        val _ = calls.incrementAndGet()
        Eru.succeed(Ok(name))
      }

    // M11: this test asserts development-only path decoder details.
    val router = Router.builder
      .get("/p/:name", handler)
      .build(using ErrorSanitizer.development)
      .getOrElse(fail("build failed"))
    List("/p/a%2Fb", "/p/a%5Cb", "/p/a%2fb", "/p/a%5cb").foreach { path =>
      val response = run(router.toHandler, requestWith(Method.GET, path))
      assertPathExtractionError(response, "name", "Encoded path separator in path parameter 'name'")
    }
    assertEquals(calls.get(), 0, "Handler must not run for encoded path separators")
  }

  test("M8: multiple malformed path parameters accumulate in parameter-name order") {
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    val handler: (Path[String], Path[String]) => Eru[Nothing, Ok[String]] =
      (a: Path[String], b: Path[String]) => {
        val _ = calls.incrementAndGet()
        Eru.succeed(Ok(s"$a/$b"))
      }

    val router = Router.builder.get("/p/:a/:b", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/p/%ZZ/%FG"))

    assertEquals(response.status, StatusCode.BadRequest)
    assertEquals(
      response.body.mediaType.map(_.value),
      Some("application/problem+json"),
      s"Expected application/problem+json body, got: ${response.body.mediaType}"
    )
    val body = bodyText(response)
    assert(body.contains("\"detail\":\"2 extraction error(s)\""), s"Expected two errors: $body")
    assert(body.contains("\"field\":\"a\""), s"Missing field a: $body")
    assert(body.contains("\"field\":\"b\""), s"Missing field b: $body")
    assert(
      body.indexOf("\"field\":\"a\"") < body.indexOf("\"field\":\"b\""),
      s"Expected parameter-name order: $body"
    )
    assertEquals(calls.get(), 0, "Handler must not run when any path parameter fails decoding")
  }

  test("M8: automatic Created Location re-encodes decoded path parameters") {
    val handler: Path[String] => Eru[Nothing, Created[String]] =
      (name: Path[String]) => Eru.succeed(Created(name))

    val router = Router.builder.get("/items/:name", handler).build.getOrElse(fail("build failed"))

    def check(path: String, expectedLocation: String, expectedBodyFragment: String): Unit = {
      val response = run(router.toHandler, requestWith(Method.GET, path))
      assertEquals(response.status, StatusCode.Created)
      assertEquals(header(response, "Location"), Some(expectedLocation))
      assert(bodyText(response).contains(expectedBodyFragment), s"Body: ${bodyText(response)}")
    }

    check("/items/John%20Doe", "/items/John%20Doe", "John Doe")
    check("/items/caf%c3%a9", "/items/caf%C3%A9", "café")
    check("/items/a+b", "/items/a+b", "a+b")
    check("/items/%3F", "/items/%3F", "?")
  }

  test("M5: explicit Created Location preserves scheme, authority, query, and fragment") {
    def check(uriString: String): Unit = {
      val location = Uri.parse(uriString).unsafeRunSync()
      val handler: () => Eru[Nothing, Created[String]] =
        () => Eru.succeed(Created("created", Some(location)))

      val router = Router.builder.get("/items", handler).build.getOrElse(fail("build failed"))
      val response = run(router.toHandler, requestWith(Method.GET, "/items"))

      assertEquals(response.status, StatusCode.Created)
      assertEquals(header(response, "Location"), Some(uriString))
      assert(bodyText(response).contains("created"), s"Body: ${bodyText(response)}")
    }

    check("https://example.com:8443/items/a%20b?x=y#frag")
    check("https://example.com/items/2")
    check("/items/1?x=y#frag")
  }

  test("M5: automatic Created Location encodes every substituted path parameter") {
    val handler: (Path[String], Path[String]) => Eru[Nothing, Created[String]] =
      (orgId: Path[String], id: Path[String]) => Eru.succeed(Created(s"$orgId:$id"))

    val router = Router.builder
      .get("/workspaces/:orgId/items/:id", handler)
      .build
      .getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.GET, "/workspaces/acme%20corp/items/caf%c3%a9"))

    assertEquals(response.status, StatusCode.Created)
    assertEquals(header(response, "Location"), Some("/workspaces/acme%20corp/items/caf%C3%A9"))
    assert(bodyText(response).contains("acme corp:café"), s"Body: ${bodyText(response)}")
  }

  test("M5: automatic Created Location on a collection template has no body-derived id") {
    val handler: Json[CreateCommand] => Eru[Nothing, Created[String]] =
      (cmd: Json[CreateCommand]) => Eru.succeed(Created(s"created-${cmd.name}"))

    val router = Router.builder.post("/workspaces", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/workspaces",
        body = Body.text("""{"name":"ws"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.Created)
    assertEquals(header(response, "Location"), Some("/workspaces"))
    assert(bodyText(response).contains("created-ws"), s"Body: ${bodyText(response)}")
  }
}
