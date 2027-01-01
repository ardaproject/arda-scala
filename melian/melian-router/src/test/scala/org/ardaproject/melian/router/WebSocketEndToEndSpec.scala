package org.ardaproject.melian.router

import munit.FunSuite

import org.ardaproject.eru.EruRuntime
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.client.{WebSocketClient, WebSocketClientConfig}
import org.ardaproject.eru.http.server.{HttpServer, HttpServerConfig}
import org.ardaproject.eru.http.websocket.{WebSocketError, WebSocketMessage}
import org.ardaproject.melian.*
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.{Decoder, Encoder, JsonDecoders, JsonEncoders}
import org.ardaproject.valar.Validator

import JsonDecoders.given
import JsonEncoders.given

/** End-to-end WebSocket coverage over a real socket: a compiled `websocket` route served by a live
  * `HttpServer`, exercised with eru-http's own client. This is the integration counterpart to
  * [[WebSocketRouteSpec]]'s dispatch and fake-transport tests — no seams, the actual upgrade path
  * including the pending-handler handoff to `NativeHttpServer`.
  */
class WebSocketEndToEndSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  case class ClientMsg(text: String)
  case class ServerMsg(reply: String)

  given Decoder[JsonValue, ClientMsg] = Decoder.derived
  given Validator[ClientMsg] = Validator.derive
  given Encoder[ServerMsg, JsonValue] = Encoder.derived
  given Decoder[JsonValue, ServerMsg] = Decoder.derived

  case class DepthMsg(accepted: Boolean)

  given Decoder[JsonValue, DepthMsg] = new Decoder[JsonValue, DepthMsg] {
    def decode(
      value: JsonValue
    ): org.ardaproject.sarati.Result[org.ardaproject.sarati.DecodeError, DepthMsg] =
      org.ardaproject.sarati.Result.Success(DepthMsg(accepted = true), 0)
  }

  given Validator[DepthMsg] with {
    def validate(a: DepthMsg): org.ardaproject.valar.ValidationResult[DepthMsg] =
      org.ardaproject.valar.ValidationResult.Valid(a)
  }

  case class GuardedMsg(text: String)

  given Decoder[JsonValue, GuardedMsg] = Decoder.derived

  given Validator[GuardedMsg] with {
    def validate(a: GuardedMsg): org.ardaproject.valar.ValidationResult[GuardedMsg] =
      if a.text.isEmpty then
        org.ardaproject.valar.ValidationResult.Invalid(
          Vector(
            org.ardaproject.valar.ValidationErrors.ValidationError(
              message = "text must not be empty",
              fieldPath = List("text")
            )
          )
        )
      else org.ardaproject.valar.ValidationResult.Valid(a)
  }

  test("a compiled websocket route echoes through the typed session over a real socket") {
    val handler: Path[String] => WebSocketEndpoint[ClientMsg, ServerMsg] =
      (sessionId: Path[String]) =>
        session =>
          for {
            msg <- session.receive()
            _ <- session.send(ServerMsg(s"$sessionId:${msg.text}"))
            _ <- session.close()
          } yield ()

    val router = Router.builder.websocket("/ws/:sessionId", handler).build.getOrElse(fail("build failed"))

    val program = HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(router.toHandler) { server =>
      for {
        address <- server.start
        uri <- Uri
          .parse(s"ws://${address.host}:${address.port}/ws/room-7")
          .mapError(e => HttpError.InvalidUri(e): HttpError)
        received <- WebSocketClient
          .scoped(uri, WebSocketClientConfig.default, Headers.empty) { conn =>
            for {
              _ <- conn.sendText("""{"text":"hello"}""")
              received <- conn.receive()
            } yield received
          }
          .mapError {
            case e: org.ardaproject.eru.http.websocket.WebSocketError =>
              HttpError.ProtocolError(e.toString, "WebSocket e2e"): HttpError
            case e: HttpError => e
          }
      } yield received
    }

    val received = program.attempt.unsafeRunSync() match {
      case org.ardaproject.eru.Result.Success(message) => message
      case org.ardaproject.eru.Result.Failure(e) => fail(s"E2E WebSocket round-trip failed: $e")
    }

    val text = received match {
      case WebSocketMessage.Text(json) => json
      case other => fail(s"Expected a text message, got: $other")
    }

    val decoded = org.ardaproject.rumil.parsers.json.parseJson(text) match {
      case org.ardaproject.rumil.core.Result.Success(json, _) =>
        summon[Decoder[JsonValue, ServerMsg]].decode(json) match {
          case org.ardaproject.sarati.Result.Success(parsed, _) => parsed
          case other => fail(s"Could not decode the server reply: $other")
        }
      case other => fail(s"Server reply was not JSON: $other")
    }

    assertEquals(decoded, ServerMsg("room-7:hello"))
  }

  private def nestedJsonArray(n: Int): String = "[" * n + "1" + "]" * n

  private def runDepthMessage(router: Router, message: String): Either[String, String] = {
    val program = HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(router.toHandler) { server =>
      for {
        address <- server.start
        uri <- Uri
          .parse(s"ws://${address.host}:${address.port}/ws/deep/test")
          .mapError(e => HttpError.InvalidUri(e): HttpError)
        received <- WebSocketClient
          .scoped(uri, WebSocketClientConfig.default, Headers.empty) { conn =>
            for {
              _ <- conn.sendText(message)
              received <- conn.receive()
            } yield received
          }
          .mapError {
            case e: WebSocketError =>
              HttpError.ProtocolError(e.errorMessage, "WebSocket depth test"): HttpError
            case e: HttpError => e
          }
      } yield received
    }

    program.attempt.unsafeRunSync() match {
      case org.ardaproject.eru.Result.Success(received) =>
        received match {
          case WebSocketMessage.Text(json) => Right(json)
          case other => Left(s"unexpected message: $other")
        }
      case org.ardaproject.eru.Result.Failure(error) => Left(error.toString)
    }
  }

  test("a compiled websocket route enforces the 64-level inbound JSON depth guard") {
    val handler: Path[String] => WebSocketEndpoint[DepthMsg, ServerMsg] =
      (_: Path[String]) =>
        session =>
          for {
            msg <- session.receive()
            _ <- session.send(ServerMsg(s"accepted:${msg.accepted}"))
            _ <- session.close()
          } yield ()

    val router = Router.builder.websocket("/ws/deep/:tag", handler).build.getOrElse(fail("build failed"))

    val accepted = runDepthMessage(router, nestedJsonArray(64))
    accepted match {
      case Right(text) => assert(text.contains("accepted:true"), s"64-level message was not accepted: $text")
      case Left(error) => fail(s"64-level message should be accepted, got: $error")
    }

    val rejected65 = runDepthMessage(router, nestedJsonArray(65))
    assert(rejected65.isLeft, s"65-level message should be rejected, got: $rejected65")
    rejected65 match {
      case Left(error) =>
        assert(error.contains("1003"), s"Expected close code 1003, got: $error")
        assert(error.contains("nesting depth exceeds limit of 64"), s"Expected depth detail, got: $error")
        assert(error.contains("decode failed"), s"Expected decode failure detail, got: $error")
        assert(!error.contains("validation failed"), s"Expected depth rejection, got: $error")
      case Right(value) => fail(s"Expected rejection, got: $value")
    }

    val rejected15000 = runDepthMessage(router, nestedJsonArray(15000))
    assert(rejected15000.isLeft, s"15,000-level message should be rejected, got: $rejected15000")
    rejected15000 match {
      case Left(error) =>
        assert(error.contains("1003"), s"Expected close code 1003, got: $error")
        assert(error.contains("nesting depth exceeds limit of 64"), s"Expected depth detail, got: $error")
        assert(error.contains("decode failed"), s"Expected decode failure detail, got: $error")
      case Right(value) => fail(s"Expected rejection, got: $value")
    }
  }

  private def runSingleMessage(router: Router, path: String, message: String): Either[String, String] = {
    val program = HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(router.toHandler) { server =>
      for {
        address <- server.start
        uri <- Uri
          .parse(s"ws://${address.host}:${address.port}$path")
          .mapError(e => HttpError.InvalidUri(e): HttpError)
        received <- WebSocketClient
          .scoped(uri, WebSocketClientConfig.default, Headers.empty) { conn =>
            for {
              _ <- conn.sendText(message)
              received <- conn.receive()
            } yield received
          }
          .mapError {
            case e: WebSocketError =>
              HttpError.ProtocolError(e.errorMessage, "WebSocket rejection test"): HttpError
            case e: HttpError => e
          }
      } yield received
    }

    program.attempt.unsafeRunSync() match {
      case org.ardaproject.eru.Result.Success(received) =>
        received match {
          case WebSocketMessage.Text(json) => Right(json)
          case other => Left(s"unexpected message: $other")
        }
      case org.ardaproject.eru.Result.Failure(error) => Left(error.toString)
    }
  }

  test("a compiled websocket route closes 1003 on malformed JSON") {
    val handler: Path[String] => WebSocketEndpoint[ClientMsg, ServerMsg] =
      (_: Path[String]) =>
        session =>
          for {
            _ <- session.receive()
            _ <- session.close()
          } yield ()

    val router = Router.builder.websocket("/ws/malformed/:tag", handler).build.getOrElse(fail("build failed"))

    val result = runSingleMessage(router, "/ws/malformed/test", "{not json")
    result match {
      case Left(error) =>
        assert(error.contains("1003"), s"Expected close code 1003, got: $error")
        assert(error.contains("parse failed"), s"Expected macro-generated parse detail, got: $error")
        assert(!error.contains("validation failed"), s"Expected a parse failure, got: $error")
      case Right(value) => fail(s"Expected rejection, got: $value")
    }
  }

  test("a compiled websocket route closes 1003 on validation failure") {
    val handler: Path[String] => WebSocketEndpoint[GuardedMsg, ServerMsg] =
      (_: Path[String]) =>
        session =>
          for {
            _ <- session.receive()
            _ <- session.close()
          } yield ()

    val router = Router.builder.websocket("/ws/guarded/:tag", handler).build.getOrElse(fail("build failed"))

    val result = runSingleMessage(router, "/ws/guarded/test", """{"text":""}""")
    result match {
      case Left(error) =>
        assert(error.contains("1003"), s"Expected close code 1003, got: $error")
        assert(error.contains("validation failed"), s"Expected macro-generated validation detail, got: $error")
        assert(error.contains("text must not be empty"), s"Expected field validation detail, got: $error")
        assert(!error.contains("parse failed"), s"Expected a validation failure, got: $error")
        assert(!error.contains("decode failed"), s"Expected a validation failure, got: $error")
      case Right(value) => fail(s"Expected rejection, got: $value")
    }
  }
}
