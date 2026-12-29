package org.ardaproject.eru.http.client

import munit.FunSuite

import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.client.TestHelpers.*
import org.ardaproject.eru.http.server.{HttpServer, HttpServerConfig, RequestHandler}
import org.ardaproject.eru.prelude.*

/** HTTP/1.1 client trailer parsing and request-trailer rejection tests. */
class Http1TrailerClientSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private def parseUri(url: String): Eru[HttpError, Uri] =
    Uri
      .parse(url)
      .mapError(error => HttpError.InvalidRequest(InvalidRequest(s"Invalid URI: ${error.reason}", error.rfc)))

  private def withRawServer[A](handler: (RawRequest, RawExchange) => Unit)(use: RawServer => A): A = {
    val server = new RawServer(handler)
    try {
      val result = use(server)
      server.assertHealthy()
      result
    } finally server.close()
  }

  test("end-to-end HTTP/1.1 server trailers are parsed and the body is intact") {
    val handler: RequestHandler = _ =>
      Eru.succeed(
        Response.ok(
          Body.StreamWithTrailers(
            Eru.succeed(ChunkStream.fromString("hello")),
            None,
            None,
            Eru.succeed(List("X-Checksum" -> "abc", "X-Trace" -> "1"))
          )
        )
      )

    val response = HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        server.start.flatMap { address =>
          HttpClient.scoped(HttpClientConfig.default) { client =>
            for {
              target <- parseUri(s"http://${address.host}:${address.port}/")
              response <- client.send(Request.get(target))
            } yield response
          }
        }
      }
      .assertSuccess

    assertEquals(response.status, StatusCode.Ok)
    assertEquals(response.body.asString(Charset.UTF8), "hello")
  }

  test("HTTP/1.1 client accepts chunked response trailers with the body intact and reuses the connection") {
    withRawServer { (_, exchange) =>
      exchange.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")
      exchange.writeChunk("hello")
      exchange.write("0\r\nX-Checksum: abc\r\nX-Trace: 1\r\n\r\n")
    } { server =>
      val result = HttpClient
        .scoped(HttpClientConfig.default) { client =>
          for {
            target <- parseUri(s"http://localhost:${server.port}/")
            first <- client.send(Request.get(target)).attempt
            second <- client.send(Request.get(target)).attempt
          } yield (first, second)
        }
        .assertSuccess

      List(result._1, result._2).foreach {
        case Result.Success(response) =>
          assertEquals(response.status, StatusCode.Ok)
          assertEquals(response.body.asString(Charset.UTF8), "hello")
        case Result.Failure(error) => fail(s"expected trailer response to parse, got $error")
      }
      assertEquals(server.connections, 1, "clean trailer consumption should release the connection for reuse")
      assertEquals(server.requests, 2)
    }
  }

  test(
    "HTTP/1.1 client rejects forbidden, oversized, and 65-field trailers with InvalidRequest and removes the connection"
  ) {
    val cases = List(
      "forbidden" -> "Content-Length: 1\r\n",
      "oversized" -> (1 to 20).map(i => s"X-T$i: ${"a" * 500}\r\n").mkString,
      "65 fields" -> (1 to 65).map(i => s"X-T$i: v\r\n").mkString
    )

    cases.foreach { case (label, trailerFields) =>
      withRawServer { (_, exchange) =>
        exchange.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")
        exchange.writeChunk("hello")
        exchange.write("0\r\n" + trailerFields + "\r\n")
      } { server =>
        val result = HttpClient
          .scoped(HttpClientConfig.default) { client =>
            for {
              target <- parseUri(s"http://localhost:${server.port}/")
              first <- client.send(Request.get(target)).attempt
              second <- client.send(Request.get(target)).attempt
            } yield (first, second)
          }
          .assertSuccess

        List(result._1, result._2).foreach {
          case Result.Failure(_: HttpError.InvalidRequest) => ()
          case other => fail(s"$label: expected InvalidRequest, got $other")
        }
        assertEquals(server.connections, 2, s"$label must remove the connection, not reuse it")
      }
    }
  }

  test("HTTP/1.1 client request trailer body is rejected before sending") {
    withRawServer { (_, exchange) =>
      exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val body = Body.StreamWithTrailers(
        Eru.succeed(ChunkStream.fromString("hello")),
        None,
        None,
        Eru.succeed(List("X-Checksum" -> "abc"))
      )
      val outcome = HttpClient
        .scoped(HttpClientConfig.default) { client =>
          for {
            target <- parseUri(s"http://localhost:${server.port}/")
            result <- client.send(Request.post(target, body)).attempt
          } yield result
        }
        .assertSuccess

      outcome match {
        case Result.Failure(_: HttpError.InvalidRequest) => ()
        case other => fail(s"expected InvalidRequest before send, got $other")
      }
      assertEquals(server.connections, 0, "request trailer rejection must happen before acquiring a connection")
      assertEquals(server.requests, 0)
    }
  }
}
