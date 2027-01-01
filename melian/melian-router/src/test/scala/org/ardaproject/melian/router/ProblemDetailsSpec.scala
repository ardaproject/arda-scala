package org.ardaproject.melian.router

import munit.FunSuite

import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*
import org.ardaproject.melian.*
import org.ardaproject.melian.extraction.FromHeader.BearerToken
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.{Decoder, Encoder, JsonDecoders, XmlDecoders, YamlDecoders}
import org.ardaproject.valar.ValidationErrors.ValidationError
import org.ardaproject.valar.{ValidationResult, Validator}

/** Composite `RequestError` accumulation and unified Problem Details rendering (audit v2 M24). */
class ProblemDetailsSpec extends FunSuite {

  import JsonDecoders.given
  import XmlDecoders.given
  import YamlDecoders.given

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  given Validator[String] with {
    def validate(a: String): ValidationResult[String] = ValidationResult.Valid(a)
  }

  case class CreateCommand(name: String)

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

  given Validator[CreateCommand] = Validator.derive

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

  import SaratiBridge.given

  private def run(handler: Request[Body] => Eru[HttpError, Response[Body]], request: Request[Body]): Response[Body] =
    handler(request).unsafeRunSync()

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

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

  private def assertProblemJson(response: Response[Body]): Unit = {
    assertEquals(
      response.headers.getFirst("Content-Type").map(_.value),
      Some("application/problem+json"),
      s"Expected application/problem+json Content-Type header, got: ${response.headers.getFirst("Content-Type")}"
    )
    assertEquals(
      response.body.mediaType.map(_.value),
      Some("application/problem+json"),
      s"Expected application/problem+json, got: ${response.body.mediaType}"
    )
  }

  private def assertBefore(body: String, first: String, second: String): Unit = {
    val firstIndex = body.indexOf(first)
    val secondIndex = body.indexOf(second)
    assert(firstIndex >= 0, s"Missing '$first': $body")
    assert(secondIndex >= 0, s"Missing '$second': $body")
    assert(firstIndex < secondIndex, s"Expected '$first' before '$second': $body")
  }

  private def renderText(error: RequestError): (StatusCode, String) = {
    val response = ProblemDetails.render(error)
    (response.status, bodyText(response))
  }

  // --- Composite route responses ---

  test("invalid path and malformed JSON body accumulate path and decode entries in one response") {
    val calls = new AtomicInteger(0)
    val handler: (Path[UUID], Json[CreateCommand]) => Eru[Nothing, Ok[String]] =
      (id: Path[UUID], cmd: Json[CreateCommand]) => {
        val _ = (calls.incrementAndGet(), id)
        Eru.succeed(Ok(cmd.name))
      }

    // M11: this test asserts development-only parser details.
    val router = Router.builder
      .post("/workspaces/:workspaceId", handler)
      .build(using ErrorSanitizer.development)
      .getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/workspaces/not-a-uuid",
        body = Body.text("not json", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    assertProblemJson(response)
    val body = bodyText(response)
    assert(body.contains("\"detail\":\"2 error(s)\""), s"Expected combined detail: $body")
    assert(body.contains("\"in\":\"path\""), s"Missing path entry: $body")
    assert(body.contains("\"field\":\"workspaceId\""), s"Missing path field: $body")
    assert(body.contains("\"in\":\"body\""), s"Missing body entry: $body")
    assert(body.contains("\"stage\":\"decode\""), s"Missing decode stage: $body")
    assert(body.contains("JSON parse failed"), s"Missing JSON parse detail: $body")
    assertBefore(body, "\"in\":\"path\"", "\"in\":\"body\"")
    assertEquals(calls.get(), 0, "Handler must not run when any extraction or body error exists")
  }

  test("invalid path and malformed XML parse body accumulate path and parse entries") {
    val calls = new AtomicInteger(0)
    val handler: (Path[Int], Strict[Coded[String]]) => Eru[Nothing, Ok[String]] =
      (id: Path[Int], body: Strict[Coded[String]]) => {
        val _ = (calls.incrementAndGet(), id, body)
        Eru.succeed(Ok("unreachable"))
      }

    val router = Router.builder.post("/items/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/items/not-an-int",
        body = Body.text("<root", MediaType.applicationXml),
        headerPairs = List("Content-Type" -> "application/xml")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    assertProblemJson(response)
    val body = bodyText(response)
    assert(body.contains("\"in\":\"path\""), s"Missing path entry: $body")
    assert(body.contains("\"field\":\"id\""), s"Missing path field: $body")
    assert(body.contains("\"in\":\"body\""), s"Missing body entry: $body")
    assert(body.contains("\"stage\":\"parse\""), s"Missing parse stage: $body")
    assertBefore(body, "\"in\":\"path\"", "\"in\":\"body\"")
    assertEquals(calls.get(), 0, "Handler must not run when any extraction or body error exists")
  }

  test("missing header and malformed JSON body accumulate header and decode entries") {
    val calls = new AtomicInteger(0)
    val handler: (Header[BearerToken], Json[CreateCommand]) => Eru[Nothing, Ok[String]] =
      (auth: Header[BearerToken], cmd: Json[CreateCommand]) => {
        val _ = (calls.incrementAndGet(), auth)
        Eru.succeed(Ok(cmd.name))
      }

    val router = Router.builder.post("/workspaces", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/workspaces",
        body = Body.text("not json", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    assertProblemJson(response)
    val body = bodyText(response)
    assert(body.contains("\"in\":\"header\""), s"Missing header entry: $body")
    assert(body.contains("\"field\":\"Authorization\""), s"Missing header field: $body")
    assert(body.contains("\"in\":\"body\""), s"Missing body entry: $body")
    assert(body.contains("\"stage\":\"decode\""), s"Missing decode stage: $body")
    assertBefore(body, "\"in\":\"header\"", "\"in\":\"body\"")
    assertEquals(calls.get(), 0, "Handler must not run when any extraction or body error exists")
  }

  test("extraction and validation errors answer 400 with path and validation entries in one response") {
    val calls = new AtomicInteger(0)
    val handler: (Path[Int], Json[ValidatedCommand]) => Eru[Nothing, Ok[String]] =
      (id: Path[Int], cmd: Json[ValidatedCommand]) => {
        val _ = calls.incrementAndGet()
        Eru.succeed(Ok(s"$id:${cmd.name}:${cmd.count}"))
      }

    val router = Router.builder.post("/commands/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/commands/not-an-int",
        body = Body.text("""{"name":"","count":-1}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    assertProblemJson(response)
    val body = bodyText(response)
    assert(body.contains("\"title\":\"Bad Request\""), s"Expected 400 title: $body")
    assert(body.contains("\"detail\":\"3 error(s)\""), s"Expected three combined entries: $body")
    assert(body.contains("\"in\":\"path\""), s"Missing path entry: $body")
    assert(body.contains("\"field\":\"id\""), s"Missing path field: $body")
    assert(body.contains("\"stage\":\"validation\""), s"Missing validation stage: $body")
    assert(body.contains("\"path\":\"name\""), s"Missing validation path name: $body")
    assert(body.contains("\"path\":\"count\""), s"Missing validation path count: $body")
    assert(body.contains("name must not be empty"), s"Missing name detail: $body")
    assert(body.contains("count must be positive"), s"Missing count detail: $body")
    assertBefore(body, "\"in\":\"path\"", "\"stage\":\"validation\"")
    assertEquals(calls.get(), 0, "Handler must not run when validation fails")
  }

  test("multiple extraction sources and a malformed body accumulate in parameter order") {
    val calls = new AtomicInteger(0)
    val handler: (Path[Int], Query["page", Int], Header[BearerToken], Json[CreateCommand]) => Eru[Nothing, Ok[String]] =
      (id: Path[Int], page: Query["page", Int], auth: Header[BearerToken], cmd: Json[CreateCommand]) => {
        val _ = (calls.incrementAndGet(), id, page, auth)
        Eru.succeed(Ok(cmd.name))
      }

    val router = Router.builder.post("/multi/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/multi/not-an-int?page=abc",
        body = Body.text("not json", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    assertProblemJson(response)
    val body = bodyText(response)
    assert(body.contains("\"detail\":\"4 error(s)\""), s"Expected four combined entries: $body")
    assert(body.contains("\"field\":\"id\""), s"Missing path field: $body")
    assert(body.contains("\"field\":\"page\""), s"Missing query field: $body")
    assert(body.contains("\"field\":\"Authorization\""), s"Missing header field: $body")
    assert(body.contains("\"stage\":\"decode\""), s"Missing decode stage: $body")
    assertBefore(body, "\"field\":\"id\"", "\"field\":\"page\"")
    assertBefore(body, "\"field\":\"page\"", "\"field\":\"Authorization\"")
    assertBefore(body, "\"field\":\"Authorization\"", "\"stage\":\"decode\"")
    assertEquals(calls.get(), 0, "Handler must not run when any extraction or body error exists")
  }

  // --- Single-group controls ---

  test("single-group extraction failure keeps 400 and the extraction detail") {
    val handler: (Path[Int], Json[CreateCommand]) => Eru[Nothing, Ok[String]] =
      (id: Path[Int], cmd: Json[CreateCommand]) => Eru.succeed(Ok(s"$id:${cmd.name}"))

    val router = Router.builder.post("/items/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/items/not-an-int",
        body = Body.text("""{"name":"test"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    assertProblemJson(response)
    val body = bodyText(response)
    assert(body.contains("\"detail\":\"1 extraction error(s)\""), s"Expected extraction detail: $body")
    assert(body.contains("\"in\":\"path\""), s"Missing path entry: $body")
    assert(!body.contains("\"stage\""), s"Extraction-only body must not carry body stages: $body")
  }

  test("single-group parse failure keeps 400 and tags the parse entry") {
    val handler: (Path[Int], Strict[Coded[String]]) => Eru[Nothing, Ok[String]] =
      (id: Path[Int], body: Strict[Coded[String]]) => Eru.succeed(Ok(s"$id:$body"))

    val router = Router.builder.post("/items/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/items/7",
        body = Body.text("<root", MediaType.applicationXml),
        headerPairs = List("Content-Type" -> "application/xml")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    val body = bodyText(response)
    assert(body.contains("\"title\":\"Bad Request\""), s"Missing title: $body")
    assert(body.contains("\"detail\":\"Malformed request body\""), s"Missing parse detail: $body")
    assert(body.contains("\"in\":\"body\""), s"Missing body tag: $body")
    assert(body.contains("\"stage\":\"parse\""), s"Missing parse stage: $body")
    assert(!body.contains("\"in\":\"path\""), s"Parse-only body must not carry path entries: $body")
  }

  test("single-group decode failure keeps 400 and tags the decode entry") {
    val handler: (Path[Int], Json[CreateCommand]) => Eru[Nothing, Ok[String]] =
      (id: Path[Int], cmd: Json[CreateCommand]) => Eru.succeed(Ok(s"$id:${cmd.name}"))

    val router = Router.builder.post("/items/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/items/7",
        body = Body.text("not json", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    val body = bodyText(response)
    assert(body.contains("\"detail\":\"Invalid request body structure\""), s"Missing decode detail: $body")
    assert(body.contains("\"in\":\"body\""), s"Missing body tag: $body")
    assert(body.contains("\"stage\":\"decode\""), s"Missing decode stage: $body")
    assert(!body.contains("\"in\":\"path\""), s"Decode-only body must not carry path entries: $body")
  }

  test("single-group validation failure keeps 422 and tags validation entries") {
    val handler: (Path[Int], Json[ValidatedCommand]) => Eru[Nothing, Ok[String]] =
      (id: Path[Int], cmd: Json[ValidatedCommand]) => Eru.succeed(Ok(s"$id:${cmd.name}:${cmd.count}"))

    val router = Router.builder.post("/commands/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/commands/7",
        body = Body.text("""{"name":"","count":-1}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode(422).unsafeRunSync())
    val body = bodyText(response)
    assert(body.contains("\"title\":\"Unprocessable Entity\""), s"Missing 422 title: $body")
    assert(body.contains("\"detail\":\"2 validation error(s)\""), s"Missing validation detail: $body")
    assert(body.contains("\"in\":\"body\""), s"Missing body tag: $body")
    assert(body.contains("\"stage\":\"validation\""), s"Missing validation stage: $body")
    assert(body.contains("\"path\":\"name\""), s"Missing name path: $body")
    assert(body.contains("\"path\":\"count\""), s"Missing count path: $body")
    assert(!body.contains("\"in\":\"path\""), s"Validation-only body must not carry path entries: $body")
  }

  test("body-missing-only control keeps 400 detail and emits a body_missing entry") {
    val handler: (Path[Int], Json[CreateCommand]) => Eru[Nothing, Ok[String]] =
      (id: Path[Int], cmd: Json[CreateCommand]) => Eru.succeed(Ok(s"$id:${cmd.name}"))

    val router = Router.builder.post("/items/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, requestWith(Method.POST, "/items/7"))

    assertEquals(response.status, StatusCode.BadRequest)
    val body = bodyText(response)
    assert(body.contains("\"title\":\"Bad Request\""), s"Missing title: $body")
    assert(body.contains("\"detail\":\"Request body is required\""), s"Missing body-missing detail: $body")
    assert(body.contains("\"in\":\"body\""), s"Missing body tag: $body")
    assert(body.contains("\"stage\":\"body_missing\""), s"Missing body_missing stage: $body")
  }

  test("unsupported-media-type-only control keeps 415 detail and emits an unsupported_media_type entry") {
    val handler: (Path[Int], Json[CreateCommand]) => Eru[Nothing, Ok[String]] =
      (id: Path[Int], cmd: Json[CreateCommand]) => Eru.succeed(Ok(s"$id:${cmd.name}"))

    val router = Router.builder.post("/items/:id", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/items/7",
        body = Body.text("""{"name":"test"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "text/plain")
      )
    )

    assertEquals(response.status, StatusCode.UnsupportedMediaType)
    val body = bodyText(response)
    assert(body.contains("\"title\":\"Unsupported Media Type\""), s"Missing 415 title: $body")
    assert(body.contains("Expected one of"), s"Missing expected media types: $body")
    assert(body.contains("\"in\":\"body\""), s"Missing body tag: $body")
    assert(body.contains("\"stage\":\"unsupported_media_type\""), s"Missing stage: $body")
  }

  // --- Direct RequestError and ProblemDetails contract ---

  test("RequestError.combine collapses single groups and flattens nested composites") {
    val pathError = ExtractionError(ExtractionSource.Path, "id", "bad id")
    val queryError = ExtractionError(ExtractionSource.Query, "page", "bad page")
    val decode = RequestError.DecodeFailed(List("bad body"))

    val extractionOnly = RequestError.ExtractionFailed(Vector(pathError))
    assertEquals(RequestError.combine(Vector(extractionOnly)), extractionOnly)
    assertEquals(RequestError.combine(Vector(decode)), decode)
    assertEquals(
      RequestError.combine(
        Vector(
          RequestError.Composite(Vector(pathError), Vector(decode)),
          RequestError.ExtractionFailed(Vector(queryError))
        )
      ),
      RequestError.Composite(Vector(pathError, queryError), Vector(decode))
    )
    assertEquals(
      RequestError.combine(Vector(decode, RequestError.ParseFailed(List("bad xml")))),
      RequestError.Composite(Vector.empty, Vector(decode, RequestError.ParseFailed(List("bad xml"))))
    )
  }

  test("Composite rendering orders extraction entries before validation entries and keeps both") {
    val error = RequestError.Composite(
      Vector(ExtractionError(ExtractionSource.Path, "id", "Invalid int", Some("int"), Some("abc"))),
      Vector(
        RequestError.ValidationFailed(
          Vector(
            FieldError("name", "must not be empty", Some("E1")),
            FieldError("count", "must be positive", None)
          )
        )
      )
    )

    val (status, body) = renderText(error)
    assertEquals(status, StatusCode.BadRequest)
    assert(body.contains("\"title\":\"Bad Request\""), s"Missing title: $body")
    assert(body.contains("\"detail\":\"3 error(s)\""), s"Missing combined detail: $body")
    assert(body.contains("\"in\":\"path\""), s"Missing path entry: $body")
    assert(body.contains("\"field\":\"id\""), s"Missing field: $body")
    assert(body.contains("\"expected\":\"int\""), s"Missing expected: $body")
    assert(body.contains("\"actual\":\"abc\""), s"Missing actual: $body")
    assert(body.contains("\"stage\":\"validation\""), s"Missing validation stage: $body")
    assert(body.contains("\"path\":\"name\""), s"Missing name path: $body")
    assert(body.contains("\"code\":\"E1\""), s"Missing validation code: $body")
    assert(body.contains("\"path\":\"count\""), s"Missing count path: $body")
    assertBefore(body, "\"in\":\"path\"", "\"path\":\"name\"")
    assertBefore(body, "\"path\":\"name\"", "\"path\":\"count\"")
  }

  test("Composite with multiple validation body errors answers 422 with an explicit total detail") {
    val error = RequestError.Composite(
      Vector.empty,
      Vector(
        RequestError.ValidationFailed(Vector(FieldError("name", "must not be empty", None))),
        RequestError.ValidationFailed(Vector(FieldError("count", "must be positive", None)))
      )
    )

    val (status, body) = renderText(error)
    assertEquals(status, StatusCode(422).unsafeRunSync())
    assert(body.contains("\"title\":\"Unprocessable Entity\""), s"Missing 422 title: $body")
    assert(body.contains("\"detail\":\"2 error(s)\""), s"Missing total detail: $body")
    assert(body.contains("\"stage\":\"validation\""), s"Missing validation stage: $body")
  }

  test("single-group ProblemDetails rendering keeps detail phrases and tagged body entries") {
    val (parseStatus, parseBody) = renderText(RequestError.ParseFailed(List("boom")))
    assertEquals(parseStatus, StatusCode.BadRequest)
    assert(parseBody.contains("\"detail\":\"Malformed request body\""), s"Parse detail: $parseBody")
    assert(parseBody.contains("\"in\":\"body\""), s"Parse body tag: $parseBody")
    assert(parseBody.contains("\"stage\":\"parse\""), s"Parse stage: $parseBody")
    assert(parseBody.contains("\"detail\":\"boom\""), s"Parse entry detail: $parseBody")

    val (decodeStatus, decodeBody) = renderText(RequestError.DecodeFailed(List("bad")))
    assertEquals(decodeStatus, StatusCode.BadRequest)
    assert(decodeBody.contains("\"detail\":\"Invalid request body structure\""), s"Decode detail: $decodeBody")
    assert(decodeBody.contains("\"stage\":\"decode\""), s"Decode stage: $decodeBody")
    assert(decodeBody.contains("\"detail\":\"bad\""), s"Decode entry detail: $decodeBody")

    val (validationStatus, validationBody) = renderText(
      RequestError.ValidationFailed(Vector(FieldError("email", "must not be empty", Some("E2"))))
    )
    assertEquals(validationStatus, StatusCode(422).unsafeRunSync())
    assert(validationBody.contains("\"detail\":\"1 validation error(s)\""), s"Validation detail: $validationBody")
    assert(validationBody.contains("\"in\":\"body\""), s"Validation body tag: $validationBody")
    assert(validationBody.contains("\"stage\":\"validation\""), s"Validation stage: $validationBody")
    assert(validationBody.contains("\"path\":\"email\""), s"Validation path: $validationBody")
    assert(validationBody.contains("\"code\":\"E2\""), s"Validation code: $validationBody")

    val (missingStatus, missingBody) = renderText(RequestError.BodyMissing)
    assertEquals(missingStatus, StatusCode.BadRequest)
    assert(missingBody.contains("\"detail\":\"Request body is required\""), s"BodyMissing detail: $missingBody")
    assert(missingBody.contains("\"stage\":\"body_missing\""), s"BodyMissing stage: $missingBody")

    val expected = List(MediaType.applicationJson)
    val (mediaStatus, mediaBody) = renderText(RequestError.UnsupportedMediaType(expected, None))
    assertEquals(mediaStatus, StatusCode.UnsupportedMediaType)
    assert(mediaBody.contains("Content-Type header missing"), s"UnsupportedMediaType detail: $mediaBody")
    assert(mediaBody.contains("\"stage\":\"unsupported_media_type\""), s"UnsupportedMediaType stage: $mediaBody")

    val (extractionStatus, extractionBody) = renderText(
      RequestError.ExtractionFailed(Vector(ExtractionError(ExtractionSource.Header, "Authorization", "missing")))
    )
    assertEquals(extractionStatus, StatusCode.BadRequest)
    assert(extractionBody.contains("\"detail\":\"1 extraction error(s)\""), s"Extraction detail: $extractionBody")
    assert(extractionBody.contains("\"in\":\"header\""), s"Extraction source: $extractionBody")
    assert(extractionBody.contains("\"field\":\"Authorization\""), s"Extraction field: $extractionBody")

    val notAcceptableResponse = ProblemDetails.render(
      RequestError.NotAcceptable(List(MediaType.applicationJson), "text/csv")
    )
    assertEquals(notAcceptableResponse.status, StatusCode.NotAcceptable)
    val notAcceptableBody = bodyText(notAcceptableResponse)
    assert(notAcceptableBody.contains("\"title\":\"Not Acceptable\""), s"406 title: $notAcceptableBody")
    assert(!notAcceptableBody.contains("\"errors\""), s"406 stays a simple problem response: $notAcceptableBody")
  }

  test("ProblemDetails responses set Content-Type application/problem+json for every status and domain fallback") {
    val errors: List[RequestError] = List(
      RequestError.ExtractionFailed(Vector(ExtractionError(ExtractionSource.Path, "id", "bad id"))),
      RequestError.ParseFailed(List("bad xml")),
      RequestError.DecodeFailed(List("bad body")),
      RequestError.BodyMissing,
      RequestError.UnsupportedMediaType(List(MediaType.applicationJson), None),
      RequestError.NotAcceptable(List(MediaType.applicationJson), "text/csv"),
      RequestError.ValidationFailed(Vector(FieldError("name", "must not be empty", None))),
      RequestError.Composite(
        Vector(ExtractionError(ExtractionSource.Path, "id", "bad id")),
        Vector(RequestError.ValidationFailed(Vector(FieldError("name", "must not be empty", None))))
      )
    )

    errors.foreach { error =>
      val response = ProblemDetails.render(error)
      assertEquals(
        response.headers.getFirst("Content-Type").map(_.value),
        Some("application/problem+json"),
        s"Status ${response.status.value}"
      )
      assertEquals(response.body.mediaType.map(_.value), Some("application/problem+json"))
    }

    val fallback = ProblemDetails.renderDomainFallback(new RuntimeException("boom")).unsafeRunSync()
    assertEquals(fallback.status, StatusCode.InternalServerError)
    assertEquals(fallback.headers.getFirst("Content-Type").map(_.value), Some("application/problem+json"))
  }

  test("production sanitizer recurses into Composite extraction and body errors") {
    val error = RequestError.Composite(
      Vector(ExtractionError(ExtractionSource.Path, "id", "raw parser detail", Some("int"), Some("abc"))),
      Vector(
        RequestError.ParseFailed(List("raw parse detail")),
        RequestError.DecodeFailed(List("raw decode detail")),
        RequestError.ValidationFailed(Vector(FieldError("name", "must not be empty", Some("E1")))),
        RequestError.UnsupportedMediaType(List(MediaType.applicationJson), None)
      )
    )

    val sanitized = ErrorSanitizer.production.sanitize(error)
    assertEquals(
      sanitized,
      RequestError.Composite(
        Vector(ExtractionError(ExtractionSource.Path, "id", "Invalid path parameter", None, None)),
        Vector(
          RequestError.ParseFailed(List("Malformed request body")),
          RequestError.DecodeFailed(List("Invalid request body structure")),
          RequestError.ValidationFailed(Vector(FieldError("name", "must not be empty", None))),
          RequestError.UnsupportedMediaType(List(MediaType.applicationJson), None)
        )
      )
    )
  }

  test("explicit development sanitizer leaves Composite details unchanged") {
    val error = RequestError.Composite(
      Vector(ExtractionError(ExtractionSource.Query, "page", "raw query detail")),
      Vector(RequestError.ParseFailed(List("raw parse detail")))
    )
    val sanitized = ErrorSanitizer.development.sanitize(error)
    assertEquals(sanitized, error)
  }
}
