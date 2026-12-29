package org.ardaproject.eru.http.server.hostile

import java.io.EOFException
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.hostile.HostileTestBase
import org.ardaproject.eru.http.server.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** Hostile HTTP/1.1 response trailer cases: malformed generated trailers, producer failure,
  * declared content length rejection, and bodyless responses carrying trailer bodies.
  */
class Http1ResponseTrailerHostileSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private final case class RawResponse(statusLine: String, headers: List[(String, String)], body: String) {
    def status: Int = statusLine.split(" ", 3)(1).toInt
    def header(name: String): Option[String] =
      headers.collectFirst { case (n, v) if n.equalsIgnoreCase(name) => v }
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

  private def exchange(response: Response[Body], method: String = "GET"): RawResponse = {
    val outcome = HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(_ => Eru.succeed(response)) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val socket = new Socket(address.host, address.port)
            try {
              socket.setSoTimeout(3000)
              val request = s"$method / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
              socket.getOutputStream.write(request.getBytes(StandardCharsets.US_ASCII))
              socket.getOutputStream.flush()
              val raw = new String(socket.getInputStream.readAllBytes(), StandardCharsets.ISO_8859_1)
              parseRaw(raw)
            } finally Try(socket.close()): Unit
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
    outcome
  }

  private def withHeaders(entries: (String, String)*): Headers =
    entries.foldLeft(Headers.empty) { case (acc, (name, value)) =>
      acc.add(name, value).assertSuccess
    }

  private def trailerBody(
    chunks: ChunkStream = ChunkStream.fromString("hello"),
    contentLength: Option[Long] = None,
    trailers: Eru[HttpError, List[(String, String)]] = Eru.succeed(List("X-Checksum" -> "abc"))
  ): Body =
    Body.StreamWithTrailers(Eru.succeed(chunks), contentLength, None, trailers)

  test("HTTP/1.1 response trailer malformation and producer failure emit no partial trailer block") {
    requireHostileMode()
    val cases: List[(String, Eru[HttpError, List[(String, String)]])] = List(
      "trailer effect failure" -> Eru.fail(HttpError.NetworkError("secret trailer failure", None)),
      "forbidden field" -> Eru.succeed(List("Content-Length" -> "5")),
      "pseudo-header field" -> Eru.succeed(List(":path" -> "/evil")),
      "invalid field name" -> Eru.succeed(List("X Bad" -> "v")),
      "invalid field value" -> Eru.succeed(List("X-Test" -> "bad\r\nvalue")),
      "65 fields" -> Eru.succeed((1 to 65).toList.map(i => s"X-T$i" -> "v")),
      "over 8 KiB" -> Eru.succeed(List("X-Big" -> ("a" * 8160)))
    )

    cases.foreach { case (label, trailers) =>
      val response = exchange(Response.ok(trailerBody(trailers = trailers)))
      assertEquals(response.status, 200, label)
      assertEquals(response.header(HeaderNames.TransferEncoding), Some("chunked"), label)
      assertEquals(response.body, "5\r\nhello\r\n", s"$label must fail before the final zero chunk")
      assert(!response.body.contains("Content-Length"), s"$label leaked trailer bytes")
      assert(!response.body.contains("secret trailer failure"), s"$label leaked exception text")
    }
  }

  test("HTTP/1.1 trailer body with declared contentLength or Content-Length answers 500 before headers") {
    requireHostileMode()
    val cases: List[(String, Option[Long], Headers)] = List(
      ("declared contentLength", Some(5L), Headers.empty),
      ("explicit Content-Length", None, withHeaders(HeaderNames.ContentLength -> "5"))
    )
    cases.foreach { case (label, length, headers) =>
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
      val response = exchange(
        Response(StatusCode.Ok, headers, Body.StreamWithTrailers(Eru.succeed(chunks), length, None, trailers))
      )
      assertEquals(response.status, 500, label)
      assertEquals(response.body, "Internal Server Error", label)
      assertEquals(response.header(HeaderNames.TransferEncoding), None, label)
      assertEquals(pulls.get(), 0, s"$label must not pull chunks")
      assertEquals(trailerEvaluations.get(), 0, s"$label must not evaluate trailers")
    }
  }

  test("HTTP/1.1 204 and 304 carrying trailer bodies answer 500 before headers and evaluate nothing") {
    requireHostileMode()
    List(StatusCode.NoContent -> "204", StatusCode.NotModified -> "304").foreach { case (status, label) =>
      val trailerEvaluations = new AtomicInteger(0)
      val trailers = Eru.effectTotal {
        trailerEvaluations.incrementAndGet(): Unit
        List("X-Checksum" -> "abc")
      }
      val response = exchange(Response(status, Headers.empty, trailerBody(trailers = trailers)))
      assertEquals(response.status, 500, label)
      assertEquals(response.body, "Internal Server Error", label)
      assertEquals(trailerEvaluations.get(), 0, s"$label must not evaluate trailers")
    }
  }

  test("HTTP/1.1 valid response trailer control writes the section after the final zero chunk") {
    requireHostileMode()
    val response = exchange(Response.ok(trailerBody()))
    assertEquals(response.status, 200)
    assertEquals(response.header(HeaderNames.TransferEncoding), Some("chunked"))
    assertEquals(response.body, "5\r\nhello\r\n0\r\nX-Checksum: abc\r\n\r\n")
  }
}
