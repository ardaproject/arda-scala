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

/** First-class `StreamResponse` wrapper for pull-driven response streaming and response trailers
  * (M23 increment 2; melian-closeout-goal.md objective 4; melian-closeout-decisions-2026-12-30.md
  * M23; melian-audit-findings-v2-2026-12-30.md M23).
  */
class StreamResponseSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  private def get(path: String): Request[Body] =
    Request(Method.GET, Uri.http("localhost", path = path), Headers.empty, Body.empty)

  private def run(handler: Request[Body] => Eru[HttpError, Response[Body]], request: Request[Body]): Response[Body] =
    handler(request).unsafeRunSync()

  private def header(response: Response[Body], name: String): Option[String] =
    response.headers.getFirst(name).map(_.value)

  private def pullText(chunks: Eru[Nothing, ChunkStream]): String =
    chunks.flatMap(_.toBytes).map(_.asString(Charset.UTF8)).unsafeRunSync()

  test("StreamResponse encodes status 200, Content-Type, and Body.Stream with content length") {
    val media = MediaType.textPlain
    val handler: () => Eru[Nothing, StreamResponse] = () =>
      Eru.succeed(
        StreamResponse(
          Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("hello"), Chunk.fromString(" world"))),
          Some(media),
          Some(11L)
        )
      )
    val router = Router.builder.get("/stream", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, get("/stream"))

    assertEquals(response.status, StatusCode.Ok)
    assertEquals(header(response, "Content-Type"), Some(media.value))
    response.body match {
      case Body.Stream(chunks, contentLength, mediaType) =>
        assertEquals(contentLength, Some(11L))
        assertEquals(mediaType, Some(media))
        assertEquals(pullText(chunks), "hello world")
      case other => fail(s"Expected Body.Stream, got: $other")
    }
  }

  test("StreamResponse without mediaType adds no Content-Type header") {
    val handler: () => Eru[Nothing, StreamResponse] =
      () => Eru.succeed(StreamResponse(Eru.succeed(ChunkStream.fromString("raw"))))
    val router = Router.builder.get("/stream", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, get("/stream"))

    assertEquals(response.status, StatusCode.Ok)
    assertEquals(header(response, "Content-Type"), None)
    response.body match {
      case Body.Stream(chunks, _, mediaType) =>
        assertEquals(mediaType, None)
        assertEquals(pullText(chunks), "raw")
      case other => fail(s"Expected Body.Stream, got: $other")
    }
  }

  test("StreamResponse encoding does not evaluate chunks until the body is pulled") {
    val creations = new AtomicInteger(0)
    val chunksEffect: Eru[Nothing, ChunkStream] = Eru.defer {
      creations.incrementAndGet()
      Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("hello")))
    }
    val handler: () => Eru[Nothing, StreamResponse] =
      () => Eru.succeed(StreamResponse(chunksEffect, Some(MediaType.textPlain), Some(5L)))
    val router = Router.builder.get("/stream", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, get("/stream"))

    assertEquals(response.status, StatusCode.Ok)
    assertEquals(creations.get(), 0, "encoding must not evaluate the chunks effect")
    response.body match {
      case Body.Stream(chunks, _, _) =>
        assertEquals(pullText(chunks), "hello")
        assertEquals(creations.get(), 1, "pulling the body evaluates the chunks effect once")
      case other => fail(s"Expected Body.Stream, got: $other")
    }
  }

  test("StreamResponse with trailers maps to Body.StreamWithTrailers") {
    val media = MediaType("application", "octet-stream")
    val trailerFields = List("X-Check" -> "one")
    val handler: () => Eru[Nothing, StreamResponse] = () =>
      Eru.succeed(
        StreamResponse(
          Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("abc"))),
          Some(media),
          trailers = Some(Eru.succeed(trailerFields))
        )
      )
    val router = Router.builder.get("/stream", handler).build.getOrElse(fail("build failed"))
    val response = run(router.toHandler, get("/stream"))

    assertEquals(response.status, StatusCode.Ok)
    assertEquals(header(response, "Content-Type"), Some(media.value))
    response.body match {
      case Body.StreamWithTrailers(chunks, contentLength, mediaType, trailers) =>
        assertEquals(contentLength, None)
        assertEquals(mediaType, Some(media))
        assertEquals(trailers.unsafeRunSync(), trailerFields)
        assertEquals(pullText(chunks), "abc")
      case other => fail(s"Expected Body.StreamWithTrailers, got: $other")
    }
  }

  test("StreamResponse trailers with contentLength fail without evaluating chunks or trailers") {
    val chunkCreations = new AtomicInteger(0)
    val trailerCreations = new AtomicInteger(0)
    val chunksEffect: Eru[Nothing, ChunkStream] = Eru.defer {
      chunkCreations.incrementAndGet()
      Eru.succeed(ChunkStream.fromString("ab"))
    }
    val trailerEffect: Eru[HttpError, List[(String, String)]] = Eru.defer {
      trailerCreations.incrementAndGet()
      Eru.succeed(List("X-Check" -> "one"))
    }
    val handler: () => Eru[Nothing, StreamResponse] =
      () => Eru.succeed(StreamResponse(chunksEffect, Some(MediaType.textPlain), Some(2L), Some(trailerEffect)))
    val router = Router.builder.get("/stream", handler).build.getOrElse(fail("build failed"))

    router.toHandler(get("/stream")).attempt.unsafeRunSync() match {
      case EruResult.Failure(HttpError.InvalidResponse(err)) =>
        assert(err.reason.contains("contentLength = None"), s"Unexpected reason: ${err.reason}")
      case other => fail(s"Expected HttpError.InvalidResponse, got: $other")
    }
    assertEquals(chunkCreations.get(), 0, "the chunks effect must not be evaluated")
    assertEquals(trailerCreations.get(), 0, "the trailer effect must not be evaluated")
  }

  private final case class RawResponse(
    statusLine: String,
    headers: List[(String, String)],
    body: String,
    trailers: List[(String, String)]
  ) {
    def status: Int = statusLine.split(" ", 3)(1).toInt
    def header(name: String): Option[String] =
      headers.collectFirst { case (n, v) if n.equalsIgnoreCase(name) => v }
  }

  private def readHeaderLine(in: InputStream): String = {
    val out = new ByteArrayOutputStream()
    var line = ""
    var reading = true
    while reading do {
      val b = in.read()
      if b < 0 then throw new EOFException("EOF while reading HTTP line")
      if b == '\n' then {
        val bytes = out.toByteArray
        val len = if bytes.nonEmpty && bytes.last == '\r' then bytes.length - 1 else bytes.length
        line = new String(bytes, 0, len, StandardCharsets.ISO_8859_1)
        reading = false
      } else out.write(b)
    }
    line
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

    val bodyOut = new ByteArrayOutputStream()
    val trailers = ListBuffer.empty[(String, String)]
    val chunked = headers.exists { case (name, value) =>
      name.equalsIgnoreCase("Transfer-Encoding") && value.toLowerCase(java.util.Locale.ROOT).contains("chunked")
    }
    if chunked then {
      var done = false
      while !done do {
        val sizeLine = readHeaderLine(in)
        val size = Integer.parseInt(sizeLine.takeWhile(_ != ';').trim, 16)
        if size == 0 then {
          var trailerLine = readHeaderLine(in)
          while trailerLine.nonEmpty do {
            val colon = trailerLine.indexOf(':')
            if colon > 0 then
              trailers += (trailerLine.substring(0, colon).trim -> trailerLine.substring(colon + 1).trim)
            trailerLine = readHeaderLine(in)
          }
          done = true
        } else {
          val data = new Array[Byte](size)
          var read = 0
          while read < size do {
            val n = in.read(data, read, size - read)
            if n < 0 then throw new EOFException(s"EOF at $read of $size chunk bytes")
            read += n
          }
          bodyOut.write(data)
          val crlf = readHeaderLine(in)
          assert(crlf.isEmpty, s"Expected blank line after chunk data, got: $crlf")
        }
      }
    } else {
      val contentLength = headers.collectFirst {
        case (name, value) if name.equalsIgnoreCase("Content-Length") => value.toInt
      }.getOrElse(0)
      val data = new Array[Byte](contentLength)
      var read = 0
      while read < contentLength do {
        val n = in.read(data, read, contentLength - read)
        if n < 0 then throw new EOFException(s"EOF at $read of $contentLength body bytes")
        read += n
      }
      bodyOut.write(data)
    }

    RawResponse(
      statusLine,
      headers.toList,
      new String(bodyOut.toByteArray, StandardCharsets.UTF_8),
      trailers.toList
    )
  }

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

  test("live HTTP/1.1 StreamResponse streams chunks and writes trailers") {
    val handler: () => Eru[Nothing, StreamResponse] = () =>
      Eru.succeed(
        StreamResponse(
          Eru.succeed(ChunkStream.fromChunks(Chunk.fromString("hello"), Chunk.fromString(" world"))),
          Some(MediaType.textPlain),
          contentLength = None,
          trailers = Some(Eru.succeed(List("X-Check" -> "one", "X-Second" -> "two")))
        )
      )
    val router = Router.builder.get("/stream", handler).build.getOrElse(fail("build failed"))

    withServer(router.toHandler) { address =>
      val response = sendAndRead(address, "GET /stream HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
      assertEquals(response.status, 200)
      assertEquals(response.header("Transfer-Encoding"), Some("chunked"))
      assertEquals(response.header("Content-Type"), Some(MediaType.textPlain.value))
      assertEquals(response.body, "hello world")
      assertEquals(response.trailers, List("X-Check" -> "one", "X-Second" -> "two"))
    }
  }
}
