package org.ardaproject.melian.router.hostile

import java.util.concurrent.atomic.AtomicInteger

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.hostile.HostileTestBase
import org.ardaproject.melian.*
import org.ardaproject.melian.router.{PathTemplate, RouteEntry, Router, SaratiBridge}
import org.ardaproject.melian.schema.OperationSchema
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.Encoder

class RoutingHostileSpec extends HostileTestBase {

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  import SaratiBridge.given

  private def buildRouter(counter: AtomicInteger)(using ErrorSanitizer): Router = {
    val literalSettings: () => Eru[Nothing, Ok[String]] =
      () => Eru.succeed(Ok("literal-settings"))
    val paramProfile: Path[String] => Eru[Nothing, Ok[String]] =
      (id: Path[String]) => Eru.succeed(Ok(s"param-profile:$id"))
    val paramDelete: Path[String] => Eru[Nothing, Ok[String]] =
      (id: Path[String]) => Eru.succeed(Ok(s"param-delete:$id"))
    val literalPost: BodyStream => Eru[Nothing, Ok[String]] =
      (_: BodyStream) => Eru.succeed(Ok("literal-post"))
    val nameHandler: Path[String] => Eru[Nothing, Ok[String]] = (name: Path[String]) => {
      counter.incrementAndGet(): Unit
      Eru.succeed(Ok(s"dispatched:$name"))
    }
    val headHandler: () => Eru[Nothing, Ok[String]] =
      () => Eru.succeed(Ok("head-body-payload"))

    Router.builder
      .get("/users/me/settings", literalSettings)
      .get("/users/:id/profile", paramProfile)
      .delete("/users/:id/profile", paramDelete)
      .post("/users/me/profile", literalPost)
      .get("/p/:name", nameHandler)
      .get("/head-test", headHandler)
      .build
      .getOrElse(fail("router build failed"))
  }

  private def stubEntry(path: String, method: Method): RouteEntry = {
    val handler: (Request[Body], Map[String, String]) => Eru[RequestError | HttpError, Response[Body]] =
      (_, _) => Eru.succeed(Response.ok(Body.text("ok")))
    RouteEntry(
      pathTemplate = path,
      method = method,
      handler = handler,
      schema = OperationSchema(
        pathTemplate = path,
        method = method.value,
        parameters = Vector.empty,
        requestBody = None,
        responseStatus = 200,
        responseBody = None,
        isEventStream = false
      )
    )
  }

  private def requestWith(method: Method, path: String): Request[Body] =
    Request(method = method, uri = Uri.http("localhost", path = path), headers = Headers.empty, body = Body.empty)

  private def run(router: Router, request: Request[Body]): Response[Body] =
    router.toHandler(request).unsafeRunSync()

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

  private def allowMethods(response: Response[Body]): Set[String] =
    response.headers
      .getFirst("Allow")
      .map(_.value.split(",").map(_.trim).filter(_.nonEmpty).toSet)
      .getOrElse(fail(s"Missing Allow header: ${response.headers}"))

  private def assertProblemJson(response: Response[Body]): Unit =
    assertEquals(
      response.body.mediaType.map(_.value),
      Some("application/problem+json"),
      s"Expected application/problem+json, got: ${response.body.mediaType}"
    )

  test("duplicate template parameters and same-method duplicate routes are rejected at build") {
    requireHostileMode()

    val duplicateParam = Router.fromRoutes(Vector(stubEntry("/a/:id/b/:id", Method.GET)))
    duplicateParam match {
      case Left(message) =>
        assert(message.contains("Duplicate parameter name ':id'"), s"Unexpected duplicate-param message: $message")
      case Right(_) => fail("Duplicate template parameter names were accepted at build")
    }
    assert(PathTemplate.parse("/a/:id/b/:id").isLeft, "PathTemplate.parse should reject duplicate parameter names")

    val duplicateSameMethod = Router.builder
      .get("/dup", () => Eru.succeed(Ok("first")))
      .get("/dup", () => Eru.succeed(Ok("second")))
      .build
    duplicateSameMethod match {
      case Left(message) => assert(message.contains("Duplicate route: GET /dup"), s"Unexpected message: $message")
      case Right(_) => fail("Same-method duplicate routes were accepted at build")
    }

    val duplicateDifferentParamName = Router.builder
      .get("/users/:id", (id: Path[String]) => Eru.succeed(Ok(id)))
      .get("/users/:name", (name: Path[String]) => Eru.succeed(Ok(name)))
      .build
    duplicateDifferentParamName match {
      case Left(message) =>
        assert(message.contains("Duplicate route: GET /users/:name"), s"Unexpected message: $message")
      case Right(_) => fail("Structural duplicate routes with different parameter names were accepted at build")
    }
  }

  test("literal priority, parameter backtracking, method fallback, and combined 405 Allow hold") {
    requireHostileMode()
    val counter = new AtomicInteger(0)
    val router = buildRouter(counter)(using ErrorSanitizer.production)

    val literal = run(router, requestWith(Method.GET, "/users/me/settings"))
    assertEquals(literal.status, StatusCode.Ok)
    assert(bodyText(literal).contains("literal-settings"), s"Literal route did not win: ${bodyText(literal)}")

    val backtracked = run(router, requestWith(Method.GET, "/users/me/profile"))
    assertEquals(backtracked.status, StatusCode.Ok)
    assert(bodyText(backtracked).contains("param-profile:me"), s"Backtracking failed: ${bodyText(backtracked)}")

    val otherParam = run(router, requestWith(Method.GET, "/users/bob/profile"))
    assertEquals(otherParam.status, StatusCode.Ok)
    assert(bodyText(otherParam).contains("param-profile:bob"), s"Parameter route failed: ${bodyText(otherParam)}")

    val methodFallback = run(router, requestWith(Method.DELETE, "/users/me/profile"))
    assertEquals(methodFallback.status, StatusCode.Ok)
    assert(
      bodyText(methodFallback).contains("param-delete:me"),
      s"Method fallback from literal POST to param DELETE failed: ${bodyText(methodFallback)}"
    )

    val combined = run(router, requestWith(Method.PATCH, "/users/me/profile"))
    assertEquals(combined.status, StatusCode.MethodNotAllowed)
    assertEquals(allowMethods(combined), Set("GET", "HEAD", "POST", "DELETE"))

    val literalOnly = run(router, requestWith(Method.PATCH, "/users/me/settings"))
    assertEquals(literalOnly.status, StatusCode.MethodNotAllowed)
    assertEquals(allowMethods(literalOnly), Set("GET", "HEAD"))

    val missing = run(router, requestWith(Method.GET, "/users/me/unknown"))
    assertEquals(missing.status, StatusCode.NotFound)
    assert(bodyText(missing).contains("Not Found: /users/me/unknown"), s"Unexpected 404 body: ${bodyText(missing)}")
  }

  test("malformed escapes, invalid UTF-8, and encoded separators answer 400 without dispatch") {
    requireHostileMode()
    val counter = new AtomicInteger(0)
    val router = buildRouter(counter)(using ErrorSanitizer.production)

    val badPaths = List("/p/%ZZ", "/p/%", "/p/%2", "/p/%C3%28", "/p/%FF", "/p/a%2Fb", "/p/a%5Cb")
    badPaths.foreach { path =>
      val response = run(router, requestWith(Method.GET, path))
      assertEquals(response.status, StatusCode.BadRequest, s"Expected 400 for $path, got ${response.status}")
      assertProblemJson(response)
      val text = bodyText(response)
      assert(text.contains("\"in\":\"path\""), s"Missing path source for $path: $text")
      assert(text.contains("\"field\":\"name\""), s"Missing path field for $path: $text")
      assert(text.contains("\"detail\":\"Invalid path parameter\""), s"Missing generic detail for $path: $text")
      assert(!text.contains("\"actual\""), s"Raw actual leaked for $path: $text")
      assert(!text.contains("\"expected\""), s"Raw expected leaked for $path: $text")
    }
    assertEquals(counter.get(), 0, "Malformed path parameters must not dispatch the handler")

    val developmentCounter = new AtomicInteger(0)
    val developmentRouter = buildRouter(developmentCounter)(using ErrorSanitizer.development)

    val malformed = run(developmentRouter, requestWith(Method.GET, "/p/%ZZ"))
    assertEquals(malformed.status, StatusCode.BadRequest)
    val malformedBody = bodyText(malformed)
    assert(
      malformedBody.contains("Malformed percent-encoding in path parameter 'name'"),
      s"Missing malformed-escape detail: $malformedBody"
    )
    assert(malformedBody.contains("\"actual\":\"%ZZ\""), s"Missing malformed-escape actual: $malformedBody")

    val invalidUtf8 = run(developmentRouter, requestWith(Method.GET, "/p/%C3%28"))
    assertEquals(invalidUtf8.status, StatusCode.BadRequest)
    assert(
      bodyText(invalidUtf8).contains("Invalid UTF-8 percent-encoding in path parameter 'name'"),
      s"Missing invalid-UTF-8 detail: ${bodyText(invalidUtf8)}"
    )

    val separator = run(developmentRouter, requestWith(Method.GET, "/p/a%2Fb"))
    assertEquals(separator.status, StatusCode.BadRequest)
    assert(
      bodyText(separator).contains("Encoded path separator in path parameter 'name'"),
      s"Missing separator detail: ${bodyText(separator)}"
    )

    val backslash = run(developmentRouter, requestWith(Method.GET, "/p/a%5Cb"))
    assertEquals(backslash.status, StatusCode.BadRequest)
    assert(
      bodyText(backslash).contains("Encoded path separator in path parameter 'name'"),
      s"Missing backslash separator detail: ${bodyText(backslash)}"
    )

    assertEquals(developmentCounter.get(), 0, "Development rejections must not dispatch the handler")
  }

  test("plus stays literal in path parameters") {
    requireHostileMode()
    val counter = new AtomicInteger(0)
    val router = buildRouter(counter)(using ErrorSanitizer.production)

    val literalPlus = run(router, requestWith(Method.GET, "/p/a+b"))
    assertEquals(literalPlus.status, StatusCode.Ok)
    val literalText = bodyText(literalPlus)
    assert(literalText.contains("dispatched:a+b"), s"Plus was not kept literal: $literalText")
    assert(!literalText.contains("dispatched:a b"), s"Plus was decoded to a space: $literalText")

    val encodedPlus = run(router, requestWith(Method.GET, "/p/a%2Bb"))
    assertEquals(encodedPlus.status, StatusCode.Ok)
    assert(bodyText(encodedPlus).contains("dispatched:a+b"), s"Encoded plus failed: ${bodyText(encodedPlus)}")

    assertEquals(counter.get(), 2)
  }

  test("very long and many-segment paths answer bounded 404 without crash or dispatch") {
    requireHostileMode()
    val counter = new AtomicInteger(0)
    val router = buildRouter(counter)(using ErrorSanitizer.production)

    val longSingleSegment = "/" + "a" * 4096
    val manySegments = "/" + List.fill(1024)("seg").mkString("/")
    val manySegmentsUnderParam = "/p/" + List.fill(1024)("x").mkString("/")

    var i = 0
    while i < 10 do {
      List(longSingleSegment, manySegments, manySegmentsUnderParam).foreach { path =>
        val response = run(router, requestWith(Method.GET, path))
        assertEquals(
          response.status,
          StatusCode.NotFound,
          s"Expected 404 for long/many-segment path, got ${response.status}"
        )
        assert(bodyText(response).contains("Not Found"), s"Missing 404 body: ${bodyText(response)}")
      }
      i += 1
    }

    assertEquals(counter.get(), 0, "Long or many-segment non-matching paths must not dispatch the handler")
  }

  test("HEAD strips the response body while preserving Content-Length and Content-Type") {
    requireHostileMode()
    val counter = new AtomicInteger(0)
    val router = buildRouter(counter)(using ErrorSanitizer.production)

    val getResponse = run(router, requestWith(Method.GET, "/head-test"))
    assertEquals(getResponse.status, StatusCode.Ok)
    val getBody = bodyText(getResponse)
    assert(getBody.contains("head-body-payload"), s"Unexpected GET body: $getBody")
    val getBodyLength = getResponse.body.contentLength
    val getType = getResponse.headers.getFirst("Content-Type").map(_.value)
    assert(getBodyLength.exists(_ > 0L), s"GET body must have a positive contentLength: $getBodyLength")
    assert(getType.isDefined, "GET must carry a Content-Type")

    val headResponse = run(router, requestWith(Method.HEAD, "/head-test"))
    assertEquals(headResponse.status, StatusCode.Ok)
    assert(headResponse.body.isEmpty, s"HEAD response must strip the body: ${headResponse.body}")
    assertEquals(
      headResponse.headers.getFirst("Content-Length").map(_.value),
      getBodyLength.map(_.toString),
      "HEAD must preserve the GET Content-Length"
    )
    assertEquals(
      headResponse.headers.getFirst("Content-Type").map(_.value),
      getType,
      "HEAD must preserve the GET Content-Type"
    )
  }
}
