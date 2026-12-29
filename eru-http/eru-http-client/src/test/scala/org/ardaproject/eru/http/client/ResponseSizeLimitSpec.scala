package org.ardaproject.eru.http.client

import munit.FunSuite

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.client.TestHelpers.*
import org.ardaproject.eru.http.server.*

/** Verifies the client-side response materialization caps.
  *
  * maxResponseBytes bounds the raw body; maxDecompressedBytes bounds the decoded body. The
  * compressed input is deliberately small, so only the decompression cap can reject it.
  */
class ResponseSizeLimitSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try {
      EruRuntime.shared.cleanup()
    } catch {
      case _: Exception => ()
    }
    super.afterAll()
  }

  private def encodingHeader(value: String): Headers =
    Headers.empty.add(HeaderNames.ContentEncoding, value).assertSuccess

  private def encodingHeaders(values: String*): Headers =
    values.foldLeft(Headers.empty) { (headers, value) =>
      headers.add(HeaderNames.ContentEncoding, value).assertSuccess
    }

  private def run(handler: RequestHandler, config: HttpClientConfig): Result[HttpError, Response[Bytes]] =
    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        for {
          address <- server.start
          outcome <- HttpClient.scoped(config) { client =>
            for {
              uri <- Uri
                .parse(s"http://localhost:${address.port}/")
                .mapError(error => HttpError.InvalidUri(error))
              result <- client.send(Request.get(uri)).attempt
            } yield result
          }
        } yield outcome
      }
      .assertSuccess

  private def failure(outcome: Result[HttpError, Response[Bytes]]): HttpError =
    outcome match {
      case Result.Failure(error) => error
      case Result.Success(response) => fail(s"expected a failure, got ${response.status}")
    }

  test("Client - decompressed body over maxDecompressedBytes fails") {
    val compressed = Compression
      .compress(Bytes.fromArray(new Array[Byte](128 * 1024)), ContentEncoding.Gzip)
      .assertSuccess
    val handler: RequestHandler =
      _ => Eru.succeed(Response(StatusCode.Ok, encodingHeader("gzip"), Body.Binary(compressed)))
    val config = HttpClientConfig.default.withMaxDecompressedBytes(64L * 1024)

    failure(run(handler, config)) match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("maxDecompressedBytes"), message)
        assert(message.contains("65536"), message)
      case other => fail(s"expected a network error, got $other")
    }
  }

  test("Client - decompression chain over maxDecompressedBytes fails with the documented shape") {
    val plain = Bytes.fromArray(Array.fill[Byte](128 * 1024)('q'.toByte))
    val encoded = Compression
      .compress(Compression.compress(plain, ContentEncoding.Gzip).assertSuccess, ContentEncoding.Deflate)
      .assertSuccess
    val handler: RequestHandler =
      _ => Eru.succeed(Response(StatusCode.Ok, encodingHeaders("gzip", "deflate"), Body.Binary(encoded)))
    val config = HttpClientConfig.default.withMaxDecompressedBytes(64L * 1024)

    failure(run(handler, config)) match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("Decompression failed"), message)
        assert(message.contains("maxDecompressedBytes=65536"), message)
      case other => fail(s"expected a network error, got $other")
    }
  }

  test("Client - decompression chain under maxDecompressedBytes decodes plaintext and updates Content-Length") {
    val plain = Bytes.fromString("chain-under-cap-" * 512, Charset.UTF8)
    val encoded = Compression
      .compress(Compression.compress(plain, ContentEncoding.Gzip).assertSuccess, ContentEncoding.Deflate)
      .assertSuccess
    val headers = encodingHeaders("gzip", "deflate")
      .add(HeaderNames.ContentLength, encoded.length.toString)
      .assertSuccess
    val handler: RequestHandler =
      _ => Eru.succeed(Response(StatusCode.Ok, headers, Body.Binary(encoded)))
    val config = HttpClientConfig.default

    run(handler, config) match {
      case Result.Success(response) =>
        assertEquals(response.body.toArray.toList, plain.toArray.toList)
        assertEquals(response.headers.get(HeaderNames.ContentEncoding), None)
        assertEquals(
          response.headers.get(HeaderNames.ContentLength).map(_.map(_.value)),
          Some(List(plain.length.toString))
        )
      case Result.Failure(error) => fail(s"expected success, got $error")
    }
  }

  test(
    "Client - intermediate decompression stage over maxDecompressedBytes fails although final output is under the cap"
  ) {
    val plain = Bytes.fromString("x", Charset.UTF8)
    val inner = Compression.compress(plain, ContentEncoding.Gzip).assertSuccess
    val outer = Compression.compress(inner, ContentEncoding.Deflate).assertSuccess
    val cap = (inner.length - 1).toLong
    assert(cap >= plain.length, s"expected cap $cap >= final plaintext ${plain.length}")

    val handler: RequestHandler =
      _ => Eru.succeed(Response(StatusCode.Ok, encodingHeaders("gzip", "deflate"), Body.Binary(outer)))
    val config = HttpClientConfig.default.withMaxDecompressedBytes(cap)

    failure(run(handler, config)) match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("Decompression failed"), message)
        assert(message.contains(s"maxDecompressedBytes=$cap"), message)
      case other => fail(s"expected a network error, got $other")
    }
  }

  test("Client - raw body over maxResponseBytes fails") {
    val raw = Bytes.fromArray(new Array[Byte](128 * 1024))
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Binary(raw)))
    val config = HttpClientConfig.default
      .withAutomaticDecompression(false)
      .withMaxResponseBytes(64L * 1024)

    failure(run(handler, config)) match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("maxResponseBytes"), message)
        assert(message.contains("65536"), message)
      case other => fail(s"expected a network error, got $other")
    }
  }

  test("Client - streamed compressed body over maxDecompressedBytes fails") {
    val compressed = Compression
      .compress(Bytes.fromArray(new Array[Byte](128 * 1024)), ContentEncoding.Gzip)
      .assertSuccess
    val handler: RequestHandler = _ =>
      Eru.succeed(
        Response(
          StatusCode.Ok,
          encodingHeader("gzip"),
          Body.Stream(Eru.succeed(ChunkStream.fromBytes(compressed)), None)
        )
      )
    val config = HttpClientConfig.default.withMaxDecompressedBytes(64L * 1024)

    failure(run(handler, config)) match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("maxDecompressedBytes"), message)
        assert(message.contains("65536"), message)
      case other => fail(s"expected a network error, got $other")
    }
  }

  test("Client - an oversized interceptor body over maxResponseBytes fails") {
    val oversized = Body.Text("x" * (128 * 1024))
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
    val config = HttpClientConfig.default
      .withAutomaticDecompression(false)
      .withMaxResponseBytes(64L * 1024)
    val interceptor: ResponseInterceptor = response => Eru.succeed(response.copy(body = oversized))

    val (sendOutcome, executeOutcome) = HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        for {
          address <- server.start
          outcomes <- HttpClient.scoped(config) { client =>
            for {
              uri <- Uri
                .parse(s"http://localhost:${address.port}/")
                .mapError(error => HttpError.InvalidUri(error))
              sendOutcome <- client.withResponseInterceptor(interceptor).send(Request.get(uri)).attempt
              executeOutcome <- client
                .withResponseInterceptor(interceptor)
                .execute[Body, String](Request.get(uri))
                .attempt
            } yield (sendOutcome, executeOutcome)
          }
        } yield outcomes
      }
      .assertSuccess

    def assertOversized[A](label: String, outcome: Result[HttpError, A]): Unit =
      outcome match {
        case Result.Failure(HttpError.NetworkError(message, _)) =>
          assert(message.contains("maxResponseBytes"), s"$label: $message")
          assert(message.contains("65536"), s"$label: $message")
        case other => fail(s"$label: expected a maxResponseBytes failure, got $other")
      }

    assertOversized("send", sendOutcome)
    assertOversized("execute", executeOutcome)
  }

  test("Client - an oversized interceptor stream over maxResponseBytes fails in send and execute") {
    val chunks = ChunkStream.fromChunks(
      Chunk.fromBytes(Bytes.fromArray(new Array[Byte](64 * 1024))),
      Chunk.fromBytes(Bytes.fromArray(new Array[Byte](1)))
    )
    val streamBody = Body.Stream(Eru.succeed(chunks), None, Some(MediaType.applicationOctetStream))
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
    val config = HttpClientConfig.default
      .withAutomaticDecompression(false)
      .withMaxResponseBytes(64L * 1024)
    val interceptor: ResponseInterceptor = response => Eru.succeed(response.copy(body = streamBody))

    val (sendOutcome, executeStringOutcome, executeBytesOutcome) = HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        for {
          address <- server.start
          outcomes <- HttpClient.scoped(config) { client =>
            for {
              uri <- Uri
                .parse(s"http://localhost:${address.port}/")
                .mapError(error => HttpError.InvalidUri(error))
              sendOutcome <- client.withResponseInterceptor(interceptor).send(Request.get(uri)).attempt
              executeStringOutcome <- client
                .withResponseInterceptor(interceptor)
                .execute[Body, String](Request.get(uri))
                .attempt
              executeBytesOutcome <- client
                .withResponseInterceptor(interceptor)
                .execute[Body, Bytes](Request.get(uri))
                .attempt
            } yield (sendOutcome, executeStringOutcome, executeBytesOutcome)
          }
        } yield outcomes
      }
      .assertSuccess

    def summarize[A](outcome: Result[HttpError, Response[A]], bodyLength: A => Long): String =
      outcome match {
        case Result.Success(response) =>
          s"Success(status=${response.status}, bodyLength=${bodyLength(response.body)})"
        case Result.Failure(error) => s"Failure($error)"
      }

    val all =
      s"send=${summarize(sendOutcome, _.length.toLong)}, execute[String]=${summarize(executeStringOutcome, _.length.toLong)}, execute[Bytes]=${summarize(executeBytesOutcome, _.length.toLong)}"

    def assertOversized[A](
      label: String,
      outcome: Result[HttpError, Response[A]],
      bodyLength: A => Long
    ): Unit =
      outcome match {
        case Result.Failure(HttpError.NetworkError(message, _)) =>
          assert(message.contains("maxResponseBytes"), s"$label: $message")
          assert(message.contains("65536"), s"$label: $message")
          assert(message.contains("65537"), s"$label: $message")
        case other =>
          fail(s"$label: expected a maxResponseBytes failure, got ${summarize(other, bodyLength)}; all: $all")
      }

    assertOversized("send", sendOutcome, _.length.toLong)
    assertOversized("execute[String]", executeStringOutcome, _.length.toLong)
    assertOversized("execute[Bytes]", executeBytesOutcome, _.length.toLong)
  }

  test("Client - an interceptor stream at or under maxResponseBytes decodes normally") {
    val streamBody: Body = Body.Stream(
      Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("stream-"), Chunk.fromString("payload"))),
      None,
      Some(MediaType.textPlain)
    )
    val exactCapBody: Body = Body.Stream(
      Eru.succeed(ChunkStream.fromBytes(Bytes.fromArray(new Array[Byte](64 * 1024)))),
      None,
      Some(MediaType.applicationOctetStream)
    )
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
    val config = HttpClientConfig.default
      .withAutomaticDecompression(false)
      .withMaxResponseBytes(64L * 1024)

    val outcomes = HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        for {
          address <- server.start
          results <- HttpClient.scoped(config) { client =>
            val underCapInterceptor: ResponseInterceptor = response => Eru.succeed(response.copy(body = streamBody))
            val exactCapInterceptor: ResponseInterceptor = response => Eru.succeed(response.copy(body = exactCapBody))
            for {
              uri <- Uri
                .parse(s"http://localhost:${address.port}/")
                .mapError(error => HttpError.InvalidUri(error))
              sendUnderCap <- client.withResponseInterceptor(underCapInterceptor).send(Request.get(uri)).attempt
              executeStringUnderCap <- client
                .withResponseInterceptor(underCapInterceptor)
                .execute[Body, String](Request.get(uri))
                .attempt
              executeBytesUnderCap <- client
                .withResponseInterceptor(underCapInterceptor)
                .execute[Body, Bytes](Request.get(uri))
                .attempt
              executeStringExactCap <- client
                .withResponseInterceptor(exactCapInterceptor)
                .execute[Body, String](Request.get(uri))
                .attempt
            } yield (sendUnderCap, executeStringUnderCap, executeBytesUnderCap, executeStringExactCap)
          }
        } yield results
      }
      .assertSuccess

    val (sendUnderCap, executeStringUnderCap, executeBytesUnderCap, executeStringExactCap) = outcomes

    sendUnderCap match {
      case Result.Success(response) =>
        assertEquals(response.status, StatusCode.Ok)
        assertEquals(response.body.asString(Charset.UTF8), "stream-payload")
      case Result.Failure(error) => fail(s"send: expected success, got $error")
    }
    executeStringUnderCap match {
      case Result.Success(response) =>
        assertEquals(response.status, StatusCode.Ok)
        assertEquals(response.body, "stream-payload")
      case Result.Failure(error) => fail(s"execute[String]: expected success, got $error")
    }
    executeBytesUnderCap match {
      case Result.Success(response) =>
        assertEquals(response.status, StatusCode.Ok)
        assertEquals(response.body.asString(Charset.UTF8), "stream-payload")
      case Result.Failure(error) => fail(s"execute[Bytes]: expected success, got $error")
    }
    executeStringExactCap match {
      case Result.Success(response) =>
        assertEquals(response.status, StatusCode.Ok)
        assertEquals(response.body.length, 64 * 1024)
      case Result.Failure(error) => fail(s"execute[String] exact cap: expected success, got $error")
    }
  }
}
