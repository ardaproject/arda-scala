package org.ardaproject.eru.http.server

import munit.FunSuite

import java.io.EOFException
import java.net.Socket
import java.nio.charset.StandardCharsets
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.prelude.*

import TestHelpers.*

/** HTTP/1.1 chunked response trailer emission and rejection tests. */
class Http1TrailerSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private final case class RawResponse(
    statusLine: String,
    headers: List[(String, String)],
    body: String
  ) {
    def status: Int = statusLine.split(" ", 3)(1).toInt
    def headerValues(name: String): List[String] =
      headers.collect { case (n, v) if n.equalsIgnoreCase(name) => v }
    def header(name: String): Option[String] = headerValues(name).headOption
  }

  private def parseRaw(raw: String): RawResponse = {
    val headerEnd = raw.indexOf("\r\n\r\n")
    if headerEnd < 0 then throw new EOFException(s"missing header terminator in response: $raw")
    val lines = raw.substring(0, headerEnd).split("\r\n", -1).toList
    val statusLine = lines.headOption.getOrElse(throw new EOFException("no response status line"))
    val headers = lines.tail.flatMap { line =>
      val colon = line.indexOf(':')
      if colon > 0 then Some(line.substring(0, colon).trim -> line.substring(colon + 1).trim)
      else None
    }
    RawResponse(statusLine, headers, raw.substring(headerEnd + 4))
  }

  private def exchange(address: ServerAddress, method: String): RawResponse = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(3000)
      val out = socket.getOutputStream
      val request = s"$method / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
      out.write(request.getBytes(StandardCharsets.US_ASCII))
      out.flush()
      val raw = new String(socket.getInputStream.readAllBytes(), StandardCharsets.ISO_8859_1)
      parseRaw(raw)
    } finally Try(socket.close()): Unit
  }

  private def fetch(response: Response[Body], method: String = "GET"): RawResponse =
    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(_ => Eru.succeed(response)) { server =>
        server.start.map(address => exchange(address, method))
      }
      .assertSuccess

  private def withHeaders(entries: (String, String)*): Headers =
    entries.foldLeft(Headers.empty) { case (headers, (name, value)) =>
      headers.add(name, value).assertSuccess
    }

  private def trailerBody(
    chunks: ChunkStream = ChunkStream.fromString("hello"),
    contentLength: Option[Long] = None,
    trailers: Eru[HttpError, List[(String, String)]] = Eru.succeed(List("X-Checksum" -> "abc", "X-Trace" -> "1"))
  ): Body =
    Body.StreamWithTrailers(Eru.succeed(chunks), contentLength, None, trailers)

  test("chunked response writes the trailer section after the final zero chunk") {
    val response = fetch(Response.ok(trailerBody()))
    assertEquals(response.statusLine, "HTTP/1.1 200 OK")
    assertEquals(response.header(HeaderNames.TransferEncoding), Some("chunked"))
    assertEquals(response.header(HeaderNames.ContentLength), None)
    assertEquals(response.body, "5\r\nhello\r\n0\r\nX-Checksum: abc\r\nX-Trace: 1\r\n\r\n")
  }

  test("empty body with trailers writes only the final zero chunk and trailer section") {
    val response = fetch(
      Response.ok(
        trailerBody(
          chunks = ChunkStream.empty,
          trailers = Eru.succeed(List("X-Checksum" -> "abc"))
        )
      )
    )
    assertEquals(response.statusLine, "HTTP/1.1 200 OK")
    assertEquals(response.body, "0\r\nX-Checksum: abc\r\n\r\n")
  }

  test("fixed-length trailer bodies are rejected with 500 before headers and pull nothing") {
    var chunkPulled = false
    var trailerEvaluated = false
    val chunks = ChunkStream.eval(Eru.effectTotal {
      chunkPulled = true
      ChunkStream.fromString("hello")
    })
    val trailers = Eru.effectTotal {
      trailerEvaluated = true
      List("X-Checksum" -> "abc")
    }

    val cases = List(
      "declared contentLength" -> Response.ok(
        Body.StreamWithTrailers(Eru.succeed(chunks), Some(5L), None, trailers)
      ),
      "explicit Content-Length header" -> Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "5"),
        Body.StreamWithTrailers(Eru.succeed(chunks), None, None, trailers)
      )
    )

    cases.foreach { case (label, responseBody) =>
      val response = fetch(responseBody)
      assertEquals(response.statusLine, "HTTP/1.1 500 Internal Server Error", label)
      assertEquals(response.header(HeaderNames.ContentLength), Some("21"), label)
      assertEquals(response.header(HeaderNames.TransferEncoding), None, label)
      assertEquals(response.body, "Internal Server Error", label)
      assert(!chunkPulled, s"$label must not pull chunks")
      assert(!trailerEvaluated, s"$label must not evaluate trailers")
    }
  }

  test("204 and 304 carrying trailer bodies are rejected with 500 and pull nothing") {
    List(StatusCode.NoContent -> "204", StatusCode.NotModified -> "304").foreach { case (status, label) =>
      var trailerEvaluated = false
      val trailers = Eru.effectTotal {
        trailerEvaluated = true
        List("X-Checksum" -> "abc")
      }
      val response = fetch(Response(status, Headers.empty, trailerBody(trailers = trailers)))
      assertEquals(response.statusLine, "HTTP/1.1 500 Internal Server Error", label)
      assertEquals(response.body, "Internal Server Error", label)
      assert(!trailerEvaluated, s"$label must not evaluate trailers")
    }
  }

  test("HEAD response with a trailer body writes headers only and pulls or evaluates nothing") {
    val pulls = new java.util.concurrent.atomic.AtomicInteger(0)
    val trailerEvaluations = new java.util.concurrent.atomic.AtomicInteger(0)
    val chunks = ChunkStream.eval(Eru.effectTotal {
      pulls.incrementAndGet(): Unit
      ChunkStream.fromString("hello")
    })
    val trailers = Eru.effectTotal {
      trailerEvaluations.incrementAndGet(): Unit
      List("X-Checksum" -> "abc", "X-Trace" -> "1")
    }
    val head = fetch(Response.ok(trailerBody(chunks = chunks, trailers = trailers)), method = "HEAD")
    val get = fetch(Response.ok(trailerBody()), method = "GET")
    assertEquals(head.statusLine, "HTTP/1.1 200 OK")
    assertEquals(head.header(HeaderNames.TransferEncoding), Some("chunked"))
    assertEquals(head.header(HeaderNames.ContentLength), None)
    assertEquals(head.body, "")
    assertEquals(pulls.get(), 0, "HEAD must not pull the body stream")
    assertEquals(trailerEvaluations.get(), 0, "HEAD must not evaluate the trailer producer")
    assertEquals(get.body, "5\r\nhello\r\n0\r\nX-Checksum: abc\r\nX-Trace: 1\r\n\r\n")
  }

  test("post-header trailer failures close the connection without a final zero chunk") {
    val cases = List(
      "trailer effect failure" -> Eru.fail(HttpError.NetworkError("trailer producer failed", None)),
      "forbidden trailer field" -> Eru.succeed(List("Content-Length" -> "5")),
      "oversized trailer field" -> Eru.succeed(List("X" -> ("a" * 8160)))
    )

    cases.foreach { case (label, trailers) =>
      val response = fetch(Response.ok(trailerBody(trailers = trailers)))
      assertEquals(response.statusLine, "HTTP/1.1 200 OK", label)
      assertEquals(response.header(HeaderNames.TransferEncoding), Some("chunked"), label)
      assertEquals(response.body, "5\r\nhello\r\n", s"$label must fail before the final zero chunk")
    }
  }
}
