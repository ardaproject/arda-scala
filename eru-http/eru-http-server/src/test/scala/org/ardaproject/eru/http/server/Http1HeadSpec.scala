package org.ardaproject.eru.http.server

import munit.FunSuite

import java.io.{BufferedInputStream, ByteArrayOutputStream, EOFException, InputStream}
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.prelude.*

import TestHelpers.*

/** HTTP/1.1 HEAD response tests (RFC 9110 Section 9.3.2, aligned with HTTP/2 HEAD). */
class Http1HeadSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private final case class RawResponse(
    statusLine: String,
    headers: List[(String, String)],
    bodyBytes: Array[Byte]
  ) {
    def status: Int = statusLine.split(" ", 3)(1).toInt
    def header(name: String): Option[String] =
      headers.collectFirst { case (n, v) if n.equalsIgnoreCase(name) => v }
    def body: String = new String(bodyBytes, StandardCharsets.ISO_8859_1)
  }

  private def parseResponseBytes(bytes: Array[Byte]): RawResponse = {
    val sep = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
    var headerEnd = -1
    var i = 0
    while headerEnd < 0 && i <= bytes.length - sep.length do {
      var matches = true
      var j = 0
      while matches && j < sep.length do {
        if bytes(i + j) != sep(j) then matches = false
        j += 1
      }
      if matches then headerEnd = i
      i += 1
    }
    if headerEnd < 0 then throw new EOFException("missing header terminator in response")
    val head = new String(bytes.take(headerEnd), StandardCharsets.ISO_8859_1)
    val lines = head.split("\r\n", -1).toList
    val headers = lines.tail.flatMap { line =>
      val colon = line.indexOf(':')
      if colon > 0 then Some(line.substring(0, colon).trim -> line.substring(colon + 1).trim)
      else None
    }
    RawResponse(
      lines.headOption.getOrElse(throw new EOFException("no status line")),
      headers,
      bytes.drop(headerEnd + 4)
    )
  }

  private def exchange(address: ServerAddress, method: String): RawResponse =
    exchangeRequest(address, s"$method / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")

  private def exchangeRequest(address: ServerAddress, request: String): RawResponse = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(3000)
      val out = socket.getOutputStream
      out.write(request.getBytes(StandardCharsets.US_ASCII))
      out.flush()
      parseResponseBytes(socket.getInputStream.readAllBytes())
    } finally Try(socket.close()): Unit
  }

  private def fetch(response: Response[Body], method: String): RawResponse =
    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(_ => Eru.succeed(response)) { server =>
        server.start.map(address => exchange(address, method))
      }
      .assertSuccess

  private def withHeaders(entries: (String, String)*): Headers =
    entries.foldLeft(Headers.empty) { case (headers, (name, value)) =>
      headers.add(name, value).assertSuccess
    }

  private def readHeaderBlock(in: InputStream): String = {
    val out = new ByteArrayOutputStream()
    var state = 0
    var done = false
    while !done do {
      val b = in.read()
      if b < 0 then throw new EOFException("connection closed before response headers completed")
      out.write(b)
      state = (state, b) match {
        case (0, 13) => 1
        case (1, 10) => 2
        case (2, 13) => 3
        case (3, 10) => done = true; 0
        case (1, _) => 0
        case (2, _) => 0
        case (3, _) => 0
        case (_, 13) => 1
        case _ => 0
      }
    }
    new String(out.toByteArray, StandardCharsets.ISO_8859_1)
  }

  private def readExact(in: InputStream, length: Int): Array[Byte] = {
    val bytes = new Array[Byte](length)
    var offset = 0
    while offset < length do {
      val n = in.read(bytes, offset, length - offset)
      if n < 0 then throw new EOFException(s"expected $length body bytes, got $offset")
      offset += n
    }
    bytes
  }

  test("HEAD writes headers only for Text and Binary bodies with the GET framing") {
    List(
      "Text" -> Body.Text("hello"),
      "Binary" -> Body.Binary(Bytes.fromString("hello", Charset.UTF8))
    ).foreach { case (label, body) =>
      val head = fetch(Response.ok(body), "HEAD")
      assertEquals(head.statusLine, "HTTP/1.1 200 OK", label)
      assertEquals(head.header(HeaderNames.ContentLength), Some("5"), label)
      assertEquals(head.header(HeaderNames.TransferEncoding), None, label)
      assertEquals(head.bodyBytes.length, 0, label)

      val get = fetch(Response.ok(body), "GET")
      assertEquals(get.statusLine, "HTTP/1.1 200 OK", label)
      assertEquals(get.header(HeaderNames.ContentLength), Some("5"), label)
      assertEquals(get.body, "hello", label)
    }
  }

  test("HEAD writes headers only for fixed-length Body.Stream and pulls no chunks") {
    val pulls = new AtomicInteger(0)
    val chunks = ChunkStream.eval(Eru.effectTotal {
      pulls.incrementAndGet(): Unit
      ChunkStream.fromString("hello")
    })
    val head = fetch(Response.ok(Body.Stream(Eru.succeed(chunks), Some(5L), None)), "HEAD")
    assertEquals(head.statusLine, "HTTP/1.1 200 OK")
    assertEquals(head.header(HeaderNames.ContentLength), Some("5"))
    assertEquals(head.header(HeaderNames.TransferEncoding), None)
    assertEquals(head.bodyBytes.length, 0)
    assertEquals(pulls.get(), 0, "HEAD must not pull a fixed-length body stream")
  }

  test("HEAD writes headers only for chunked Body.Stream and emits no chunk framing") {
    val pulls = new AtomicInteger(0)
    val chunks = ChunkStream.eval(Eru.effectTotal {
      pulls.incrementAndGet(): Unit
      ChunkStream.fromString("hello")
    })
    val head = fetch(Response.ok(Body.Stream(Eru.succeed(chunks), None, None)), "HEAD")
    assertEquals(head.statusLine, "HTTP/1.1 200 OK")
    assertEquals(head.header(HeaderNames.TransferEncoding), Some("chunked"))
    assertEquals(head.header(HeaderNames.ContentLength), None)
    assertEquals(head.bodyBytes.length, 0)
    assertEquals(pulls.get(), 0, "HEAD must not pull a chunked body stream")
  }

  test("HEAD writes headers only for Body.StreamWithTrailers and evaluates no trailer producer") {
    val pulls = new AtomicInteger(0)
    val trailerEvaluations = new AtomicInteger(0)
    val chunks = ChunkStream.eval(Eru.effectTotal {
      pulls.incrementAndGet(): Unit
      ChunkStream.fromString("hello")
    })
    val trailers = Eru.effectTotal {
      trailerEvaluations.incrementAndGet(): Unit
      List("X-Checksum" -> "abc")
    }
    val response = Response.ok(Body.StreamWithTrailers(Eru.succeed(chunks), None, None, trailers))
    val head = fetch(response, "HEAD")
    assertEquals(head.statusLine, "HTTP/1.1 200 OK")
    assertEquals(head.header(HeaderNames.TransferEncoding), Some("chunked"))
    assertEquals(head.header(HeaderNames.ContentLength), None)
    assertEquals(head.bodyBytes.length, 0)
    assertEquals(pulls.get(), 0, "HEAD must not pull a trailer body stream")
    assertEquals(trailerEvaluations.get(), 0, "HEAD must not evaluate a trailer producer")
  }

  test("HEAD trailer bodies with declared or explicit Content-Length keep the 500 rejection and pull nothing") {
    val cases: List[(String, Response[Body])] = List(
      "declared contentLength" -> Response.ok(
        Body.StreamWithTrailers(Eru.succeed(ChunkStream.fromString("hello")), Some(5L), None, Eru.succeed(Nil))
      ),
      "explicit Content-Length header" -> Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "5"),
        Body.StreamWithTrailers(Eru.succeed(ChunkStream.fromString("hello")), None, None, Eru.succeed(Nil))
      )
    )

    cases.foreach { case (label, response) =>
      val pulls = new AtomicInteger(0)
      val trailerEvaluations = new AtomicInteger(0)
      val countedBody = response.body match {
        case s: Body.StreamWithTrailers =>
          val chunks = ChunkStream.eval(Eru.effectTotal {
            pulls.incrementAndGet(): Unit
            ChunkStream.fromString("hello")
          })
          val trailers = Eru.effectTotal {
            trailerEvaluations.incrementAndGet(): Unit
            List("X-Checksum" -> "abc")
          }
          s.copy(chunks = Eru.succeed(chunks), trailers = trailers)
        case other => other
      }
      val head = fetch(response.copy(body = countedBody), "HEAD")
      assertEquals(head.statusLine, "HTTP/1.1 500 Internal Server Error", label)
      assertEquals(head.header(HeaderNames.ContentLength), Some("21"), label)
      assertEquals(head.header(HeaderNames.TransferEncoding), None, label)
      assertEquals(head.bodyBytes.length, 0, label)
      assertEquals(pulls.get(), 0, s"$label must not pull chunks")
      assertEquals(trailerEvaluations.get(), 0, s"$label must not evaluate trailers")
    }
  }

  test("HEAD handler error and validation 500 responses write headers only") {
    val handlerError = HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(_ => Eru.fail(HttpError.NetworkError("boom", None))) { server =>
        server.start.map(address =>
          exchangeRequest(
            address,
            "HEAD / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
          )
        )
      }
      .assertSuccess
    assertEquals(handlerError.statusLine, "HTTP/1.1 500 Internal Server Error")
    assertEquals(handlerError.header(HeaderNames.ContentLength), Some("21"))
    assertEquals(handlerError.bodyBytes.length, 0)

    val invalidResponse = fetch(Response(StatusCode.NoContent, Headers.empty, Body.Text("bad")), "HEAD")
    assertEquals(invalidResponse.statusLine, "HTTP/1.1 500 Internal Server Error")
    assertEquals(invalidResponse.header(HeaderNames.ContentLength), Some("21"))
    assertEquals(invalidResponse.bodyBytes.length, 0)
  }

  test("HEAD 400 validation, 413 payload-too-large, and 429 responses write headers only") {
    val validation = HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(_ => Eru.succeed(Response.ok(Body.Text("never")))) { server =>
        server.start.map(address =>
          exchangeRequest(
            address,
            "HEAD / HTTP/1.1\r\nConnection: close\r\n\r\n"
          )
        )
      }
      .assertSuccess
    assertEquals(validation.statusLine, "HTTP/1.1 400 Bad Request")
    assertEquals(validation.header(HeaderNames.ContentLength), Some("11"))
    assertEquals(validation.bodyBytes.length, 0)

    val tooLarge = HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0).withMaxRequestSize(4))(_ =>
        Eru.succeed(Response.ok(Body.Text("never")))
      ) { server =>
        server.start.map { address =>
          exchangeRequest(
            address,
            "HEAD / HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\nConnection: close\r\n\r\n"
          )
        }
      }
      .assertSuccess
    assertEquals(tooLarge.statusLine, "HTTP/1.1 413 Content Too Large")
    assert(tooLarge.header(HeaderNames.ContentLength).exists(_.toInt > 0))
    assertEquals(tooLarge.bodyBytes.length, 0)

    val rateConfig = HttpServerConfig.localhost
      .withPort(0)
      .withPerIpGovernance(true)
      .withMaxConnectionsPerIp(10)
      .withAcceptRatePerIp(ratePerSec = 1000, burst = 1000)
      .withRequestRatePerIp(ratePerSec = 1, burst = 1)
      .withTrackedIpCap(100)
    val tooMany = HttpServer
      .scoped(rateConfig)(_ => Eru.succeed(Response.ok(Body.Text("ok")))) { server =>
        server.start.map { address =>
          val socket = new Socket(address.host, address.port)
          try {
            socket.setSoTimeout(3000)
            val out = socket.getOutputStream
            out.write(
              "HEAD /first HTTP/1.1\r\nHost: x\r\nConnection: keep-alive\r\n\r\n".getBytes(
                StandardCharsets.US_ASCII
              )
            )
            out.flush()
            val in = new BufferedInputStream(socket.getInputStream)
            val firstHeaders = readHeaderBlock(in)
            assertEquals(firstHeaders.split("\r\n", -1).head, "HTTP/1.1 200 OK")
            // The first HEAD consumed the single burst token and wrote no body bytes.
            out.write(
              "HEAD /second HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(
                StandardCharsets.US_ASCII
              )
            )
            out.flush()
            val secondHeaders = readHeaderBlock(in)
            val remaining = in.readAllBytes()
            parseResponseBytes(secondHeaders.getBytes(StandardCharsets.ISO_8859_1) ++ remaining)
          } finally Try(socket.close()): Unit
        }
      }
      .assertSuccess
    assertEquals(tooMany.statusLine, "HTTP/1.1 429 Too Many Requests")
    assert(tooMany.header(HeaderNames.ContentLength).exists(_.toInt > 0))
    assertEquals(tooMany.bodyBytes.length, 0, "HEAD 429 must not write its body")
  }

  test("HEAD followed by GET reuses the keep-alive connection") {
    val headResponse = Response.ok(Body.Text("head-body"))
    val getResponse = Response.ok(Body.Text("get-body"))
    val handler: RequestHandler = req =>
      req.method match {
        case Method.HEAD => Eru.succeed(headResponse)
        case _ => Eru.succeed(getResponse)
      }

    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        server.start.map { address =>
          val socket = new Socket(address.host, address.port)
          try {
            socket.setSoTimeout(3000)
            val out = socket.getOutputStream
            val in = new BufferedInputStream(socket.getInputStream)

            out.write(
              "HEAD / HTTP/1.1\r\nHost: x\r\nConnection: keep-alive\r\n\r\n".getBytes(
                StandardCharsets.US_ASCII
              )
            )
            out.flush()
            val headHeaders = readHeaderBlock(in)
            val headParsed = parseResponseBytes(headHeaders.getBytes(StandardCharsets.ISO_8859_1))
            assertEquals(headParsed.statusLine, "HTTP/1.1 200 OK")
            assertEquals(headParsed.header(HeaderNames.ContentLength), Some("9"))
            assertEquals(headParsed.header(HeaderNames.Connection), Some("keep-alive"))

            out.write("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII))
            out.flush()
            val getHeaders = readHeaderBlock(in)
            val getParsedHead = parseResponseBytes(getHeaders.getBytes(StandardCharsets.ISO_8859_1))
            val body = readExact(in, getParsedHead.header(HeaderNames.ContentLength).get.toInt)
            assertEquals(getParsedHead.statusLine, "HTTP/1.1 200 OK")
            assertEquals(new String(body, StandardCharsets.ISO_8859_1), "get-body")
          } finally Try(socket.close()): Unit
        }
      }
      .assertSuccess
  }
}
