package org.ardaproject.melian.test

import munit.FunSuite

import org.ardaproject.eru.Eru
import org.ardaproject.eru.EruRuntime
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.websocket.WebSocketMessage
import org.ardaproject.melian.*
import org.ardaproject.melian.extraction.FormDecoder
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.{Decoder, Encoder, JsonDecoders}
import org.ardaproject.valar.Validator

import JsonDecoders.given

/** Tests for the test kit's own helpers: the form helper and the end-to-end websocket helper. */
class MelianTestKitSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  given Validator[String] with {
    def validate(a: String): org.ardaproject.valar.ValidationResult[String] =
      org.ardaproject.valar.ValidationResult.Valid(a)
  }

  import org.ardaproject.melian.router.SaratiBridge.given

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

  // --- postForm ---

  case class LoginForm(username: String, count: Int)

  given FormDecoder[LoginForm] = FormDecoder.derived
  given Validator[LoginForm] with {
    def validate(a: LoginForm): org.ardaproject.valar.ValidationResult[LoginForm] =
      org.ardaproject.valar.ValidationResult.Valid(a)
  }

  test("postForm percent-encodes fields and drives a Form route") {
    val handler: Form[LoginForm] => Eru[Nothing, Ok[String]] =
      (f: Form[LoginForm]) => Eru.succeed(Ok(s"${f.username}:${f.count}"))

    val router =
      org.ardaproject.melian.router.Router.builder.post("/login", handler).build.getOrElse(fail("build failed"))
    val response = MelianTestKit.postForm(router, "/login", "username" -> "a b&c=d", "count" -> "7")

    assertEquals(response.status, StatusCode.Ok)
    // The response body is JSON-encoded (quoted); contains verifies the round-trip of the
    // percent-encoded specials (&, =, and the form-space +).
    assert(bodyText(response).contains("a b&c=d:7"), s"Body: ${bodyText(response)}")
  }

  // --- JSON request helpers ---

  test("post, put, patch, and query send Content-Type application/json and drive a Json route") {
    val handler: Json[String] => Eru[Nothing, Ok[String]] =
      (s: Json[String]) => Eru.succeed(Ok(s"got:$s"))

    val router = org.ardaproject.melian.router.Router.builder
      .post("/json", handler)
      .put("/json", handler)
      .patch("/json", handler)
      .query("/json", handler)
      .build
      .getOrElse(fail("build failed"))

    val responses = List(
      ("post", MelianTestKit.post(router, "/json", "\"post\"")),
      ("put", MelianTestKit.put(router, "/json", "\"put\"")),
      ("patch", MelianTestKit.patch(router, "/json", "\"patch\"")),
      ("query", MelianTestKit.query(router, "/json", "\"query\""))
    )
    responses.foreach { case (label, response) =>
      assertEquals(response.status, StatusCode.Ok, s"$label response body: ${bodyText(response)}")
      assert(bodyText(response).contains(s"got:$label"), s"$label body: ${bodyText(response)}")
    }
  }

  test("JSON helpers keep a caller-supplied Content-Type header without adding a duplicate") {
    val handler: Json[String] => Eru[Nothing, Ok[String]] =
      (s: Json[String]) => Eru.succeed(Ok(s"got:$s"))

    val router = org.ardaproject.melian.router.Router.builder
      .post("/json", handler)
      .build
      .getOrElse(fail("build failed"))

    val accepted = MelianTestKit.post(
      router,
      "/json",
      "\"hi\"",
      headers = List("content-type" -> "application/json")
    )
    assertEquals(accepted.status, StatusCode.Ok, s"Body: ${bodyText(accepted)}")

    val rejected = MelianTestKit.post(
      router,
      "/json",
      "\"hi\"",
      headers = List("content-type" -> "text/plain")
    )
    assertEquals(rejected.status, StatusCode.UnsupportedMediaType, s"Body: ${bodyText(rejected)}")
  }

  // --- websocket helper ---

  case class ClientMsg(text: String)
  case class ServerMsg(reply: String)

  given Decoder[JsonValue, ClientMsg] = Decoder.derived
  given Validator[ClientMsg] = Validator.derive
  given Encoder[ServerMsg, JsonValue] = Encoder.derived
  given Decoder[JsonValue, ServerMsg] = Decoder.derived

  test("the websocket helper drives a compiled route over a real socket") {
    val handler: Path[String] => WebSocketEndpoint[ClientMsg, ServerMsg] =
      (room: Path[String]) =>
        session =>
          for {
            msg <- session.receive()
            _ <- session.send(ServerMsg(s"[$room] ${msg.text}"))
            _ <- session.close()
          } yield ()

    val router = org.ardaproject.melian.router.Router.builder
      .websocket("/ws/:room", handler)
      .build
      .getOrElse(
        fail("build failed")
      )

    val program = MelianTestKit.websocket(router, "/ws/lobby") { conn =>
      for {
        _ <- conn.sendText("""{"text":"hi"}""")
        received <- conn.receive()
      } yield received
    }

    val received = program.attempt.unsafeRunSync() match {
      case org.ardaproject.eru.Result.Success(message) => message
      case org.ardaproject.eru.Result.Failure(e) => fail(s"Websocket helper failed: $e")
    }

    val reply = received match {
      case WebSocketMessage.Text(json) =>
        org.ardaproject.rumil.parsers.json.parseJson(json) match {
          case org.ardaproject.rumil.core.Result.Success(value, _) =>
            summon[Decoder[JsonValue, ServerMsg]].decode(value) match {
              case org.ardaproject.sarati.Result.Success(parsed, _) => parsed
              case other => fail(s"Could not decode the server reply: $other")
            }
          case other => fail(s"Server reply was not JSON: $other")
        }
      case other => fail(s"Expected text, got: $other")
    }

    assertEquals(reply, ServerMsg("[lobby] hi"))
  }
}
