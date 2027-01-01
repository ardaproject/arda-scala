package org.ardaproject.melian.router.hostile

import java.util.UUID

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.melian.*
import org.ardaproject.melian.extraction.FromHeader
import org.ardaproject.melian.extraction.FromHeader.{Accept, BearerToken}
import org.ardaproject.melian.router.{Router, SaratiBridge}
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.{Decoder, Encoder}
import org.ardaproject.valar.ValidationErrors.ValidationError
import org.ardaproject.valar.{ValidationResult, Validator}

final case class SecretHeader(value: String) derives CanEqual

object SecretHeader {
  given FromHeader[SecretHeader] with {
    def headerName: String = "X-Secret"

    def parse(value: String): Eru[ExtractionError, SecretHeader] =
      Eru.fail(
        ExtractionError(
          ExtractionSource.Header,
          "X-Secret",
          s"leaked header detail $value",
          Some("expected-secret-format"),
          Some(value)
        )
      )
  }
}

class ErrorSanitizerHostileSpec extends HostileTestBase {

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  import SaratiBridge.given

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

  private val authHandler: Header[BearerToken] => Eru[Nothing, Ok[String]] =
    (auth: Header[BearerToken]) => Eru.succeed(Ok(auth.token))

  private val pathIntHandler: Path[Int] => Eru[Nothing, Ok[String]] =
    (id: Path[Int]) => Eru.succeed(Ok(s"id-$id"))

  private val pathNameHandler: Path[String] => Eru[Nothing, Ok[String]] =
    (name: Path[String]) => Eru.succeed(Ok(s"name-$name"))

  private val queryHandler: Query["page", Int] => Eru[Nothing, Ok[String]] =
    (page: Query["page", Int]) => Eru.succeed(Ok(s"page-$page"))

  private val secretHeaderHandler: Header[SecretHeader] => Eru[Nothing, Ok[String]] =
    (header: Header[SecretHeader]) => Eru.succeed(Ok(header.value))

  private val payloadHandler: Json[ValidatedPayload] => Eru[Nothing, Ok[String]] =
    (payload: Json[ValidatedPayload]) => Eru.succeed(Ok(payload.name))

  private val negotiateHandler: Header[Accept] => Eru[Nothing, Ok[String]] =
    (accept: Header[Accept]) => {
      val _ = accept
      Eru.succeed(Ok("ok"))
    }

  private val compositeHandler: (Path[UUID], Json[ValidatedPayload]) => Eru[Nothing, Ok[String]] =
    (id: Path[UUID], payload: Json[ValidatedPayload]) => {
      val _ = id
      Eru.succeed(Ok(payload.name))
    }

  private val strictCompositeHandler: (Path[UUID], Strict[Json[ValidatedPayload]]) => Eru[Nothing, Ok[String]] =
    (id: Path[UUID], payload: Strict[Json[ValidatedPayload]]) => {
      val _ = id
      Eru.succeed(Ok(payload.name))
    }

  private def buildRouter(using ErrorSanitizer): Router =
    Router.builder
      .get("/auth", authHandler)
      .get("/p/:id", pathIntHandler)
      .get("/p2/:name", pathNameHandler)
      .get("/q", queryHandler)
      .get("/secret", secretHeaderHandler)
      .post("/payload", payloadHandler)
      .get("/negotiate", negotiateHandler)
      .post("/things/:id", compositeHandler)
      .post("/strict/:id", strictCompositeHandler)
      .build
      .getOrElse(fail("router build failed"))

  private lazy val productionRouter: Router = buildRouter(using ErrorSanitizer.production)
  private lazy val developmentRouter: Router = buildRouter(using ErrorSanitizer.development)

  private def run(router: Router, request: Request[Body]): Response[Body] =
    router.toHandler(request).unsafeRunSync()

  private def requestWith(
    method: Method,
    path: String,
    body: Body = Body.empty,
    query: Option[String] = None,
    headerPairs: List[(String, String)] = Nil
  ): Request[Body] = {
    val baseUri = Uri.http("localhost", path = path)
    val uri = query.fold(baseUri)(q => baseUri.withQuery(q))
    val base = Request(method = method, uri = uri, headers = Headers.empty, body = body)
    headerPairs
      .foldLeft[Eru[Any, Request[Body]]](Eru.succeed(base)) { case (acc, (name, value)) =>
        acc.flatMap(_.addHeader(name, value))
      }
      .unsafeRunSync()
  }

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

  private def assertProblem(response: Response[Body]): Unit =
    assertEquals(
      response.body.mediaType.map(_.value),
      Some("application/problem+json"),
      s"Expected application/problem+json, got: ${response.body.mediaType}"
    )

  private def assertNoFields(body: String, fields: List[String]): Unit =
    fields.foreach(field => assert(!body.contains(s""""$field""""), s"Field '$field' leaked: $body"))

  test("production default hides credentials and client values in extraction errors") {
    requireHostileMode()

    val bearerSecret = "Basic TOP-SECRET-BEARER-VALUE"
    val bearerResponse = run(
      productionRouter,
      requestWith(Method.GET, "/auth", headerPairs = List("Authorization" -> bearerSecret))
    )
    assertEquals(bearerResponse.status, StatusCode.BadRequest)
    assertProblem(bearerResponse)
    val bearerBody = bodyText(bearerResponse)
    assert(bearerBody.contains("\"field\":\"Authorization\""), s"Missing field: $bearerBody")
    assert(bearerBody.contains("\"detail\":\"Invalid header value\""), s"Missing generic header detail: $bearerBody")
    assert(!bearerBody.contains(bearerSecret), s"Bearer credential leaked: $bearerBody")
    assert(!bearerBody.contains(bearerSecret.take(20)), s"Bearer credential prefix leaked: $bearerBody")
    assertNoFields(bearerBody, List("actual", "expected"))

    val bearerDevelopment = run(
      developmentRouter,
      requestWith(Method.GET, "/auth", headerPairs = List("Authorization" -> bearerSecret))
    )
    assertEquals(bearerDevelopment.status, StatusCode.BadRequest)
    val bearerDevelopmentBody = bodyText(bearerDevelopment)
    assert(
      bearerDevelopmentBody.contains("\"detail\":\"expected Bearer token\""),
      s"Missing development hint: $bearerDevelopmentBody"
    )
    assert(
      bearerDevelopmentBody.contains("\"expected\":\"Bearer <token>\""),
      s"Missing expected hint: $bearerDevelopmentBody"
    )
    assert(
      !bearerDevelopmentBody.contains(bearerSecret),
      s"Bearer credential leaked in development: $bearerDevelopmentBody"
    )
    assert(!bearerDevelopmentBody.contains(bearerSecret.take(20)), s"Bearer prefix leaked: $bearerDevelopmentBody")
    assertNoFields(bearerDevelopmentBody, List("actual"))

    val pathSecret = "SECRET-PATH-987"
    val pathResponse = run(productionRouter, requestWith(Method.GET, s"/p/$pathSecret"))
    assertEquals(pathResponse.status, StatusCode.BadRequest)
    assertProblem(pathResponse)
    val pathBody = bodyText(pathResponse)
    assert(pathBody.contains("\"in\":\"path\""), s"Missing path source: $pathBody")
    assert(pathBody.contains("\"field\":\"id\""), s"Missing path field: $pathBody")
    assert(pathBody.contains("\"detail\":\"Invalid path parameter\""), s"Missing generic path detail: $pathBody")
    assert(!pathBody.contains(pathSecret), s"Raw path secret leaked: $pathBody")
    assertNoFields(pathBody, List("actual", "expected"))

    val querySecret = "SECRET-QUERY-123"
    val queryResponse = run(
      productionRouter,
      requestWith(Method.GET, "/q", query = Some(s"page=$querySecret"))
    )
    assertEquals(queryResponse.status, StatusCode.BadRequest)
    assertProblem(queryResponse)
    val queryBody = bodyText(queryResponse)
    assert(queryBody.contains("\"in\":\"query\""), s"Missing query source: $queryBody")
    assert(queryBody.contains("\"field\":\"page\""), s"Missing query field: $queryBody")
    assert(queryBody.contains("\"detail\":\"Invalid query parameter\""), s"Missing generic query detail: $queryBody")
    assert(!queryBody.contains(querySecret), s"Raw query secret leaked: $queryBody")
    assertNoFields(queryBody, List("actual", "expected"))

    val headerSecret = "TOP-SECRET-HEADER-456"
    val headerResponse = run(
      productionRouter,
      requestWith(Method.GET, "/secret", headerPairs = List("X-Secret" -> headerSecret))
    )
    assertEquals(headerResponse.status, StatusCode.BadRequest)
    assertProblem(headerResponse)
    val headerBody = bodyText(headerResponse)
    assert(headerBody.contains("\"in\":\"header\""), s"Missing header source: $headerBody")
    assert(headerBody.contains("\"field\":\"X-Secret\""), s"Missing header field: $headerBody")
    assert(headerBody.contains("\"detail\":\"Invalid header value\""), s"Missing generic header detail: $headerBody")
    assert(!headerBody.contains(headerSecret), s"Raw header secret leaked: $headerBody")
    assert(!headerBody.contains("expected-secret-format"), s"Header expected value leaked: $headerBody")
    assertNoFields(headerBody, List("actual", "expected"))

    val headerDevelopment = run(
      developmentRouter,
      requestWith(Method.GET, "/secret", headerPairs = List("X-Secret" -> headerSecret))
    )
    assertEquals(headerDevelopment.status, StatusCode.BadRequest)
    val headerDevelopmentBody = bodyText(headerDevelopment)
    assert(
      headerDevelopmentBody.contains(s"leaked header detail $headerSecret"),
      s"Development detail missing: $headerDevelopmentBody"
    )
    assert(
      headerDevelopmentBody.contains("\"expected\":\"expected-secret-format\""),
      s"Development expected missing: $headerDevelopmentBody"
    )
    assert(
      headerDevelopmentBody.contains(s""""actual":"$headerSecret""""),
      s"Development actual missing: $headerDevelopmentBody"
    )

    val malformedSegment = "%ZZ-SECRET-PATH"
    val malformedResponse = run(productionRouter, requestWith(Method.GET, s"/p2/$malformedSegment"))
    assertEquals(malformedResponse.status, StatusCode.BadRequest)
    assertProblem(malformedResponse)
    val malformedBody = bodyText(malformedResponse)
    assert(
      malformedBody.contains("\"detail\":\"Invalid path parameter\""),
      s"Missing generic path detail: $malformedBody"
    )
    assert(!malformedBody.contains(malformedSegment), s"Raw malformed segment leaked: $malformedBody")
    assertNoFields(malformedBody, List("actual", "expected"))

    val malformedDevelopment = run(developmentRouter, requestWith(Method.GET, s"/p2/$malformedSegment"))
    assertEquals(malformedDevelopment.status, StatusCode.BadRequest)
    val malformedDevelopmentBody = bodyText(malformedDevelopment)
    assert(
      malformedDevelopmentBody.contains("Malformed percent-encoding in path parameter 'name'"),
      s"Development malformed detail missing: $malformedDevelopmentBody"
    )
    assert(
      malformedDevelopmentBody.contains(s""""actual":"$malformedSegment""""),
      s"Development actual missing: $malformedDevelopmentBody"
    )
  }

  test("production 415 renders unknown/unknown, 406 renders [redacted], and development shows details") {
    requireHostileMode()

    val jsonBody = Body.text("""{"name":"ok"}""", MediaType.applicationJson)

    val missingMedia = run(
      productionRouter,
      requestWith(Method.POST, "/payload", jsonBody)
    )
    assertEquals(missingMedia.status, StatusCode.UnsupportedMediaType)
    assertProblem(missingMedia)
    val missingMediaBody = bodyText(missingMedia)
    assert(missingMediaBody.contains("Content-Type header missing"), s"Missing missing-media detail: $missingMediaBody")
    assert(
      !missingMediaBody.contains("unknown/unknown"),
      s"Missing media must not render a placeholder: $missingMediaBody"
    )
    assert(missingMediaBody.contains("application/json"), s"Missing expected list: $missingMediaBody")

    val secretMedia = "application/x-secret-media"
    val unsupported = run(
      productionRouter,
      requestWith(
        Method.POST,
        "/payload",
        jsonBody,
        headerPairs = List("Content-Type" -> secretMedia)
      )
    )
    assertEquals(unsupported.status, StatusCode.UnsupportedMediaType)
    assertProblem(unsupported)
    val unsupportedBody = bodyText(unsupported)
    assert(unsupportedBody.contains("unknown/unknown"), s"Missing redacted media marker: $unsupportedBody")
    assert(unsupportedBody.contains("Expected one of application/json"), s"Missing expected list: $unsupportedBody")
    assert(!unsupportedBody.contains(secretMedia), s"Client media type leaked: $unsupportedBody")

    val malformedMedia = "not-a-media-type-SECRET"
    val malformed = run(
      productionRouter,
      requestWith(
        Method.POST,
        "/payload",
        jsonBody,
        headerPairs = List("Content-Type" -> malformedMedia)
      )
    )
    assertEquals(malformed.status, StatusCode.BadRequest)
    assertProblem(malformed)
    val malformedBody = bodyText(malformed)
    assert(
      malformedBody.contains("\"detail\":\"Invalid request body structure\""),
      s"Missing generic decode detail: $malformedBody"
    )
    assert(malformedBody.contains("\"stage\":\"decode\""), s"Missing decode stage: $malformedBody")
    assert(!malformedBody.contains(malformedMedia), s"Malformed media value leaked: $malformedBody")
    assert(!malformedBody.contains("Invalid Content-Type header"), s"Raw content-type detail leaked: $malformedBody")

    val developmentUnsupported = run(
      developmentRouter,
      requestWith(
        Method.POST,
        "/payload",
        jsonBody,
        headerPairs = List("Content-Type" -> secretMedia)
      )
    )
    assertEquals(developmentUnsupported.status, StatusCode.UnsupportedMediaType)
    val developmentUnsupportedBody = bodyText(developmentUnsupported)
    assert(
      developmentUnsupportedBody.contains(secretMedia),
      s"Development media detail missing: $developmentUnsupportedBody"
    )

    val developmentMalformed = run(
      developmentRouter,
      requestWith(
        Method.POST,
        "/payload",
        jsonBody,
        headerPairs = List("Content-Type" -> malformedMedia)
      )
    )
    assertEquals(developmentMalformed.status, StatusCode.BadRequest)
    val developmentMalformedBody = bodyText(developmentMalformed)
    assert(
      developmentMalformedBody.contains("Invalid Content-Type header"),
      s"Development content-type detail missing: $developmentMalformedBody"
    )

    val secretAccept = "application/x-secret-accept"
    val notAcceptable = run(
      productionRouter,
      requestWith(Method.GET, "/negotiate", headerPairs = List("Accept" -> secretAccept))
    )
    assertEquals(notAcceptable.status, StatusCode.NotAcceptable)
    assertProblem(notAcceptable)
    val notAcceptableBody = bodyText(notAcceptable)
    assert(notAcceptableBody.contains("[redacted]"), s"Missing redacted Accept marker: $notAcceptableBody")
    assert(notAcceptableBody.contains("application/json"), s"Missing supported list: $notAcceptableBody")
    assert(!notAcceptableBody.contains(secretAccept), s"Raw Accept header leaked: $notAcceptableBody")

    val developmentAccept = run(
      developmentRouter,
      requestWith(Method.GET, "/negotiate", headerPairs = List("Accept" -> secretAccept))
    )
    assertEquals(developmentAccept.status, StatusCode.NotAcceptable)
    val developmentAcceptBody = bodyText(developmentAccept)
    assert(developmentAcceptBody.contains(secretAccept), s"Development Accept detail missing: $developmentAcceptBody")
    assert(!developmentAcceptBody.contains("[redacted]"), s"Development Accept was redacted: $developmentAcceptBody")
  }

  test("validation codes are stripped and composite extraction and body errors stay sanitized") {
    requireHostileMode()

    val validation = run(
      productionRouter,
      requestWith(
        Method.POST,
        "/payload",
        Body.text("""{"name":"bad"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(validation.status, StatusCode.UnprocessableContent)
    assertProblem(validation)
    val validationBody = bodyText(validation)
    assert(validationBody.contains("\"path\":\"name\""), s"Missing validation path: $validationBody")
    assert(
      validationBody.contains("\"detail\":\"name is not allowed\""),
      s"Missing validation message: $validationBody"
    )
    assert(!validationBody.contains("\"code\""), s"Validation code field leaked: $validationBody")
    assert(!validationBody.contains("E42"), s"Validation code leaked: $validationBody")

    val developmentValidation = run(
      developmentRouter,
      requestWith(
        Method.POST,
        "/payload",
        Body.text("""{"name":"bad"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(developmentValidation.status, StatusCode.UnprocessableContent)
    val developmentValidationBody = bodyText(developmentValidation)
    assert(
      developmentValidationBody.contains("\"code\":\"E42\""),
      s"Development code missing: $developmentValidationBody"
    )

    val pathSecret = "SECRET-NOT-UUID-111"
    val compositeValidation = run(
      productionRouter,
      requestWith(
        Method.POST,
        s"/things/$pathSecret",
        Body.text("""{"name":"bad"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(compositeValidation.status, StatusCode.BadRequest)
    assertProblem(compositeValidation)
    val compositeValidationBody = bodyText(compositeValidation)
    assert(compositeValidationBody.contains("\"in\":\"path\""), s"Missing path entry: $compositeValidationBody")
    assert(
      compositeValidationBody.contains("\"detail\":\"Invalid path parameter\""),
      s"Missing generic path detail: $compositeValidationBody"
    )
    assert(
      compositeValidationBody.contains("\"stage\":\"validation\""),
      s"Missing validation entry: $compositeValidationBody"
    )
    assert(compositeValidationBody.contains("\"path\":\"name\""), s"Missing validation path: $compositeValidationBody")
    assert(
      compositeValidationBody.contains("\"detail\":\"name is not allowed\""),
      s"Missing validation detail: $compositeValidationBody"
    )
    assert(!compositeValidationBody.contains(pathSecret), s"Raw path leaked: $compositeValidationBody")
    assert(!compositeValidationBody.contains("E42"), s"Validation code leaked: $compositeValidationBody")
    assertNoFields(compositeValidationBody, List("code", "actual", "expected"))

    val parsePathSecret = "SECRET-NOT-UUID-222"
    val compositeParse = run(
      productionRouter,
      requestWith(
        Method.POST,
        s"/strict/$parsePathSecret",
        Body.text("""{"name":""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(compositeParse.status, StatusCode.BadRequest)
    assertProblem(compositeParse)
    val compositeParseBody = bodyText(compositeParse)
    assert(compositeParseBody.contains("\"in\":\"path\""), s"Missing path entry: $compositeParseBody")
    assert(
      compositeParseBody.contains(
        "{\"in\":\"body\",\"stage\":\"decode\",\"detail\":\"Invalid request body structure\"}"
      ),
      s"Missing generic parse/decode entry: $compositeParseBody"
    )
    assert(!compositeParseBody.contains(parsePathSecret), s"Raw path leaked: $compositeParseBody")

    val developmentParse = run(
      developmentRouter,
      requestWith(
        Method.POST,
        s"/strict/$parsePathSecret",
        Body.text("""{"name":""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(developmentParse.status, StatusCode.BadRequest)
    val developmentParseBody = bodyText(developmentParse)
    assert(
      developmentParseBody.contains("JSON parse failed"),
      s"Development parse detail missing: $developmentParseBody"
    )
    assert(
      !developmentParseBody.contains(
        "{\"in\":\"body\",\"stage\":\"decode\",\"detail\":\"Invalid request body structure\"}"
      ),
      s"Development parse body entry should not be the generic replacement: $developmentParseBody"
    )

    val decodePathSecret = "SECRET-NOT-UUID-444"
    val compositeDecode = run(
      productionRouter,
      requestWith(
        Method.POST,
        s"/things/$decodePathSecret",
        Body.text("""{"wrong":1}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(compositeDecode.status, StatusCode.BadRequest)
    assertProblem(compositeDecode)
    val compositeDecodeBody = bodyText(compositeDecode)
    assert(compositeDecodeBody.contains("\"in\":\"path\""), s"Missing path entry: $compositeDecodeBody")
    assert(
      compositeDecodeBody.contains(
        "{\"in\":\"body\",\"stage\":\"decode\",\"detail\":\"Invalid request body structure\"}"
      ),
      s"Missing generic decode entry: $compositeDecodeBody"
    )
    assert(!compositeDecodeBody.contains(decodePathSecret), s"Raw path leaked: $compositeDecodeBody")

    val developmentDecode = run(
      developmentRouter,
      requestWith(
        Method.POST,
        s"/things/$decodePathSecret",
        Body.text("""{"wrong":1}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      )
    )
    assertEquals(developmentDecode.status, StatusCode.BadRequest)
    val developmentDecodeBody = bodyText(developmentDecode)
    assert(
      developmentDecodeBody.contains("Decode failed"),
      s"Development decode detail missing: $developmentDecodeBody"
    )
    assert(
      !developmentDecodeBody.contains(
        "{\"in\":\"body\",\"stage\":\"decode\",\"detail\":\"Invalid request body structure\"}"
      ),
      s"Development decode body entry should not be the generic replacement: $developmentDecodeBody"
    )

    val mediaPathSecret = "SECRET-NOT-UUID-333"
    val secretMedia = "application/x-secret-media"
    val compositeMedia = run(
      productionRouter,
      requestWith(
        Method.POST,
        s"/things/$mediaPathSecret",
        Body.text("""{"name":"ok"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> secretMedia)
      )
    )
    assertEquals(compositeMedia.status, StatusCode.BadRequest)
    assertProblem(compositeMedia)
    val compositeMediaBody = bodyText(compositeMedia)
    assert(compositeMediaBody.contains("\"in\":\"path\""), s"Missing path entry: $compositeMediaBody")
    assert(
      compositeMediaBody.contains("\"stage\":\"unsupported_media_type\""),
      s"Missing media entry: $compositeMediaBody"
    )
    assert(compositeMediaBody.contains("unknown/unknown"), s"Missing redacted media marker: $compositeMediaBody")
    assert(!compositeMediaBody.contains(mediaPathSecret), s"Raw path leaked: $compositeMediaBody")
    assert(!compositeMediaBody.contains(secretMedia), s"Client media leaked: $compositeMediaBody")
  }

  test("default handler-propagated HttpError renders 500 problem+json and a local renderer overrides") {
    requireHostileMode()

    val networkSecret = "TOP-SECRET-NETWORK-CREDENTIAL"
    val networkHandler: () => Eru[HttpError, Ok[String]] =
      () => Eru.fail[HttpError](HttpError.NetworkError(networkSecret, None))
    val tooLargeHandler: () => Eru[HttpError, Ok[String]] =
      () => Eru.fail[HttpError](HttpError.PayloadTooLarge(2048L, 1024))

    val defaultRouter = Router.builder
      .get("/net", networkHandler)
      .get("/large", tooLargeHandler)
      .build
      .getOrElse(fail("default router build failed"))

    val networkResponse = run(defaultRouter, requestWith(Method.GET, "/net"))
    assertEquals(networkResponse.status, StatusCode.InternalServerError)
    assertProblem(networkResponse)
    val networkBody = bodyText(networkResponse)
    assert(
      networkBody.contains("The server failed to process the request"),
      s"Missing generic fallback detail: $networkBody"
    )
    assert(!networkBody.contains(networkSecret), s"Propagated error secret leaked: $networkBody")

    val largeResponse = run(defaultRouter, requestWith(Method.GET, "/large"))
    assertEquals(largeResponse.status, StatusCode.InternalServerError)
    assertProblem(largeResponse)
    val largeBody = bodyText(largeResponse)
    assert(
      largeBody.contains("The server failed to process the request"),
      s"Missing generic fallback detail for PayloadTooLarge: $largeBody"
    )
    assert(!largeBody.contains("2048"), s"PayloadTooLarge internals leaked: $largeBody")

    val renderedRouter: Router = {
      given ErrorRenderer[HttpError] with {
        def render(error: HttpError): Eru[Nothing, Response[Body]] = error match {
          case _: HttpError.PayloadTooLarge =>
            Eru.succeed(
              Response(
                StatusCode.ContentTooLarge,
                Headers.empty,
                Body.text("mapped-payload-too-large", MediaType.textPlain)
              )
            )
          case _ =>
            Eru.succeed(
              Response(
                StatusCode.InternalServerError,
                Headers.empty,
                Body.text("mapped-http-error", MediaType.textPlain)
              )
            )
        }
      }
      val localNetwork: () => Eru[HttpError, Ok[String]] =
        () => Eru.fail[HttpError](HttpError.NetworkError("mapped-secret", None))
      val localLarge: () => Eru[HttpError, Ok[String]] =
        () => Eru.fail[HttpError](HttpError.PayloadTooLarge(2048L, 1024))
      Router.builder
        .get("/net", localNetwork)
        .get("/large", localLarge)
        .build
        .getOrElse(fail("rendered router build failed"))
    }

    val mappedLarge = run(renderedRouter, requestWith(Method.GET, "/large"))
    assertEquals(mappedLarge.status, StatusCode.ContentTooLarge)
    assertEquals(bodyText(mappedLarge), "mapped-payload-too-large")

    val mappedNetwork = run(renderedRouter, requestWith(Method.GET, "/net"))
    assertEquals(mappedNetwork.status, StatusCode.InternalServerError)
    val mappedNetworkBody = bodyText(mappedNetwork)
    assertEquals(mappedNetworkBody, "mapped-http-error")
    assert(!mappedNetworkBody.contains("mapped-secret"), s"Mapped handler leaked error value: $mappedNetworkBody")
  }

  test("bounded adversarial repetitions stay within ResourceSnapshot bounds") {
    requireHostileMode()

    val secret = "TOP-SECRET-REPETITION-VALUE"
    val requests: List[Request[Body]] = List(
      requestWith(Method.GET, "/auth", headerPairs = List("Authorization" -> s"Basic $secret")),
      requestWith(Method.GET, s"/p/$secret"),
      requestWith(Method.GET, "/q", query = Some(s"page=$secret")),
      requestWith(Method.GET, "/secret", headerPairs = List("X-Secret" -> secret)),
      requestWith(
        Method.POST,
        "/payload",
        Body.text("""{"name":"bad"}""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      ),
      requestWith(
        Method.POST,
        s"/things/$secret",
        Body.text("""{"name":""", MediaType.applicationJson),
        headerPairs = List("Content-Type" -> "application/json")
      ),
      requestWith(Method.GET, "/negotiate", headerPairs = List("Accept" -> s"application/x-$secret"))
    )

    // Warmup so the macro pipeline and JSON parser class-init settle before the baseline.
    requests.foreach { request =>
      val _ = run(productionRouter, request)
    }
    val before = ResourceSnapshot.capture()
    var i = 0
    while i < 30 do {
      requests.foreach { request =>
        val response = run(productionRouter, request)
        assert(!bodyText(response).contains(secret), s"Secret leaked on iteration $i")
      }
      i += 1
    }
    val after = ResourceSnapshot.capture()

    val delta = after.minus(before)
    val heapMb = delta.heapUsedBytes / (1024 * 1024)
    assert(heapMb < 50L, s"Retained heap delta ${heapMb}MB exceeded 50MB bound: $delta")
    assert(delta.threadCount <= 8, s"Thread delta exceeded bound: $delta")
    if ResourceSnapshot.fdCountSupported then
      assert(delta.openFileDescriptors <= 8L, s"FD delta exceeded bound: $delta")
  }
}
