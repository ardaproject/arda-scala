package org.ardaproject.melian.router

import munit.FunSuite

import java.util.UUID

import org.ardaproject.eru.http.*
import org.ardaproject.eru.{Eru, Result as EruResult}
import org.ardaproject.melian.*
import org.ardaproject.melian.extraction.FromHeader
import org.ardaproject.melian.extraction.FromHeader.{Accept, BearerToken}
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.{Decoder, Encoder, JsonDecoders, XmlDecoders, YamlDecoders}
import org.ardaproject.valar.ValidationErrors.ValidationError
import org.ardaproject.valar.{ValidationResult, Validator}

/** Error sanitization defaults, production coverage, credential safety, development opt-in, and
  * Composite recursion (audit v2 M11).
  */
class ErrorSanitizationSpec extends FunSuite {

  import JsonDecoders.given
  import XmlDecoders.given
  import YamlDecoders.given

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  given Validator[String] with {
    def validate(a: String): ValidationResult[String] = ValidationResult.Valid(a)
  }

  case class ValidatedPayload(name: String)

  given Decoder[JsonValue, ValidatedPayload] with {
    def decode(
      value: JsonValue
    ): org.ardaproject.sarati.Result[org.ardaproject.sarati.DecodeError, ValidatedPayload] =
      value match {
        case JsonValue.Object(fields) =>
          fields.get("name") match {
            case Some(JsonValue.Str(n)) =>
              org.ardaproject.sarati.Result.Success(ValidatedPayload(n), 0)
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

  given Validator[ValidatedPayload] with {
    def validate(a: ValidatedPayload): ValidationResult[ValidatedPayload] =
      if a.name == "bad" then
        ValidationResult.Invalid(
          Vector(
            ValidationError(
              message = "name is not allowed",
              fieldPath = List("name"),
              code = Some("E42")
            )
          )
        )
      else ValidationResult.Valid(a)
  }

  enum Status {
    case Active, Inactive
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

  private def requestWithQuery(
    method: Method,
    pathAndQuery: String,
    headerPairs: List[(String, String)]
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

  private def assertProblemJson(response: Response[Body]): Unit = {
    assertEquals(
      response.body.mediaType.map(_.value),
      Some("application/problem+json"),
      s"Expected application/problem+json, got: ${response.body.mediaType}"
    )
  }

  private def renderText(error: RequestError): (StatusCode, String) = {
    val response = ProblemDetails.render(error)
    (response.status, bodyText(response))
  }

  // --- Default production behavior through routers ---

  test("default router hides raw credential and extraction details") {
    val handler: (Path[UUID], Query["page", Int], Query["status", Status], Header[BearerToken]) => Eru[
      Nothing,
      Ok[String]
    ] =
      (id: Path[UUID], page: Query["page", Int], status: Query["status", Status], auth: Header[BearerToken]) => {
        val _ = (id, page, status, auth)
        Eru.succeed(Ok("unreachable"))
      }

    val router = Router.builder.get("/things/:id", handler).build.getOrElse(fail("build failed"))
    val secret = "Basic super-secret-credential-value"
    val response = run(
      router.toHandler,
      requestWithQuery(
        Method.GET,
        "/things/not-a-uuid?page=abc&status=active",
        headerPairs = List("Authorization" -> secret)
      )
    )

    assertEquals(response.status, StatusCode.BadRequest)
    assertProblemJson(response)
    val body = bodyText(response)
    assert(body.contains("\"detail\":\"4 extraction error(s)\""), s"Missing extraction count: $body")
    assert(body.contains("\"in\":\"path\""), s"Missing path source: $body")
    assert(body.contains("\"field\":\"id\""), s"Missing path field: $body")
    assert(body.contains("\"detail\":\"Invalid path parameter\""), s"Missing generic path message: $body")
    assert(body.contains("\"in\":\"query\""), s"Missing query source: $body")
    assert(body.contains("\"field\":\"page\""), s"Missing query field: $body")
    assert(body.contains("\"field\":\"status\""), s"Missing enum query field: $body")
    assert(body.contains("\"detail\":\"Invalid query parameter\""), s"Missing generic query message: $body")
    assert(body.contains("\"in\":\"header\""), s"Missing header source: $body")
    assert(body.contains("\"field\":\"Authorization\""), s"Missing header field: $body")
    assert(body.contains("\"detail\":\"Invalid header value\""), s"Missing generic header message: $body")
    assert(!body.contains(secret), s"Raw Authorization leaked: $body")
    assert(!body.contains(secret.take(20)), s"Authorization prefix leaked: $body")
    assert(!body.contains("not-a-uuid"), s"Raw path value leaked: $body")
    assert(!body.contains("abc"), s"Raw query value leaked: $body")
    assert(!body.contains("\"actual\""), s"actual field leaked: $body")
    assert(!body.contains("\"expected\""), s"expected field leaked: $body")
    assert(!body.contains("invalid UUID format"), s"Detailed UUID message leaked: $body")
    assert(!body.contains("invalid integer"), s"Detailed integer message leaked: $body")
    assert(!body.contains("invalid enum value"), s"Detailed enum message leaked: $body")
    assert(!body.contains("expected Bearer token"), s"Bearer hint leaked: $body")
  }

  test("default router hides body parser and decoder details") {
    val jsonHandler: Json[ValidatedPayload] => Eru[Nothing, Ok[String]] =
      (p: Json[ValidatedPayload]) => Eru.succeed(Ok(p.name))

    val jsonRouter = Router.builder.post("/payload", jsonHandler).build.getOrElse(fail("build failed"))
    val decodeResponse = run(
      jsonRouter.toHandler,
      requestWith(
        Method.POST,
        "/payload",
        body = Body.text("not json", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(decodeResponse.status, StatusCode.BadRequest)
    assertProblemJson(decodeResponse)
    val decodeBody = bodyText(decodeResponse)
    assert(decodeBody.contains("\"stage\":\"decode\""), s"Missing decode stage: $decodeBody")
    assert(
      decodeBody.contains("\"detail\":\"Invalid request body structure\""),
      s"Missing generic decode detail: $decodeBody"
    )
    assert(!decodeBody.contains("JSON parse failed"), s"Parser detail leaked: $decodeBody")

    val codedHandler: Strict[Coded[String]] => Eru[Nothing, Ok[String]] =
      (s: Strict[Coded[String]]) => Eru.succeed(Ok(s))

    val codedRouter = Router.builder.post("/coded", codedHandler).build.getOrElse(fail("build failed"))
    val parseResponse = run(
      codedRouter.toHandler,
      requestWith(
        Method.POST,
        "/coded",
        body = Body.text("<root", MediaType.applicationXml),
        headerPairs = List("Content-Type" -> "application/xml")
      )
    )

    assertEquals(parseResponse.status, StatusCode.BadRequest)
    assertProblemJson(parseResponse)
    val parseBody = bodyText(parseResponse)
    assert(parseBody.contains("\"stage\":\"parse\""), s"Missing parse stage: $parseBody")
    assert(
      parseBody.contains("\"detail\":\"Malformed request body\""),
      s"Missing generic parse detail: $parseBody"
    )
  }

  test("default router strips validation code while preserving path and message") {
    val handler: Json[ValidatedPayload] => Eru[Nothing, Ok[String]] =
      (p: Json[ValidatedPayload]) => Eru.succeed(Ok(p.name))

    val router = Router.builder.post("/payload", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/payload",
        body = Body.text("""{"name":"bad"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )

    assertEquals(response.status, StatusCode(422).unsafeRunSync())
    assertProblemJson(response)
    val body = bodyText(response)
    assert(body.contains("\"stage\":\"validation\""), s"Missing validation stage: $body")
    assert(body.contains("\"path\":\"name\""), s"Missing validation path: $body")
    assert(body.contains("\"detail\":\"name is not allowed\""), s"Missing validation message: $body")
    assert(!body.contains("\"code\""), s"Validation code leaked: $body")
    assert(!body.contains("E42"), s"Validation code value leaked: $body")
  }

  test("default router redacts client media type and Accept header") {
    val bodyHandler: Json[ValidatedPayload] => Eru[Nothing, Ok[String]] =
      (p: Json[ValidatedPayload]) => Eru.succeed(Ok(p.name))

    val bodyRouter = Router.builder.post("/payload", bodyHandler).build.getOrElse(fail("build failed"))
    val unsupported = run(
      bodyRouter.toHandler,
      requestWith(
        Method.POST,
        "/payload",
        body = Body.text("""{"name":"ok"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/x-secret")
      )
    )

    assertEquals(unsupported.status, StatusCode.UnsupportedMediaType)
    assertProblemJson(unsupported)
    val unsupportedBody = bodyText(unsupported)
    assert(unsupportedBody.contains("\"stage\":\"unsupported_media_type\""), s"Missing stage: $unsupportedBody")
    assert(unsupportedBody.contains("Expected one of"), s"Missing expected list: $unsupportedBody")
    assert(unsupportedBody.contains("application/json"), s"Missing server expected type: $unsupportedBody")
    assert(unsupportedBody.contains("unknown/unknown"), s"Missing redacted marker: $unsupportedBody")
    assert(!unsupportedBody.contains("application/x-secret"), s"Client media type leaked: $unsupportedBody")

    val acceptHandler: Header[Accept] => Eru[Nothing, Ok[String]] =
      (accept: Header[Accept]) => {
        val _ = accept
        Eru.succeed(Ok("ok"))
      }

    val acceptRouter = Router.builder.get("/negotiate", acceptHandler).build.getOrElse(fail("build failed"))
    val notAcceptable = run(
      acceptRouter.toHandler,
      requestWith(Method.GET, "/negotiate", headerPairs = List("Accept" -> "application/x-secret"))
    )

    assertEquals(notAcceptable.status, StatusCode.NotAcceptable)
    assertProblemJson(notAcceptable)
    val notAcceptableBody = bodyText(notAcceptable)
    assert(notAcceptableBody.contains("Not Acceptable"), s"Missing 406 title: $notAcceptableBody")
    assert(notAcceptableBody.contains("[redacted]"), s"Missing redacted Accept marker: $notAcceptableBody")
    assert(notAcceptableBody.contains("application/json"), s"Missing supported list: $notAcceptableBody")
    assert(!notAcceptableBody.contains("application/x-secret"), s"Raw Accept header leaked: $notAcceptableBody")
  }

  test("default router sanitizes Composite extraction and body errors recursively") {
    val handler: (Path[UUID], Json[ValidatedPayload]) => Eru[Nothing, Ok[String]] =
      (id: Path[UUID], cmd: Json[ValidatedPayload]) => {
        val _ = id
        Eru.succeed(Ok(cmd.name))
      }

    val router = Router.builder.post("/things/:id", handler).build.getOrElse(fail("build failed"))

    val validationComposite = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/things/not-a-uuid",
        body = Body.text("""{"name":"bad"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(validationComposite.status, StatusCode.BadRequest)
    assertProblemJson(validationComposite)
    val validationBody = bodyText(validationComposite)
    assert(validationBody.contains("\"detail\":\"2 error(s)\""), s"Missing combined error count: $validationBody")
    assert(validationBody.contains("\"in\":\"path\""), s"Missing path entry: $validationBody")
    assert(
      validationBody.contains("\"detail\":\"Invalid path parameter\""),
      s"Missing generic path detail: $validationBody"
    )
    assert(validationBody.contains("\"stage\":\"validation\""), s"Missing validation entry: $validationBody")
    assert(validationBody.contains("\"path\":\"name\""), s"Missing validation path: $validationBody")
    assert(
      validationBody.contains("\"detail\":\"name is not allowed\""),
      s"Missing validation message: $validationBody"
    )
    assert(!validationBody.contains("not-a-uuid"), s"Raw path value leaked: $validationBody")
    assert(!validationBody.contains("E42"), s"Validation code leaked: $validationBody")
    assert(!validationBody.contains("\"code\""), s"Validation code field leaked: $validationBody")
    assert(!validationBody.contains("\"actual\""), s"actual field leaked: $validationBody")
    assert(!validationBody.contains("\"expected\""), s"expected field leaked: $validationBody")

    val mediaComposite = run(
      router.toHandler,
      requestWith(
        Method.POST,
        "/things/not-a-uuid",
        body = Body.text("""{"name":"ok"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/x-secret")
      )
    )
    assertEquals(mediaComposite.status, StatusCode.BadRequest)
    assertProblemJson(mediaComposite)
    val mediaBody = bodyText(mediaComposite)
    assert(mediaBody.contains("\"in\":\"path\""), s"Missing path entry: $mediaBody")
    assert(mediaBody.contains("\"stage\":\"unsupported_media_type\""), s"Missing media entry: $mediaBody")
    assert(mediaBody.contains("unknown/unknown"), s"Missing redacted media marker: $mediaBody")
    assert(mediaBody.contains("Expected one of"), s"Missing expected list: $mediaBody")
    assert(!mediaBody.contains("application/x-secret"), s"Client media type leaked: $mediaBody")
    assert(!mediaBody.contains("not-a-uuid"), s"Raw path value leaked: $mediaBody")
  }

  // --- Direct sanitizer coverage and rendering ---

  test("production sanitizer covers every RequestError variant") {
    val expectedMedia = List(MediaType.applicationJson)
    val supportedMedia = List(MediaType.applicationJson)
    val secretMedia = MediaType("application", "x-secret")
    val rawPath = ExtractionError(ExtractionSource.Path, "id", "invalid UUID format", Some("UUID"), Some("abc"))
    val rawQuery = ExtractionError(ExtractionSource.Query, "page", "invalid integer", Some("integer"), Some("abc"))
    val rawHeader =
      ExtractionError(
        ExtractionSource.Header,
        "Authorization",
        "expected Bearer token",
        Some("Bearer <token>"),
        Some("Basic x")
      )

    val sanitizedExtraction = ErrorSanitizer.production.sanitize(
      RequestError.ExtractionFailed(Vector(rawPath, rawQuery, rawHeader))
    )
    assertEquals(
      sanitizedExtraction,
      RequestError.ExtractionFailed(
        Vector(
          ExtractionError(ExtractionSource.Path, "id", "Invalid path parameter", None, None),
          ExtractionError(ExtractionSource.Query, "page", "Invalid query parameter", None, None),
          ExtractionError(ExtractionSource.Header, "Authorization", "Invalid header value", None, None)
        )
      )
    )

    assertEquals(
      ErrorSanitizer.production.sanitize(RequestError.ParseFailed(List("raw parse detail"))),
      RequestError.ParseFailed(List("Malformed request body"))
    )
    assertEquals(
      ErrorSanitizer.production.sanitize(RequestError.DecodeFailed(List("raw decode detail"))),
      RequestError.DecodeFailed(List("Invalid request body structure"))
    )
    assertEquals(
      ErrorSanitizer.production.sanitize(
        RequestError.ValidationFailed(Vector(FieldError("email", "must not be empty", Some("E2"))))
      ),
      RequestError.ValidationFailed(Vector(FieldError("email", "must not be empty", None)))
    )
    assertEquals(ErrorSanitizer.production.sanitize(RequestError.BodyMissing), RequestError.BodyMissing)
    assertEquals(
      ErrorSanitizer.production.sanitize(RequestError.UnsupportedMediaType(expectedMedia, None)),
      RequestError.UnsupportedMediaType(expectedMedia, None)
    )
    assertEquals(
      ErrorSanitizer.production.sanitize(RequestError.UnsupportedMediaType(expectedMedia, Some(secretMedia))),
      RequestError.UnsupportedMediaType(expectedMedia, Some(MediaType("unknown", "unknown")))
    )
    assertEquals(
      ErrorSanitizer.production.sanitize(RequestError.NotAcceptable(supportedMedia, "application/x-secret")),
      RequestError.NotAcceptable(supportedMedia, "[redacted]")
    )

    val composite = RequestError.Composite(
      Vector(rawPath, rawQuery, rawHeader),
      Vector(
        RequestError.ParseFailed(List("raw parse detail")),
        RequestError.DecodeFailed(List("raw decode detail")),
        RequestError.ValidationFailed(Vector(FieldError("email", "bad email", Some("E2")))),
        RequestError.BodyMissing,
        RequestError.UnsupportedMediaType(expectedMedia, Some(secretMedia)),
        RequestError.UnsupportedMediaType(expectedMedia, None),
        RequestError.NotAcceptable(supportedMedia, "application/x-secret")
      )
    )
    val sanitizedComposite = ErrorSanitizer.production.sanitize(composite)
    assertEquals(
      sanitizedComposite,
      RequestError.Composite(
        Vector(
          ExtractionError(ExtractionSource.Path, "id", "Invalid path parameter", None, None),
          ExtractionError(ExtractionSource.Query, "page", "Invalid query parameter", None, None),
          ExtractionError(ExtractionSource.Header, "Authorization", "Invalid header value", None, None)
        ),
        Vector(
          RequestError.ParseFailed(List("Malformed request body")),
          RequestError.DecodeFailed(List("Invalid request body structure")),
          RequestError.ValidationFailed(Vector(FieldError("email", "bad email", None))),
          RequestError.BodyMissing,
          RequestError.UnsupportedMediaType(expectedMedia, Some(MediaType("unknown", "unknown"))),
          RequestError.UnsupportedMediaType(expectedMedia, None),
          RequestError.NotAcceptable(supportedMedia, "[redacted]")
        )
      )
    )

    val validationOnly = RequestError.Composite(
      Vector.empty,
      Vector(RequestError.ValidationFailed(Vector(FieldError("email", "bad email", Some("E2")))))
    )
    val sanitizedValidationOnly = ErrorSanitizer.production.sanitize(validationOnly)
    assertEquals(
      sanitizedValidationOnly,
      RequestError.Composite(
        Vector.empty,
        Vector(RequestError.ValidationFailed(Vector(FieldError("email", "bad email", None))))
      )
    )

    val (extractionStatus, extractionBody) = renderText(sanitizedExtraction)
    assertEquals(extractionStatus, StatusCode.BadRequest)
    assert(extractionBody.contains("\"detail\":\"Invalid path parameter\""), s"Path detail: $extractionBody")
    assert(extractionBody.contains("\"detail\":\"Invalid query parameter\""), s"Query detail: $extractionBody")
    assert(extractionBody.contains("\"detail\":\"Invalid header value\""), s"Header detail: $extractionBody")
    assert(!extractionBody.contains("\"actual\""), s"actual field in render: $extractionBody")
    assert(!extractionBody.contains("\"expected\""), s"expected field in render: $extractionBody")

    val (parseStatus, parseBody) = renderText(ErrorSanitizer.production.sanitize(RequestError.ParseFailed(List("raw"))))
    assertEquals(parseStatus, StatusCode.BadRequest)
    assert(parseBody.contains("Malformed request body"), s"Parse detail: $parseBody")
    assert(!parseBody.contains("raw"), s"Raw parse detail leaked: $parseBody")

    val (decodeStatus, decodeBody) =
      renderText(ErrorSanitizer.production.sanitize(RequestError.DecodeFailed(List("raw"))))
    assertEquals(decodeStatus, StatusCode.BadRequest)
    assert(decodeBody.contains("Invalid request body structure"), s"Decode detail: $decodeBody")
    assert(!decodeBody.contains("raw"), s"Raw decode detail leaked: $decodeBody")

    val (validationStatus, validationBody) = renderText(
      ErrorSanitizer.production.sanitize(
        RequestError.ValidationFailed(Vector(FieldError("email", "must not be empty", Some("E2"))))
      )
    )
    assertEquals(validationStatus, StatusCode(422).unsafeRunSync())
    assert(validationBody.contains("\"path\":\"email\""), s"Validation path: $validationBody")
    assert(validationBody.contains("\"detail\":\"must not be empty\""), s"Validation detail: $validationBody")
    assert(!validationBody.contains("\"code\""), s"Validation code leaked: $validationBody")

    val (missingStatus, missingBody) = renderText(ErrorSanitizer.production.sanitize(RequestError.BodyMissing))
    assertEquals(missingStatus, StatusCode.BadRequest)
    assert(missingBody.contains("Request body is required"), s"BodyMissing detail: $missingBody")

    val (mediaStatus, mediaBody) = renderText(
      ErrorSanitizer.production.sanitize(RequestError.UnsupportedMediaType(expectedMedia, Some(secretMedia)))
    )
    assertEquals(mediaStatus, StatusCode.UnsupportedMediaType)
    assert(mediaBody.contains("Expected one of"), s"Expected list: $mediaBody")
    assert(mediaBody.contains("unknown/unknown"), s"Redacted marker: $mediaBody")
    assert(!mediaBody.contains("application/x-secret"), s"Client media type leaked: $mediaBody")

    val (missingMediaStatus, missingMediaBody) = renderText(
      ErrorSanitizer.production.sanitize(RequestError.UnsupportedMediaType(expectedMedia, None))
    )
    assertEquals(missingMediaStatus, StatusCode.UnsupportedMediaType)
    assert(missingMediaBody.contains("Content-Type header missing"), s"Missing media detail: $missingMediaBody")

    val (acceptStatus, acceptBody) = renderText(
      ErrorSanitizer.production.sanitize(RequestError.NotAcceptable(supportedMedia, "application/x-secret"))
    )
    assertEquals(acceptStatus, StatusCode.NotAcceptable)
    assert(acceptBody.contains("[redacted]"), s"Redacted Accept marker: $acceptBody")
    assert(acceptBody.contains("application/json"), s"Supported list: $acceptBody")
    assert(!acceptBody.contains("application/x-secret"), s"Raw Accept header leaked: $acceptBody")

    val (compositeStatus, compositeBody) = renderText(sanitizedComposite)
    assertEquals(compositeStatus, StatusCode.BadRequest)
    assert(compositeBody.contains("Invalid path parameter"), s"Composite path detail: $compositeBody")
    assert(compositeBody.contains("Malformed request body"), s"Composite parse detail: $compositeBody")
    assert(compositeBody.contains("Invalid request body structure"), s"Composite decode detail: $compositeBody")
    assert(compositeBody.contains("unknown/unknown"), s"Composite media marker: $compositeBody")
    assert(compositeBody.contains("[redacted]"), s"Composite Accept marker: $compositeBody")
    assert(!compositeBody.contains("raw parse detail"), s"Composite raw parse leaked: $compositeBody")
    assert(!compositeBody.contains("raw decode detail"), s"Composite raw decode leaked: $compositeBody")
    assert(!compositeBody.contains("application/x-secret"), s"Composite secret media leaked: $compositeBody")
    assert(!compositeBody.contains("E2"), s"Composite validation code leaked: $compositeBody")

    val (validationOnlyStatus, validationOnlyBody) = renderText(sanitizedValidationOnly)
    assertEquals(validationOnlyStatus, StatusCode(422).unsafeRunSync())
    assert(validationOnlyBody.contains("\"path\":\"email\""), s"Validation-only path: $validationOnlyBody")
    assert(!validationOnlyBody.contains("E2"), s"Validation-only code leaked: $validationOnlyBody")
  }

  // --- Credential reflection ---

  test("BearerToken extraction never reflects credentials in default or development mode") {
    val secret = "Basic super-secret-credential-value"
    val prefix20 = secret.take(20)
    val handler: Header[BearerToken] => Eru[Nothing, Ok[String]] =
      (auth: Header[BearerToken]) => Eru.succeed(Ok(auth.token))

    val builder = Router.builder.get("/auth", handler)
    val productionRouter = builder.build.getOrElse(fail("build failed"))
    val developmentRouter = builder.build(using ErrorSanitizer.development).getOrElse(fail("build failed"))

    val defaultResponse = run(
      productionRouter.toHandler,
      requestWith(Method.GET, "/auth", headerPairs = List("Authorization" -> secret))
    )
    assertEquals(defaultResponse.status, StatusCode.BadRequest)
    assertProblemJson(defaultResponse)
    val defaultBody = bodyText(defaultResponse)
    assert(defaultBody.contains("\"field\":\"Authorization\""), s"Missing field: $defaultBody")
    assert(defaultBody.contains("\"detail\":\"Invalid header value\""), s"Missing generic message: $defaultBody")
    assert(!defaultBody.contains(secret), s"Raw credential leaked: $defaultBody")
    assert(!defaultBody.contains(prefix20), s"Credential prefix leaked: $defaultBody")
    assert(!defaultBody.contains("\"actual\""), s"actual field leaked: $defaultBody")
    assert(!defaultBody.contains("\"expected\""), s"expected field leaked: $defaultBody")

    val developmentResponse = run(
      developmentRouter.toHandler,
      requestWith(Method.GET, "/auth", headerPairs = List("Authorization" -> secret))
    )
    assertEquals(developmentResponse.status, StatusCode.BadRequest)
    assertProblemJson(developmentResponse)
    val developmentBody = bodyText(developmentResponse)
    assert(developmentBody.contains("\"field\":\"Authorization\""), s"Missing field: $developmentBody")
    assert(developmentBody.contains("\"detail\":\"expected Bearer token\""), s"Missing hint: $developmentBody")
    assert(developmentBody.contains("\"expected\":\"Bearer <token>\""), s"Missing format hint: $developmentBody")
    assert(!developmentBody.contains(secret), s"Raw credential leaked: $developmentBody")
    assert(!developmentBody.contains(prefix20), s"Credential prefix leaked: $developmentBody")
    assert(!developmentBody.contains("\"actual\""), s"actual field leaked: $developmentBody")

    val validDefault = run(
      productionRouter.toHandler,
      requestWith(Method.GET, "/auth", headerPairs = List("Authorization" -> "Bearer good-token"))
    )
    assertEquals(validDefault.status, StatusCode.Ok)
    assert(bodyText(validDefault).contains("good-token"), s"Valid token failed: ${bodyText(validDefault)}")

    val validDevelopment = run(
      developmentRouter.toHandler,
      requestWith(Method.GET, "/auth", headerPairs = List("Authorization" -> "Bearer good-token"))
    )
    assertEquals(validDevelopment.status, StatusCode.Ok)
    assert(bodyText(validDevelopment).contains("good-token"), s"Valid token failed: ${bodyText(validDevelopment)}")

    FromHeader[BearerToken].parse(secret).attempt.unsafeRunSync() match {
      case EruResult.Success(value) => fail(s"Expected a parse failure, got: $value")
      case EruResult.Failure(error) =>
        assertEquals(error.source, ExtractionSource.Header)
        assertEquals(error.field, "Authorization")
        assertEquals(error.message, "expected Bearer token")
        assertEquals(error.expected, Some("Bearer <token>"))
        assertEquals(error.actual, None)
        assert(!error.toString.contains(secret), s"Error data contains raw credential: $error")
        assert(!error.toString.contains(prefix20), s"Error data contains credential prefix: $error")
    }
  }

  // --- Development opt-in ---

  test("development opt-in restores detailed error output without exposing BearerToken credentials") {
    val pathHandler: Path[Int] => Eru[Nothing, Ok[String]] =
      (id: Path[Int]) => Eru.succeed(Ok(s"id-$id"))

    val pathBuilder = Router.builder.get("/p/:id", pathHandler)
    val defaultPathRouter = pathBuilder.build.getOrElse(fail("build failed"))
    val developmentPathRouter = pathBuilder.build(using ErrorSanitizer.development).getOrElse(fail("build failed"))

    val defaultPathResponse = run(defaultPathRouter.toHandler, requestWith(Method.GET, "/p/abc"))
    assertEquals(defaultPathResponse.status, StatusCode.BadRequest)
    val defaultPathBody = bodyText(defaultPathResponse)
    assert(defaultPathBody.contains("\"detail\":\"Invalid path parameter\""), s"Default detail: $defaultPathBody")
    assert(!defaultPathBody.contains("\"actual\""), s"Default actual leaked: $defaultPathBody")
    assert(!defaultPathBody.contains("\"expected\""), s"Default expected leaked: $defaultPathBody")

    val detailedPathResponse = run(developmentPathRouter.toHandler, requestWith(Method.GET, "/p/abc"))
    assertEquals(detailedPathResponse.status, StatusCode.BadRequest)
    val detailedPathBody = bodyText(detailedPathResponse)
    assert(detailedPathBody.contains("\"detail\":\"invalid integer\""), s"Detailed message: $detailedPathBody")
    assert(detailedPathBody.contains("\"expected\":\"integer\""), s"Detailed expected: $detailedPathBody")
    assert(detailedPathBody.contains("\"actual\":\"abc\""), s"Detailed actual: $detailedPathBody")

    val payloadHandler: Json[ValidatedPayload] => Eru[Nothing, Ok[String]] =
      (p: Json[ValidatedPayload]) => Eru.succeed(Ok(p.name))

    val payloadBuilder = Router.builder.post("/payload", payloadHandler)
    val defaultPayloadRouter = payloadBuilder.build.getOrElse(fail("build failed"))
    val developmentPayloadRouter =
      payloadBuilder.build(using ErrorSanitizer.development).getOrElse(fail("build failed"))

    val detailedValidation = run(
      developmentPayloadRouter.toHandler,
      requestWith(
        Method.POST,
        "/payload",
        body = Body.text("""{"name":"bad"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(detailedValidation.status, StatusCode(422).unsafeRunSync())
    val detailedValidationBody = bodyText(detailedValidation)
    assert(detailedValidationBody.contains("\"code\":\"E42\""), s"Detailed validation code: $detailedValidationBody")
    assert(detailedValidationBody.contains("\"path\":\"name\""), s"Detailed validation path: $detailedValidationBody")

    val detailedUnsupported = run(
      developmentPayloadRouter.toHandler,
      requestWith(
        Method.POST,
        "/payload",
        body = Body.text("""{"name":"ok"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/x-secret")
      )
    )
    assertEquals(detailedUnsupported.status, StatusCode.UnsupportedMediaType)
    val detailedUnsupportedBody = bodyText(detailedUnsupported)
    assert(
      detailedUnsupportedBody.contains("application/x-secret"),
      s"Detailed media type: $detailedUnsupportedBody"
    )

    val defaultUnsupported = run(
      defaultPayloadRouter.toHandler,
      requestWith(
        Method.POST,
        "/payload",
        body = Body.text("""{"name":"ok"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/x-secret")
      )
    )
    assertEquals(defaultUnsupported.status, StatusCode.UnsupportedMediaType)
    val defaultUnsupportedBody = bodyText(defaultUnsupported)
    assert(defaultUnsupportedBody.contains("unknown/unknown"), s"Default media marker: $defaultUnsupportedBody")
    assert(!defaultUnsupportedBody.contains("application/x-secret"), s"Default media leaked: $defaultUnsupportedBody")

    val acceptHandler: Header[Accept] => Eru[Nothing, Ok[String]] =
      (accept: Header[Accept]) => {
        val _ = accept
        Eru.succeed(Ok("ok"))
      }

    val acceptBuilder = Router.builder.get("/negotiate", acceptHandler)
    val defaultAcceptRouter = acceptBuilder.build.getOrElse(fail("build failed"))
    val developmentAcceptRouter = acceptBuilder.build(using ErrorSanitizer.development).getOrElse(fail("build failed"))

    val detailedAccept = run(
      developmentAcceptRouter.toHandler,
      requestWith(Method.GET, "/negotiate", headerPairs = List("Accept" -> "application/x-secret"))
    )
    assertEquals(detailedAccept.status, StatusCode.NotAcceptable)
    val detailedAcceptBody = bodyText(detailedAccept)
    assert(detailedAcceptBody.contains("application/x-secret"), s"Detailed Accept header: $detailedAcceptBody")
    assert(!detailedAcceptBody.contains("[redacted]"), s"Development Accept redacted: $detailedAcceptBody")

    val defaultAccept = run(
      defaultAcceptRouter.toHandler,
      requestWith(Method.GET, "/negotiate", headerPairs = List("Accept" -> "application/x-secret"))
    )
    assertEquals(defaultAccept.status, StatusCode.NotAcceptable)
    val defaultAcceptBody = bodyText(defaultAccept)
    assert(defaultAcceptBody.contains("[redacted]"), s"Default Accept marker: $defaultAcceptBody")
    assert(!defaultAcceptBody.contains("application/x-secret"), s"Default Accept leaked: $defaultAcceptBody")
  }
}
