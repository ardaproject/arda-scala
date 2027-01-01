package org.ardaproject.melian.router

import munit.FunSuite

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*
import org.ardaproject.melian.*
import org.ardaproject.rumil.core.Result as RumilResult
import org.ardaproject.rumil.parsers.json.parseJson
import org.ardaproject.rumil.parsers.xml.parseXml
import org.ardaproject.rumil.parsers.yaml.parseYaml
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.ast.xml.XmlNode
import org.ardaproject.sarati.ast.yaml.YamlValue
import org.ardaproject.sarati.codec.{Decoder, Encoder}
import org.ardaproject.sarati.{DecodeError, Result as SaratiResult}
import org.ardaproject.valar.{ValidationResult, Validator}

/** Shared 64-level nesting guard across JSON, XML, YAML request bodies and inbound WebSocket
  * messages (audit v2 M6).
  */
class DepthGuardSpec extends FunSuite {

  import SaratiBridge.given

  case class Payload(accepted: Boolean)

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  given jsonDecoder: Decoder[JsonValue, Payload] = new Decoder[JsonValue, Payload] {
    def decode(value: JsonValue): SaratiResult[DecodeError, Payload] =
      SaratiResult.Success(Payload(accepted = true), 0)
  }

  given xmlDecoder: Decoder[XmlNode, Payload] = new Decoder[XmlNode, Payload] {
    def decode(value: XmlNode): SaratiResult[DecodeError, Payload] =
      SaratiResult.Success(Payload(accepted = true), 0)
  }

  given yamlDecoder: Decoder[YamlValue, Payload] = new Decoder[YamlValue, Payload] {
    def decode(value: YamlValue): SaratiResult[DecodeError, Payload] =
      SaratiResult.Success(Payload(accepted = true), 0)
  }

  given CodedDecoder[Payload] = CodedDecoder.fromDecoders(jsonDecoder, xmlDecoder, yamlDecoder)

  given Validator[Payload] with {
    def validate(a: Payload): ValidationResult[Payload] = ValidationResult.Valid(a)
  }

  private def nestedJsonArray(n: Int): String = "[" * n + "1" + "]" * n

  private def nestedJsonObject(n: Int): String = """{"a":""" * n + "1" + "}" * n

  private def nestedXml(n: Int): String = "<a>" * n + "x" + "</a>" * n

  private def nestedYamlSequence(n: Int): String = "[" * n + "1" + "]" * n

  private def nestedYamlMapping(n: Int): String = "{a: " * n + "1" + "}" * n

  private def parsedJson(text: String): JsonValue = parseJson(text) match {
    case RumilResult.Success(value, _) => value
    case RumilResult.Partial(value, _, _) => value
    case RumilResult.Failure(errors, _) => fail(s"JSON parse failed: $errors")
  }

  private def parsedXml(text: String): XmlNode = parseXml(text) match {
    case RumilResult.Success(doc, _) => doc.root
    case RumilResult.Partial(doc, _, _) => doc.root
    case RumilResult.Failure(errors, _) => fail(s"XML parse failed: $errors")
  }

  private def parsedYaml(text: String): YamlValue = parseYaml(text) match {
    case RumilResult.Success(doc, _) => doc.root
    case RumilResult.Partial(doc, _, _) => doc.root
    case RumilResult.Failure(errors, _) => fail(s"YAML parse failed: $errors")
  }

  private def run(
    handler: Request[Body] => Eru[HttpError, Response[Body]],
    request: Request[Body]
  ): Response[Body] =
    handler(request).unsafeRunSync()

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

  private def requestWith(path: String, body: Body, contentType: String): Request[Body] = {
    val base = Request(
      method = Method.POST,
      uri = Uri.http("localhost", path = path),
      headers = Headers.empty,
      body = body
    )
    base.addHeader("Content-Type", contentType).unsafeRunSync()
  }

  private def assertAccepted(response: Response[Body]): Unit = {
    assertEquals(response.status, StatusCode.Ok, s"Expected 200, body=${bodyText(response)}")
    assert(bodyText(response).contains("ok"), s"Expected handler response body, got: ${bodyText(response)}")
  }

  private def assertDepthRejected(response: Response[Body]): Unit = {
    assertEquals(response.status, StatusCode.BadRequest, s"Expected 400, body=${bodyText(response)}")
    assertEquals(
      response.body.mediaType.map(_.value),
      Some("application/problem+json"),
      s"Expected application/problem+json, got: ${response.body.mediaType}"
    )
    val text = bodyText(response)
    assert(text.contains("nesting depth exceeds limit of 64"), s"Expected depth detail, got: $text")
    assert(text.contains("\"stage\":\"decode\""), s"Expected decode stage entry, got: $text")
  }

  private def jsonRouter(): Router =
    Router.builder
      .post("/json", (p: Json[Payload]) => Eru.succeed(Ok(s"ok:${p.accepted}")): Eru[Nothing, Ok[String]])
      .build(using ErrorSanitizer.development)
      .getOrElse(fail("build failed"))

  private def codedRouter(): Router =
    Router.builder
      .post("/coded", (p: Coded[Payload]) => Eru.succeed(Ok(s"ok:${p.accepted}")): Eru[Nothing, Ok[String]])
      .build(using ErrorSanitizer.development)
      .getOrElse(fail("build failed"))

  // --- Guard boundary unit tests ---

  test("DepthGuard JSON array boundary: 64 accepted, 65 rejected") {
    assert(!DepthGuard.exceedsJson(parsedJson(nestedJsonArray(64))))
    assert(DepthGuard.exceedsJson(parsedJson(nestedJsonArray(65))))
  }

  test("DepthGuard JSON object boundary: 64 accepted, 65 rejected") {
    assert(!DepthGuard.exceedsJson(parsedJson(nestedJsonObject(64))))
    assert(DepthGuard.exceedsJson(parsedJson(nestedJsonObject(65))))
  }

  test("DepthGuard XML element boundary: 64 accepted, 65 rejected") {
    assert(!DepthGuard.exceedsXml(parsedXml(nestedXml(64))))
    assert(DepthGuard.exceedsXml(parsedXml(nestedXml(65))))
  }

  test("DepthGuard YAML sequence and mapping boundary: 64 accepted, 65 rejected") {
    assert(!DepthGuard.exceedsYaml(parsedYaml(nestedYamlSequence(64))))
    assert(DepthGuard.exceedsYaml(parsedYaml(nestedYamlSequence(65))))
    assert(!DepthGuard.exceedsYaml(parsedYaml(nestedYamlMapping(64))))
    assert(DepthGuard.exceedsYaml(parsedYaml(nestedYamlMapping(65))))
  }

  test("DepthGuard container semantics: empty containers count 1 and scalars count 0") {
    assert(!DepthGuard.exceedsJson(parsedJson("[]")))
    assert(!DepthGuard.exceedsJson(parsedJson("{}")))
    assert(!DepthGuard.exceedsJson(parsedJson("1")))
    assert(!DepthGuard.exceedsXml(parsedXml("<a/>")))
    assert(!DepthGuard.exceedsYaml(parsedYaml("[]")))
    assert(!DepthGuard.exceedsYaml(parsedYaml("{}")))
    assert(!DepthGuard.exceedsYaml(parsedYaml("1")))
  }

  // --- HTTP Json[A] ---

  test("Json[A] request body accepts depth 64 and rejects depth 65") {
    val router = jsonRouter()
    val accepted = run(
      router.toHandler,
      requestWith("/json", Body.text(nestedJsonArray(64), MediaType.applicationJson), "application/json")
    )
    assertAccepted(accepted)

    val rejected = run(
      router.toHandler,
      requestWith("/json", Body.text(nestedJsonArray(65), MediaType.applicationJson), "application/json")
    )
    assertDepthRejected(rejected)
  }

  test("Json[A] request body rejects depth 15,000 with a typed 400 and no StackOverflowError") {
    val router = jsonRouter()
    val response = run(
      router.toHandler,
      requestWith("/json", Body.text(nestedJsonArray(15000), MediaType.applicationJson), "application/json")
    )
    assertDepthRejected(response)
  }

  // --- HTTP Coded[A] ---

  test("Coded[A] JSON body accepts depth 64 and rejects depths 65 and 15,000") {
    val router = codedRouter()

    val accepted = run(
      router.toHandler,
      requestWith("/coded", Body.text(nestedJsonArray(64), MediaType.applicationJson), "application/json")
    )
    assertAccepted(accepted)

    val rejected65 = run(
      router.toHandler,
      requestWith("/coded", Body.text(nestedJsonArray(65), MediaType.applicationJson), "application/json")
    )
    assertDepthRejected(rejected65)

    val rejected15000 = run(
      router.toHandler,
      requestWith("/coded", Body.text(nestedJsonArray(15000), MediaType.applicationJson), "application/json")
    )
    assertDepthRejected(rejected15000)
  }

  test("Coded[A] XML body accepts depth 64 and rejects depths 65 and 15,000") {
    val router = codedRouter()

    val accepted = run(
      router.toHandler,
      requestWith("/coded", Body.text(nestedXml(64), MediaType.applicationXml), "application/xml")
    )
    assertAccepted(accepted)

    val rejected65 = run(
      router.toHandler,
      requestWith("/coded", Body.text(nestedXml(65), MediaType.applicationXml), "application/xml")
    )
    assertDepthRejected(rejected65)

    val rejected15000 = run(
      router.toHandler,
      requestWith("/coded", Body.text(nestedXml(15000), MediaType.applicationXml), "application/xml")
    )
    assertDepthRejected(rejected15000)
  }

  test("Coded[A] YAML body accepts depth 64 and rejects depths 65 and 15,000") {
    val router = codedRouter()

    val accepted = run(
      router.toHandler,
      requestWith(
        "/coded",
        Body.text(nestedYamlSequence(64), MediaType("application", "yaml")),
        "application/yaml"
      )
    )
    assertAccepted(accepted)

    val rejected65 = run(
      router.toHandler,
      requestWith(
        "/coded",
        Body.text(nestedYamlSequence(65), MediaType("application", "yaml")),
        "application/yaml"
      )
    )
    assertDepthRejected(rejected65)

    val rejected15000 = run(
      router.toHandler,
      requestWith(
        "/coded",
        Body.text(nestedYamlSequence(15000), MediaType("application", "yaml")),
        "application/yaml"
      )
    )
    assertDepthRejected(rejected15000)
  }
}
