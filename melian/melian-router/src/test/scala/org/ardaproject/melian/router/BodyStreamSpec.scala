package org.ardaproject.melian.router

import munit.FunSuite

import java.io.{ByteArrayOutputStream, EOFException, InputStream}
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ListBuffer
import scala.util.Try

import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.server.{HttpServer, HttpServerConfig, ServerAddress}
import org.ardaproject.eru.{Eru, EruRuntime, Result as EruResult}
import org.ardaproject.melian.*
import org.ardaproject.melian.extraction.FromHeader.Authorization

/** Pull-driven `BodyStream` request marker (M23 increment 1) and compile-time single body marker
  * rejection (audit v2 M26; melian-closeout-decisions-2026-12-30.md M23/M26).
  */
class BodyStreamSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  private type RequestStream = BodyStream

  private def handle(body: Body): BodyStream =
    new BodyStream(body, Request.get(Uri.http("localhost", path = "/")).trailers)

  private def consume(stream: BodyStream): Eru[HttpError, String] =
    stream.chunks.flatMap { initial =>
      def loop(current: ChunkStream, acc: StringBuilder): Eru[HttpError, String] =
        current.pull.flatMap {
          case None => Eru.succeed(acc.toString)
          case Some((chunk, rest)) => loop(rest, acc.append(chunk.asString(Charset.UTF8)))
        }
      loop(initial, new StringBuilder)
    }

  private def collect(stream: BodyStream): String =
    consume(stream).unsafeRunSync()

  private def render(state: InboundTrailers.State): String = state match {
    case InboundTrailers.State.Unavailable => "Unavailable"
    case InboundTrailers.State.Available(fields) =>
      "Available(" + fields.map { case (n, v) => s"$n:$v" }.mkString(",") + ")"
    case InboundTrailers.State.Failed(error) => s"Failed(${error.message})"
  }

  private def fieldsText(fields: List[(String, String)]): String =
    fields.map { case (n, v) => s"$n:$v" }.mkString(";")

  private def run(handler: Request[Body] => Eru[HttpError, Response[Body]], request: Request[Body]): Response[Body] =
    handler(request).unsafeRunSync()

  private def bodyText(response: Response[Body]): String = response.body match {
    case Body.Text(text, _, _) => text
    case other => fail(s"Expected Text body, got: $other"); ""
  }

  private def postRequest(path: String, body: Body, headers: List[(String, String)] = Nil): Request[Body] = {
    val uri = path.indexOf('?') match {
      case -1 => Uri.http("localhost", path = path)
      case i =>
        Uri
          .http("localhost", path = path.substring(0, i))
          .withQuery(path.substring(i + 1))
    }
    val base = Request(Method.POST, uri, Headers.empty, body)
    headers
      .foldLeft[Eru[Any, Request[Body]]](Eru.succeed(base)) { case (acc, (name, value)) =>
        acc.flatMap(_.addHeader(name, value))
      }
      .unsafeRunSync()
  }

  test("BodyStream.chunks maps Text, Binary, Empty, Stream, and StreamWithTrailers") {
    assertEquals(collect(handle(Body.Text("hello"))), "hello")
    assertEquals(collect(handle(Body.Text(""))), "")
    assertEquals(collect(handle(Body.Binary(Bytes.fromString("abc", Charset.UTF8)))), "abc")
    assertEquals(collect(handle(Body.Binary(Bytes.empty))), "")
    assertEquals(collect(handle(Body.Empty)), "")

    val media = MediaType("application", "custom")
    val stream = handle(
      Body.Stream(
        Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("a"), Chunk.fromString("b"))),
        Some(2L),
        Some(media)
      )
    )
    assertEquals(collect(stream), "ab")
    assertEquals(stream.mediaType, Some(media))
    assertEquals(stream.contentLength, Some(2L))

    val withTrailers = handle(
      Body.StreamWithTrailers(
        Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("c"))),
        None,
        Some(media),
        Eru.succeed(List.empty[(String, String)])
      )
    )
    assertEquals(collect(withTrailers), "c")
    assertEquals(withTrailers.mediaType, Some(media))
    assertEquals(withTrailers.contentLength, None)
  }

  test("POST route extracts BodyStream and pulls chunks to clean None without Content-Type validation") {
    val handler: BodyStream => Eru[HttpError, Ok[String]] = (body: BodyStream) => consume(body).map(text => Ok(text))
    val router = Router.builder.post("/stream", handler).build.getOrElse(fail("build failed"))
    val body = Body.Stream(
      Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("hello"), Chunk.fromString(" "), Chunk.fromString("world")))
    )
    val response = run(router.toHandler, postRequest("/stream", body))
    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("hello world"), s"body: ${bodyText(response)}")
  }

  test("extraction does not eagerly evaluate or consume the request stream") {
    val creations = new AtomicInteger(0)
    val chunksEffect: Eru[Nothing, ChunkStream] = Eru.defer {
      creations.incrementAndGet()
      Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("hello"), Chunk.fromString("world")))
    }
    val handler: BodyStream => Eru[Nothing, Ok[String]] = (_: BodyStream) => Eru.succeed(Ok("unconsumed"))
    val router = Router.builder.post("/stream", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, postRequest("/stream", Body.Stream(chunksEffect)))
    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("unconsumed"), s"body: ${bodyText(response)}")
    assertEquals(creations.get(), 0, "extraction must not evaluate the chunks effect")
  }

  test("handler pulling one chunk leaves the continuation unread") {
    val creations = new AtomicInteger(0)
    val nextCalls = new AtomicInteger(0)
    def iterator: Iterator[Chunk] = new Iterator[Chunk] {
      private val items = Vector("hello", " ", "middle", "world").iterator
      def hasNext: Boolean = items.hasNext
      def next(): Chunk = {
        val _ = nextCalls.incrementAndGet()
        Chunk.fromString(items.next())
      }
    }
    val chunksEffect: Eru[Nothing, ChunkStream] = Eru.defer {
      creations.incrementAndGet()
      Eru.succeed(ChunkStream.fromIterator(iterator))
    }
    val handler: BodyStream => Eru[HttpError, Ok[String]] = (body: BodyStream) =>
      body.chunks.flatMap { initial =>
        initial.pull.flatMap {
          case None => Eru.succeed(Ok(""))
          case Some((chunk, _)) => Eru.succeed(Ok(chunk.asString(Charset.UTF8)))
        }
      }
    val router = Router.builder.post("/stream", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, postRequest("/stream", Body.Stream(chunksEffect)))
    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("hello"), s"body: ${bodyText(response)}")
    assertEquals(creations.get(), 1, "handler pull evaluates the chunks effect once")
    // Pulling the first chunk builds its continuation, which advances the iterator once; the
    // remaining chunks stay unread.
    assertEquals(nextCalls.get(), 2, "only the first chunk is delivered; the remaining chunks are unread")
  }

  test("transparent alias to BodyStream is recognized") {
    val handler: RequestStream => Eru[HttpError, Ok[String]] =
      (body: RequestStream) => consume(body).map(text => Ok(text))
    val router = Router.builder.post("/stream", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      postRequest("/stream", Body.Stream(Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("alias")))))
    )
    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("alias"), s"body: ${bodyText(response)}")
  }

  test("multi-parameter handler with Path, Query, Header receives BodyStream without decoders or validators") {
    val handler: (Path[String], Query["tag", String], Header[Authorization], BodyStream) => Eru[HttpError, Ok[String]] =
      (id: Path[String], tag: Query["tag", String], auth: Header[Authorization], body: BodyStream) =>
        consume(body).map(text => Ok(s"$id|$tag|${auth.value}|$text"))
    val router = Router.builder.post("/items/:id", handler).build.getOrElse(fail("build failed"))
    val request = postRequest(
      "/items/42?tag=blue",
      Body.Stream(Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("data")))),
      List("Authorization" -> "token")
    )
    val response = run(router.toHandler, request)
    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("42|blue|token|data"), s"body: ${bodyText(response)}")
  }

  test("locally constructed request reports Available(Nil) before and after clean consumption") {
    val handler: BodyStream => Eru[HttpError, Ok[String]] = (body: BodyStream) =>
      body.trailers.read.flatMap { before =>
        consume(body).flatMap { _ =>
          body.trailers.read.map { after =>
            Ok(s"${render(before)}|${render(after)}")
          }
        }
      }
    val router = Router.builder.post("/state", handler).build.getOrElse(fail("build failed"))
    val response = run(
      router.toHandler,
      postRequest("/state", Body.Stream(Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("hello")))))
    )
    assertEquals(response.status, StatusCode.Ok)
    assert(bodyText(response).contains("Available()|Available()"), s"body: ${bodyText(response)}")
  }

  private final case class RawResponse(
    statusLine: String,
    headers: List[(String, String)],
    body: String
  ) {
    def status: Int = statusLine.split(" ", 3)(1).toInt
  }

  private def readHeaderLine(in: InputStream): String = {
    val out = new ByteArrayOutputStream()
    var line: Option[String] = None
    while line.isEmpty do {
      val b = in.read()
      if b < 0 then throw new EOFException("EOF while reading response header")
      if b == '\n' then {
        val bytes = out.toByteArray
        val len = if bytes.nonEmpty && bytes.last == '\r' then bytes.length - 1 else bytes.length
        line = Some(new String(bytes, 0, len, StandardCharsets.ISO_8859_1))
      } else out.write(b)
    }
    line.get
  }

  private def readResponse(in: InputStream): RawResponse = {
    val statusLine = readHeaderLine(in)
    val headers = ListBuffer.empty[(String, String)]
    var line = readHeaderLine(in)
    while line.nonEmpty do {
      val colon = line.indexOf(':')
      if colon > 0 then headers += (line.substring(0, colon).trim -> line.substring(colon + 1).trim)
      line = readHeaderLine(in)
    }
    val contentLength =
      headers.collectFirst { case (n, v) if n.equalsIgnoreCase("content-length") => v.toInt }.getOrElse(0)
    val body = new Array[Byte](contentLength)
    var read = 0
    while read < contentLength do {
      val n = in.read(body, read, contentLength - read)
      if n < 0 then throw new EOFException(s"EOF at $read of $contentLength body bytes")
      read += n
    }
    RawResponse(statusLine, headers.toList, new String(body, StandardCharsets.ISO_8859_1))
  }

  private def rawPost(path: String, trailerLines: String, connection: String = "close"): String =
    s"POST $path HTTP/1.1\r\n" +
      "Host: x\r\n" +
      "Transfer-Encoding: chunked\r\n" +
      s"Connection: $connection\r\n" +
      "\r\n" +
      "5\r\nhello\r\n" +
      "0\r\n" +
      trailerLines +
      "\r\n"

  private def sendAndRead(address: ServerAddress, request: String): RawResponse = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(3000)
      socket.getOutputStream.write(request.getBytes(StandardCharsets.US_ASCII))
      socket.getOutputStream.flush()
      readResponse(socket.getInputStream)
    } finally Try(socket.close()): Unit
  }

  private def withServer[A](
    handler: Request[Body] => Eru[HttpError, Response[Body]]
  )(script: ServerAddress => A): A =
    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect(script(address)).mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .unsafeRunSync()

  test("live HTTP/1.1 chunked streaming surfaces request trailers and trailer state transitions") {
    val streamHandler: BodyStream => Eru[HttpError, Ok[String]] = (body: BodyStream) =>
      consume(body).flatMap { _ =>
        body.trailers.read.map {
          case InboundTrailers.State.Available(fields) => Ok(fieldsText(fields))
          case other => Ok(render(other))
        }
      }

    val beforeHandler: BodyStream => Eru[Nothing, Ok[String]] =
      (body: BodyStream) => body.trailers.read.map(state => Ok(render(state)))

    val failedHandler: BodyStream => Eru[Nothing, Ok[String]] = (body: BodyStream) =>
      body.chunks.flatMap { initial =>
        def loop(current: ChunkStream): Eru[Nothing, Ok[String]] =
          current.pull.attempt.flatMap {
            case EruResult.Success(None) =>
              body.trailers.read.map(state => Ok(render(state)))
            case EruResult.Success(Some((_, rest))) => loop(rest)
            case EruResult.Failure(error) =>
              body.trailers.read.map(state => Ok(s"failed:${error.message}|${render(state)}"))
          }
        loop(initial)
      }

    val router = Router.builder
      .post("/stream", streamHandler)
      .post("/before", beforeHandler)
      .post("/failed", failedHandler)
      .build
      .getOrElse(fail("build failed"))

    withServer(router.toHandler) { address =>
      val streamResponse = sendAndRead(address, rawPost("/stream", "X-A: one\r\nX-B: two\r\n"))
      assertEquals(streamResponse.status, 200)
      assert(
        streamResponse.body.contains("X-A:one;X-B:two"),
        s"Expected raw trailer fields, got: ${streamResponse.body}"
      )

      val beforeResponse = sendAndRead(address, rawPost("/before", "X-A: one\r\n"))
      assertEquals(beforeResponse.status, 200)
      assert(
        beforeResponse.body.contains("Unavailable"),
        s"Expected Unavailable before consumption, got: ${beforeResponse.body}"
      )

      val failedResponse = sendAndRead(address, rawPost("/failed", "Content-Length: 5\r\n"))
      assertEquals(failedResponse.status, 200)
      assert(
        failedResponse.body.contains("Failed("),
        s"Expected Failed state after failed pull, got: ${failedResponse.body}"
      )
      assert(
        failedResponse.body.contains("forbidden in the trailer section"),
        s"Expected forbidden trailer detail, got: ${failedResponse.body}"
      )
      assert(
        !failedResponse.body.contains("Available"),
        s"Failed state must not expose available fields: ${failedResponse.body}"
      )
    }
  }
}
