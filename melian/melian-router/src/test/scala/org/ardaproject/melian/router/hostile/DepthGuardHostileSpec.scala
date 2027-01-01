package org.ardaproject.melian.router.hostile

import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.client.{WebSocketClient, WebSocketClientConfig}
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.eru.http.server.{HttpServer, HttpServerConfig, ServerAddress}
import org.ardaproject.eru.http.websocket.WebSocketMessage
import org.ardaproject.eru.{Eru, EruRuntime, Result as EruResult}
import org.ardaproject.melian.*
import org.ardaproject.melian.router.{CodedDecoder, Router, SaratiBridge}
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.ast.xml.XmlNode
import org.ardaproject.sarati.ast.yaml.YamlValue
import org.ardaproject.sarati.codec.{Decoder, Encoder}
import org.ardaproject.valar.{ValidationResult, Validator}

class DepthGuardHostileSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  import SaratiBridge.given

  case class Payload(accepted: Boolean)

  given jsonDecoder: Decoder[JsonValue, Payload] = new Decoder[JsonValue, Payload] {
    def decode(
      value: JsonValue
    ): org.ardaproject.sarati.Result[org.ardaproject.sarati.DecodeError, Payload] = {
      val _ = value
      org.ardaproject.sarati.Result.Success(Payload(accepted = true), 0)
    }
  }

  given xmlDecoder: Decoder[XmlNode, Payload] = new Decoder[XmlNode, Payload] {
    def decode(
      value: XmlNode
    ): org.ardaproject.sarati.Result[org.ardaproject.sarati.DecodeError, Payload] = {
      val _ = value
      org.ardaproject.sarati.Result.Success(Payload(accepted = true), 0)
    }
  }

  given yamlDecoder: Decoder[YamlValue, Payload] = new Decoder[YamlValue, Payload] {
    def decode(
      value: YamlValue
    ): org.ardaproject.sarati.Result[org.ardaproject.sarati.DecodeError, Payload] = {
      val _ = value
      org.ardaproject.sarati.Result.Success(Payload(accepted = true), 0)
    }
  }

  given CodedDecoder[Payload] = CodedDecoder.fromDecoders(jsonDecoder, xmlDecoder, yamlDecoder)

  given Validator[Payload] with {
    def validate(a: Payload): ValidationResult[Payload] = ValidationResult.Valid(a)
  }

  private val jsonRoute: Json[Payload] => Eru[Nothing, Ok[String]] =
    (p: Json[Payload]) => Eru.succeed(Ok(s"ok:${p.accepted}"))

  private val codedRoute: Coded[Payload] => Eru[Nothing, Ok[String]] =
    (p: Coded[Payload]) => Eru.succeed(Ok(s"ok:${p.accepted}"))

  private val wsRoute: Path[String] => WebSocketEndpoint[Payload, String] =
    (_: Path[String]) =>
      (session: WebSocketSession[Payload, String]) =>
        for {
          msg <- session.receive()
          _ <- session.send(if msg.accepted then "accepted:true" else "accepted:false")
          _ <- session.close()
        } yield ()

  private lazy val router: Router =
    Router.builder
      .post("/json", jsonRoute)
      .post("/coded", codedRoute)
      .websocket("/ws/deep/:tag", wsRoute)
      .build(using ErrorSanitizer.development)
      .getOrElse(fail("router build failed"))

  private def nested(open: String, levels: Int, leaf: String, close: String): String = {
    val builder = new StringBuilder(open.length * levels + leaf.length + close.length * levels)
    var i = 0
    while i < levels do {
      builder.append(open)
      i += 1
    }
    builder.append(leaf)
    i = 0
    while i < levels do {
      builder.append(close)
      i += 1
    }
    builder.toString
  }

  private def nestedJson(levels: Int): String = nested("[", levels, "1", "]")

  private def nestedXml(levels: Int): String = nested("<a>", levels, "x", "</a>")

  private def nestedYaml(levels: Int): String = nested("[", levels, "1", "]")

  private def requestWith(path: String, body: Body, contentType: String): Request[Body] = {
    val base = Request(
      method = Method.POST,
      uri = Uri.http("localhost", path = path),
      headers = Headers.empty,
      body = body
    )
    base.addHeader("Content-Type", contentType).unsafeRunSync()
  }

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

  private def runDeep(
    request: Request[Body]
  ): Response[Body] =
    try router.toHandler(request).unsafeRunSync()
    catch {
      case _: StackOverflowError =>
        fail("Deep payload escaped as StackOverflowError")
      case error: Throwable =>
        fail(s"Deep payload escaped as ${error.getClass.getName}: ${error.getMessage}")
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
    assert(text.contains("\"stage\":\"decode\""), s"Expected decode stage, got: $text")
    assert(!text.contains("Internal Server Error"), s"Unexpected 500 body: $text")
  }

  private def assertAccepted(response: Response[Body]): Unit = {
    assertEquals(response.status, StatusCode.Ok, s"Expected 200, body=${bodyText(response)}")
    assert(bodyText(response).contains("ok:true"), s"Expected accepted handler body, got: ${bodyText(response)}")
  }

  private def wsAttempt(
    address: ServerAddress,
    path: String,
    message: String
  ): Eru[HttpError, Either[String, String]] =
    for {
      uri <- Uri
        .parse(s"ws://${address.host}:${address.port}$path")
        .mapError(e => HttpError.InvalidUri(e): HttpError)
      result <- WebSocketClient
        .scoped(uri, WebSocketClientConfig.default, Headers.empty) { conn =>
          for {
            _ <- conn.sendText(message)
            received <- conn.receive().attempt
          } yield received
        }
        .attempt
        .map {
          case EruResult.Success(EruResult.Success(WebSocketMessage.Text(text))) => Right(text)
          case EruResult.Success(EruResult.Success(other)) => Left(s"unexpected message: $other")
          case EruResult.Success(EruResult.Failure(error)) => Left(error.toString)
          case EruResult.Failure(error) => Left(error.toString)
        }
    } yield result

  test("15,000-level JSON, XML, and YAML payloads answer typed 400 problem+json") {
    requireHostileMode()

    val json = runDeep(
      requestWith("/json", Body.text(nestedJson(15000), MediaType.applicationJson), "application/json")
    )
    assertDepthRejected(json)

    val jsonCoded = runDeep(
      requestWith("/coded", Body.text(nestedJson(15000), MediaType.applicationJson), "application/json")
    )
    assertDepthRejected(jsonCoded)

    val xml = runDeep(
      requestWith("/coded", Body.text(nestedXml(15000), MediaType.applicationXml), "application/xml")
    )
    assertDepthRejected(xml)

    val yaml = runDeep(
      requestWith(
        "/coded",
        Body.text(nestedYaml(15000), MediaType("application", "yaml")),
        "application/yaml"
      )
    )
    assertDepthRejected(yaml)
  }

  test("64-level JSON, XML, and YAML controls succeed") {
    requireHostileMode()

    assertAccepted(
      runDeep(requestWith("/json", Body.text(nestedJson(64), MediaType.applicationJson), "application/json"))
    )
    assertAccepted(
      runDeep(requestWith("/coded", Body.text(nestedXml(64), MediaType.applicationXml), "application/xml"))
    )
    assertAccepted(
      runDeep(
        requestWith(
          "/coded",
          Body.text(nestedYaml(64), MediaType("application", "yaml")),
          "application/yaml"
        )
      )
    )
  }

  test("15,000-level WebSocket message closes 1003 and a valid control still succeeds") {
    requireHostileMode()

    val program = HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(router.toHandler) { server =>
      for {
        address <- server.start
        accepted <- wsAttempt(address, "/ws/deep/test", nestedJson(64))
        rejected <- wsAttempt(address, "/ws/deep/test", nestedJson(15000))
        after <- wsAttempt(address, "/ws/deep/test", nestedJson(64))
      } yield (accepted, rejected, after)
    }

    program.attempt.unsafeRunSync() match {
      case EruResult.Success((accepted, rejected, after)) =>
        accepted match {
          case Right(text) => assert(text.contains("accepted:true"), s"64-level control failed: $text")
          case Left(error) => fail(s"64-level control rejected: $error")
        }
        rejected match {
          case Left(error) =>
            assert(error.contains("1003"), s"Expected close code 1003, got: $error")
            assert(error.contains("nesting depth exceeds limit of 64"), s"Expected depth detail, got: $error")
            assert(error.contains("decode failed"), s"Expected decode failure detail, got: $error")
            assert(!error.contains("validation failed"), s"Expected depth rejection, got: $error")
          case Right(value) => fail(s"15,000-level message was not rejected: $value")
        }
        after match {
          case Right(text) =>
            assert(text.contains("accepted:true"), s"Control after rejection failed: $text")
          case Left(error) => fail(s"Server did not recover after deep rejection: $error")
        }
      case EruResult.Failure(error) => fail(s"Deep WebSocket test failed: $error")
    }
  }

  test("repeated deep requests stay within ResourceSnapshot bounds") {
    requireHostileMode()

    val deepJson = nestedJson(15000)
    val deepXml = nestedXml(15000)
    val deepYaml = nestedYaml(15000)

    // Warmup so JIT and parser allocations settle before the baseline snapshot.
    val _ = runDeep(requestWith("/json", Body.text(deepJson, MediaType.applicationJson), "application/json"))
    val _ = runDeep(requestWith("/coded", Body.text(deepXml, MediaType.applicationXml), "application/xml"))

    val program = HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(router.toHandler) { server =>
      for {
        address <- server.start
        warmupWs <- wsAttempt(address, "/ws/deep/test", deepJson)
        _ = assert(warmupWs.isLeft, "Warmup deep WebSocket message should be rejected")
        before = ResourceSnapshot.capture()
        _ <- Eru.succeed {
          var i = 0
          while i < 10 do {
            val _ = runDeep(
              requestWith("/json", Body.text(deepJson, MediaType.applicationJson), "application/json")
            )
            val _ = runDeep(requestWith("/coded", Body.text(deepXml, MediaType.applicationXml), "application/xml"))
            val _ = runDeep(
              requestWith(
                "/coded",
                Body.text(deepYaml, MediaType("application", "yaml")),
                "application/yaml"
              )
            )
            i += 1
          }
        }
        wsResults <- Eru
          .foreach((0 until 4).toList) { _ =>
            wsAttempt(address, "/ws/deep/test", deepJson)
          }
        after = ResourceSnapshot.capture()
      } yield (before, after, wsResults)
    }

    program.attempt.unsafeRunSync() match {
      case EruResult.Success((before, after, wsResults)) =>
        assert(wsResults.forall(_.isLeft), "Every repeated deep WebSocket message should be rejected")
        val delta = after.minus(before)
        val heapMb = delta.heapUsedBytes / (1024 * 1024)
        assert(heapMb < 50L, s"Retained heap delta ${heapMb}MB exceeded 50MB bound: $delta")
        assert(delta.threadCount <= 8, s"Thread delta exceeded bound: $delta")
        if ResourceSnapshot.fdCountSupported then
          assert(delta.openFileDescriptors <= 8L, s"FD delta exceeded bound: $delta")
      case EruResult.Failure(error) => fail(s"Deep resource test failed: $error")
    }
  }
}
