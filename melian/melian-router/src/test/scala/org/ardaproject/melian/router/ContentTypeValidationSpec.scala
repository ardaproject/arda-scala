package org.ardaproject.melian.router

import munit.FunSuite

import java.util.concurrent.atomic.AtomicInteger

import org.ardaproject.eru.http.*
import org.ardaproject.eru.{Eru, Result as EruResult}
import org.ardaproject.melian.*
import org.ardaproject.melian.extraction.FormDecoder
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.Encoder
import org.ardaproject.sarati.codec.{JsonDecoders, XmlDecoders, YamlDecoders}
import org.ardaproject.valar.{ValidationResult, Validator}

/** Request `Content-Type` validation for the `Json`, `Coded`, and `Form` body markers (audit v2
  * M7).
  */
class ContentTypeValidationSpec extends FunSuite {

  import JsonDecoders.given
  import XmlDecoders.given
  import YamlDecoders.given

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  given Validator[String] with {
    def validate(a: String): ValidationResult[String] = ValidationResult.Valid(a)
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
    body: Body,
    contentType: Option[String]
  ): Request[Body] = {
    val base = Request(method = method, uri = Uri.http("localhost", path = path), headers = Headers.empty, body = body)
    contentType match {
      case None => base
      case Some(value) => base.addHeader("Content-Type", value).unsafeRunSync()
    }
  }

  private def assertProblemJson(response: Response[Body]): Unit =
    assertEquals(
      response.body.mediaType.map(_.value),
      Some("application/problem+json"),
      s"Expected application/problem+json, got: ${response.body.mediaType}"
    )

  private def jsonRouter(
    calls: AtomicInteger,
    sanitizer: ErrorSanitizer = ErrorSanitizer.production
  ): Router =
    Router.builder
      .post(
        "/json",
        (s: Json[String]) => {
          val _ = calls.incrementAndGet()
          Eru.succeed(Ok(s"json:$s")): Eru[Nothing, Ok[String]]
        }
      )
      .build(using sanitizer)
      .getOrElse(fail("build failed"))

  // --- Json ---

  test("Json[A] missing Content-Type answers 415 problem+json without calling the handler") {
    val calls = new AtomicInteger(0)
    val router = jsonRouter(calls)
    val response = run(
      router.toHandler,
      requestWith(Method.POST, "/json", Body.text("\"hi\"", MediaType.applicationJson), None)
    )

    assertEquals(response.status, StatusCode.UnsupportedMediaType)
    assertProblemJson(response)
    assert(bodyText(response).contains("Content-Type header missing"), s"Body: ${bodyText(response)}")
    assertEquals(calls.get(), 0, "Handler must not run when Content-Type is missing")
  }

  test("Json[A] accepts case variants and parameters in Content-Type") {
    val calls = new AtomicInteger(0)
    val router = jsonRouter(calls)
    List("Application/JSON", "application/json; charset=utf-8").foreach { contentType =>
      val response = run(
        router.toHandler,
        requestWith(Method.POST, "/json", Body.text("\"hi\"", MediaType.applicationJson), Some(contentType))
      )
      assertEquals(response.status, StatusCode.Ok, s"Content-Type: $contentType body=${bodyText(response)}")
      assert(bodyText(response).contains("json:hi"), s"Body: ${bodyText(response)}")
    }
    assertEquals(calls.get(), 2, "Handler must run for both accepted Content-Types")
  }

  test("Json[A] rejects unsupported media types with 415 and does not call the handler") {
    val calls = new AtomicInteger(0)
    val router = jsonRouter(calls)
    List("text/plain; x=json", "application/notjson", "text/csv").foreach { contentType =>
      val response = run(
        router.toHandler,
        requestWith(Method.POST, "/json", Body.text("\"hi\"", MediaType.applicationJson), Some(contentType))
      )
      assertEquals(response.status, StatusCode.UnsupportedMediaType, s"Content-Type: $contentType")
      assertProblemJson(response)
      assert(bodyText(response).contains("got "), s"Body: ${bodyText(response)}")
    }
    assertEquals(calls.get(), 0, "Handler must not run for unsupported Content-Types")
  }

  test("Json[A] rejects malformed Content-Type with 400 DecodeFailed naming Content-Type") {
    val calls = new AtomicInteger(0)
    // M11: this test asserts development-only error details.
    val router = jsonRouter(calls, ErrorSanitizer.development)
    List("not-a-media-type", "application/").foreach { contentType =>
      val response = run(
        router.toHandler,
        requestWith(Method.POST, "/json", Body.text("\"hi\"", MediaType.applicationJson), Some(contentType))
      )
      assertEquals(response.status, StatusCode.BadRequest, s"Content-Type: $contentType")
      assertProblemJson(response)
      val body = bodyText(response)
      assert(body.contains("Content-Type"), s"Error must name Content-Type: $body")
      assert(body.contains("Invalid Content-Type header"), s"Error must be a DecodeFailed: $body")
    }
    assertEquals(calls.get(), 0, "Handler must not run for malformed Content-Types")
  }

  test("Strict[Json[A]] missing Content-Type answers 415") {
    val calls = new AtomicInteger(0)
    val handler: Strict[Json[String]] => Eru[Nothing, Ok[String]] =
      (s: Strict[Json[String]]) => {
        val _ = calls.incrementAndGet()
        Eru.succeed(Ok(s))
      }
    val router = Router.builder.post("/strict-json", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      requestWith(Method.POST, "/strict-json", Body.text("\"hi\"", MediaType.applicationJson), None)
    )

    assertEquals(response.status, StatusCode.UnsupportedMediaType)
    assertProblemJson(response)
    assertEquals(calls.get(), 0, "Handler must not run when Content-Type is missing")
  }

  // --- Coded ---

  private def codedRouter(
    calls: AtomicInteger,
    sanitizer: ErrorSanitizer = ErrorSanitizer.production
  ): Router =
    Router.builder
      .post(
        "/coded",
        (s: Coded[String]) => {
          val _ = calls.incrementAndGet()
          Eru.succeed(Ok(s"coded:$s")): Eru[Nothing, Ok[String]]
        }
      )
      .build(using sanitizer)
      .getOrElse(fail("build failed"))

  test("Coded[A] accepts case variants and parameters for JSON, XML, and YAML") {
    val calls = new AtomicInteger(0)
    val router = codedRouter(calls)
    val cases = List(
      ("Application/JSON", "\"hello\"", "coded:hello"),
      ("APPLICATION/XML", "<root>world</root>", "coded:world"),
      ("application/yaml; charset=utf-8", "yamlValue", "coded:yamlValue")
    )
    cases.foreach { case (contentType, body, expected) =>
      val response = run(
        router.toHandler,
        requestWith(Method.POST, "/coded", Body.text(body), Some(contentType))
      )
      assertEquals(response.status, StatusCode.Ok, s"Content-Type: $contentType body=${bodyText(response)}")
      assert(bodyText(response).contains(expected), s"Body: ${bodyText(response)}")
    }
    assertEquals(calls.get(), 3, "Handler must run for each accepted Content-Type")
  }

  test("Coded[A] missing Content-Type answers 415 without the silent JSON default") {
    val calls = new AtomicInteger(0)
    val router = codedRouter(calls)
    val response = run(
      router.toHandler,
      requestWith(Method.POST, "/coded", Body.text("\"hello\""), None)
    )

    assertEquals(response.status, StatusCode.UnsupportedMediaType)
    assertProblemJson(response)
    assert(bodyText(response).contains("Content-Type header missing"), s"Body: ${bodyText(response)}")
    assertEquals(calls.get(), 0, "Handler must not run when Coded Content-Type is missing")
  }

  test("Coded[A] rejects suffix and substring look-alikes with 415") {
    val calls = new AtomicInteger(0)
    val router = codedRouter(calls)
    List(
      "application/xmlfoo",
      "application/notjson",
      "text/plain; x=json",
      "application/jsonfoo"
    ).foreach { contentType =>
      val response = run(
        router.toHandler,
        requestWith(Method.POST, "/coded", Body.text("whatever"), Some(contentType))
      )
      assertEquals(response.status, StatusCode.UnsupportedMediaType, s"Content-Type: $contentType")
      assertProblemJson(response)
    }
    assertEquals(calls.get(), 0, "Handler must not run for look-alike Content-Types")
  }

  test("Coded[A] rejects malformed Content-Type with 400 DecodeFailed naming Content-Type") {
    val calls = new AtomicInteger(0)
    // M11: this test asserts development-only error details.
    val router = codedRouter(calls, ErrorSanitizer.development)
    List("not-a-media-type", "application/").foreach { contentType =>
      val response = run(
        router.toHandler,
        requestWith(Method.POST, "/coded", Body.text("\"hello\""), Some(contentType))
      )
      assertEquals(response.status, StatusCode.BadRequest, s"Content-Type: $contentType")
      assertProblemJson(response)
      assert(bodyText(response).contains("Invalid Content-Type header"), s"Body: ${bodyText(response)}")
    }
    assertEquals(calls.get(), 0, "Handler must not run for malformed Content-Types")
  }

  // --- Form ---

  case class LoginForm(username: String)

  given FormDecoder[LoginForm] with {
    def decode(form: Map[String, String]): Either[Vector[FieldError], LoginForm] =
      form.get("username").map(LoginForm(_)).toRight(Vector(FieldError("username", "missing", None)))
  }

  given Validator[LoginForm] with {
    def validate(a: LoginForm): ValidationResult[LoginForm] = ValidationResult.Valid(a)
  }

  private def formRouter(
    calls: AtomicInteger,
    sanitizer: ErrorSanitizer = ErrorSanitizer.production
  ): Router =
    Router.builder
      .post(
        "/form",
        (f: Form[LoginForm]) => {
          val _ = calls.incrementAndGet()
          Eru.succeed(Ok(s"form:${f.username}")): Eru[Nothing, Ok[String]]
        }
      )
      .build(using sanitizer)
      .getOrElse(fail("build failed"))

  test("Form[A] accepts case variants and parameters in Content-Type") {
    val calls = new AtomicInteger(0)
    val router = formRouter(calls)
    List(
      "Application/X-WWW-Form-Urlencoded",
      "application/x-www-form-urlencoded; charset=utf-8"
    ).foreach { contentType =>
      val response = run(
        router.toHandler,
        requestWith(Method.POST, "/form", Body.text("username=alice"), Some(contentType))
      )
      assertEquals(response.status, StatusCode.Ok, s"Content-Type: $contentType body=${bodyText(response)}")
      assert(bodyText(response).contains("form:alice"), s"Body: ${bodyText(response)}")
    }
    assertEquals(calls.get(), 2, "Handler must run for each accepted Content-Type")
  }

  test("Form[A] missing Content-Type answers 415 without calling the handler") {
    val calls = new AtomicInteger(0)
    val router = formRouter(calls)
    val response = run(
      router.toHandler,
      requestWith(Method.POST, "/form", Body.text("username=alice"), None)
    )

    assertEquals(response.status, StatusCode.UnsupportedMediaType)
    assertProblemJson(response)
    assert(bodyText(response).contains("Content-Type header missing"), s"Body: ${bodyText(response)}")
    assertEquals(calls.get(), 0, "Handler must not run when Form Content-Type is missing")
  }

  test("Form[A] rejects other media types with 415") {
    val calls = new AtomicInteger(0)
    val router = formRouter(calls)
    List("application/json", "text/plain", "multipart/form-data").foreach { contentType =>
      val response = run(
        router.toHandler,
        requestWith(Method.POST, "/form", Body.text("username=alice"), Some(contentType))
      )
      assertEquals(response.status, StatusCode.UnsupportedMediaType, s"Content-Type: $contentType")
      assertProblemJson(response)
    }
    assertEquals(calls.get(), 0, "Handler must not run for unsupported Form Content-Types")
  }

  test("Form[A] rejects malformed Content-Type with 400 DecodeFailed naming Content-Type") {
    val calls = new AtomicInteger(0)
    // M11: this test asserts development-only error details.
    val router = formRouter(calls, ErrorSanitizer.development)
    val response = run(
      router.toHandler,
      requestWith(Method.POST, "/form", Body.text("username=alice"), Some("not-a-media-type"))
    )

    assertEquals(response.status, StatusCode.BadRequest)
    assertProblemJson(response)
    assert(bodyText(response).contains("Invalid Content-Type header"), s"Body: ${bodyText(response)}")
    assertEquals(calls.get(), 0, "Handler must not run for malformed Form Content-Type")
  }

  // --- BodyMissing precedence ---

  test("empty body answers 400 BodyMissing before Content-Type validation for all three markers") {
    val jsonCalls = new AtomicInteger(0)
    val codedCalls = new AtomicInteger(0)
    val formCalls = new AtomicInteger(0)
    val json = jsonRouter(jsonCalls)
    val coded = codedRouter(codedCalls)
    val form = formRouter(formCalls)

    val responses = List(
      run(json.toHandler, requestWith(Method.POST, "/json", Body.empty, None)),
      run(coded.toHandler, requestWith(Method.POST, "/coded", Body.empty, None)),
      run(form.toHandler, requestWith(Method.POST, "/form", Body.empty, None))
    )
    responses.foreach { response =>
      assertEquals(response.status, StatusCode.BadRequest)
      assertProblemJson(response)
      assert(bodyText(response).contains("Request body is required"), s"Body: ${bodyText(response)}")
    }
    assertEquals(jsonCalls.get(), 0)
    assertEquals(codedCalls.get(), 0)
    assertEquals(formCalls.get(), 0)
  }

  // --- Shared validator ---

  private def headersWith(contentType: Option[String]): Headers =
    contentType match {
      case None => Headers.empty
      case Some(value) => Headers.empty.add("Content-Type", value).unsafeRunSync()
    }

  test("ContentTypeValidation.require matches exact media types and ignores parameters") {
    val expected = List(MediaType.applicationJson)
    List("application/json", "application/json; charset=utf-8").foreach { value =>
      ContentTypeValidation.require(headersWith(Some(value)), expected).attempt.unsafeRunSync() match {
        case EruResult.Success(parsed) =>
          assertEquals(parsed.mainType, "application")
          assertEquals(parsed.subType, "json")
        case EruResult.Failure(error) => fail(s"Expected success for $value, got: $error")
      }
    }
  }

  test("ContentTypeValidation.require folds case in type and subtype") {
    ContentTypeValidation
      .require(headersWith(Some("Application/JSON")), List(MediaType.applicationJson))
      .attempt
      .unsafeRunSync() match {
      case EruResult.Success(parsed) =>
        assertEquals(parsed.mainType, "application")
        assertEquals(parsed.subType, "json")
      case EruResult.Failure(error) => fail(s"Expected success for Application/JSON, got: $error")
    }
  }

  test("ContentTypeValidation.require maps missing, malformed, and unsupported headers") {
    val expected = List(MediaType.applicationJson)

    ContentTypeValidation.require(headersWith(None), expected).attempt.unsafeRunSync() match {
      case EruResult.Success(parsed) => fail(s"Expected missing-header failure, got: $parsed")
      case EruResult.Failure(error) =>
        assertEquals(error, RequestError.UnsupportedMediaType(expected, None))
    }

    ContentTypeValidation.require(headersWith(Some("not-a-media-type")), expected).attempt.unsafeRunSync() match {
      case EruResult.Success(parsed) => fail(s"Expected malformed-header failure, got: $parsed")
      case EruResult.Failure(RequestError.DecodeFailed(errors)) =>
        assert(errors.exists(_.contains("Content-Type")), s"Message must name Content-Type: $errors")
      case EruResult.Failure(other) => fail(s"Expected DecodeFailed, got: $other")
    }

    ContentTypeValidation.require(headersWith(Some("application/notjson")), expected).attempt.unsafeRunSync() match {
      case EruResult.Success(parsed) => fail(s"Expected unsupported failure, got: $parsed")
      case EruResult.Failure(RequestError.UnsupportedMediaType(gotExpected, Some(actual))) =>
        assertEquals(gotExpected, expected)
        assertEquals(actual.mainType, "application")
        assertEquals(actual.subType, "notjson")
      case EruResult.Failure(other) => fail(s"Expected UnsupportedMediaType, got: $other")
    }
  }
}
