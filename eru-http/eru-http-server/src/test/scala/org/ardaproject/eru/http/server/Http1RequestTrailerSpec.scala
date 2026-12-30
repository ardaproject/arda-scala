package org.ardaproject.eru.http.server

import munit.FunSuite

import java.io.{ByteArrayOutputStream, EOFException, InputStream}
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import scala.collection.mutable.ListBuffer
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** HTTP/1.1 server integration tests for `Request.trailers` surfacing. */
class Http1RequestTrailerSpec extends FunSuite {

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
    def header(name: String): Option[String] =
      headers.collectFirst { case (n, v) if n.equalsIgnoreCase(name) => v }
  }

  private def parseRaw(raw: String): RawResponse = {
    val headerEnd = raw.indexOf("\r\n\r\n")
    if headerEnd < 0 then throw new EOFException(s"missing header terminator in response: $raw")
    val lines = raw.substring(0, headerEnd).split("\r\n", -1).toList
    val headers = lines.tail.flatMap { line =>
      val colon = line.indexOf(':')
      if colon > 0 then Some(line.substring(0, colon).trim -> line.substring(colon + 1).trim)
      else None
    }
    RawResponse(
      lines.headOption.getOrElse(throw new EOFException("no status line")),
      headers,
      raw.substring(headerEnd + 4)
    )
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

  private def withServer[A](handler: RequestHandler)(script: ServerAddress => A): A =
    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect(script(address)).mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess

  private def render(state: InboundTrailers.State): String = state match {
    case InboundTrailers.State.Unavailable => "Unavailable"
    case InboundTrailers.State.Available(fields) =>
      "Available(" + fields.map { case (n, v) => s"$n:$v" }.mkString(",") + ")"
    case InboundTrailers.State.Failed(error) => s"Failed(${error.message})"
  }

  private def fieldsText(fields: List[(String, String)]): String =
    fields.map { case (n, v) => s"$n:$v" }.mkString(";")

  private def consumeAll(stream: Body.Stream): Eru[HttpError, String] =
    stream.chunks.flatMap { initial =>
      def loop(current: ChunkStream, acc: StringBuilder): Eru[HttpError, String] =
        current.pull.flatMap {
          case None => Eru.succeed(acc.toString)
          case Some((chunk, rest)) => loop(rest, acc.append(chunk.asString(Charset.UTF8)))
        }
      loop(initial, new StringBuilder)
    }

  private def postRequest(path: String, trailerLines: String, connection: String = "keep-alive"): String =
    s"POST $path HTTP/1.1\r\n" +
      "Host: x\r\n" +
      "Transfer-Encoding: chunked\r\n" +
      s"Connection: $connection\r\n" +
      "\r\n" +
      "5\r\nhello\r\n" +
      "0\r\n" +
      trailerLines +
      "\r\n"

  private def followUpRequest(path: String, connection: String): String =
    s"GET $path HTTP/1.1\r\nHost: x\r\nConnection: $connection\r\n\r\n"

  test("valid chunked request trailers surface for buffered and streaming consumers and keep the pipeline aligned") {
    val handler: RequestHandler = req =>
      if req.uri.path == "/follow" then Eru.succeed(Response.ok(Body.Text("follow")))
      else
        req.body match {
          case stream: Body.Stream =>
            val consume =
              if req.uri.path == "/streaming" then consumeAll(stream) else stream.asString()
            consume.flatMap(_ =>
              req.trailers.read.map {
                case InboundTrailers.State.Available(fields) =>
                  Response.ok(Body.Text(fieldsText(fields)))
                case other =>
                  Response(StatusCode.InternalServerError, Headers.empty, Body.Text(render(other)))
              }
            )
          case _ => Eru.succeed(Response(StatusCode.InternalServerError, Headers.empty, Body.Text("no stream")))
        }

    withServer(handler) { address =>
      val socket = new Socket(address.host, address.port)
      try {
        socket.setSoTimeout(3000)
        val out = socket.getOutputStream
        val in = socket.getInputStream
        val paths = List("/buffered", "/streaming")
        paths.foreach { path =>
          val request = postRequest(path, "X-A: one\r\nX-B: two\r\n") + followUpRequest("/follow", "keep-alive")
          out.write(request.getBytes(StandardCharsets.US_ASCII))
          out.flush()
          val first = readResponse(in)
          val second = readResponse(in)
          assertEquals(first.status, 200, s"$path first response status")
          assertEquals(first.body, "X-A:one;X-B:two", s"$path trailer fields")
          assertEquals(second.status, 200, s"$path follow-up status")
          assertEquals(second.body, "follow", s"$path follow-up body")
        }
      } finally Try(socket.close()): Unit
    }
  }

  test("handler reads Unavailable before and after a partial pull and Available(fields) after clean None") {
    val handler: RequestHandler = req =>
      req.body match {
        case stream: Body.Stream =>
          req.trailers.read.flatMap { before =>
            stream.chunks.flatMap { initial =>
              initial.pull.flatMap {
                case None => Eru.succeed(Response(StatusCode.InternalServerError, Headers.empty, Body.Text("empty")))
                case Some((_, rest)) =>
                  req.trailers.read.flatMap { afterFirst =>
                    def drain(current: ChunkStream): Eru[HttpError, Unit] =
                      current.pull.flatMap {
                        case None => Eru.unit
                        case Some((_, next)) => drain(next)
                      }
                    drain(rest).flatMap { _ =>
                      req.trailers.read.map { afterEnd =>
                        Response.ok(
                          Body.Text(s"${render(before)}|${render(afterFirst)}|${render(afterEnd)}")
                        )
                      }
                    }
                  }
              }
            }
          }
        case _ => Eru.succeed(Response(StatusCode.InternalServerError, Headers.empty, Body.Text("no stream")))
      }

    withServer(handler) { address =>
      val socket = new Socket(address.host, address.port)
      try {
        socket.setSoTimeout(3000)
        val req =
          "POST /partial HTTP/1.1\r\n" +
            "Host: x\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "Connection: close\r\n" +
            "\r\n" +
            "3\r\nabc\r\n" +
            "3\r\ndef\r\n" +
            "0\r\n" +
            "X-A: one\r\n" +
            "X-B: two\r\n" +
            "\r\n"
        socket.getOutputStream.write(req.getBytes(StandardCharsets.US_ASCII))
        socket.getOutputStream.flush()
        val response = readResponse(socket.getInputStream)
        assertEquals(response.status, 200)
        assertEquals(
          response.body,
          "Unavailable|Unavailable|Available(X-A:one,X-B:two)"
        )
      } finally Try(socket.close()): Unit
    }
  }

  test("handler returning with an unconsumed body reads Unavailable and the response forces Connection: close") {
    val handler: RequestHandler = req =>
      req.trailers.read.map { state =>
        Response.ok(Body.Text(render(state)))
      }

    withServer(handler) { address =>
      val socket = new Socket(address.host, address.port)
      try {
        socket.setSoTimeout(3000)
        socket.getOutputStream.write(postRequest("/unconsumed", "X-A: one\r\n").getBytes(StandardCharsets.US_ASCII))
        socket.getOutputStream.flush()
        val response = readResponse(socket.getInputStream)
        assertEquals(response.status, 200)
        assertEquals(response.body, "Unavailable")
        assertEquals(response.header("Connection").map(_.toLowerCase), Some("close"))
      } finally Try(socket.close()): Unit
    }
  }

  test("invalid chunked trailers keep the 400 response and publish Failed with no Available fields") {
    val cases = List(
      ("forbidden", "Content-Length: 5\r\n", "forbidden in the trailer section"),
      ("oversized", s"X: ${"a" * 8160}\r\n", "exceeds 8192 bytes"),
      ("pseudo-header", ":path: /evil\r\n", "Malformed trailer line: :path: /evil")
    )

    cases.foreach { case (label, trailerLines, expectedFragment) =>
      val before = new AtomicReference[String]("")
      val after = new AtomicReference[String]("")

      val handler: RequestHandler = req =>
        req.body match {
          case stream: Body.Stream =>
            req.trailers.read.flatMap { beforeState =>
              Eru.effectTotal { before.set(render(beforeState)): Unit }.flatMap { _ =>
                stream.asString().attempt.flatMap {
                  case Result.Failure(error) =>
                    req.trailers.read.flatMap { afterState =>
                      Eru.effectTotal { after.set(render(afterState)): Unit }
                        .flatMap(_ => Eru.fail(error))
                    }
                  case Result.Success(_) =>
                    req.trailers.read.flatMap { afterState =>
                      Eru.effectTotal { after.set(render(afterState)): Unit }
                        .map(_ =>
                          Response(StatusCode.InternalServerError, Headers.empty, Body.Text("unexpected success"))
                        )
                    }
                }
              }
            }
          case _ => Eru.succeed(Response(StatusCode.InternalServerError, Headers.empty, Body.Text("no stream")))
        }

      withServer(handler) { address =>
        val socket = new Socket(address.host, address.port)
        try {
          socket.setSoTimeout(3000)
          socket.getOutputStream.write(
            postRequest("/invalid", trailerLines, connection = "close").getBytes(StandardCharsets.US_ASCII)
          )
          socket.getOutputStream.flush()
          val response = readResponse(socket.getInputStream)
          assertEquals(response.status, 400, s"$label must keep the 400 response")
        } finally Try(socket.close()): Unit
      }

      assertEquals(before.get(), "Unavailable", s"$label before pull")
      assert(after.get().startsWith("Failed("), s"$label after pull: ${after.get()}")
      assert(after.get().contains(expectedFragment), s"$label after pull: ${after.get()}")
      assert(!after.get().contains("Available"), s"$label must not expose Available: ${after.get()}")
    }
  }

  test("HEAD request without a body reports Available(Nil) and the response stays headers-only") {
    val observed = new AtomicReference[String]("")
    val handler: RequestHandler = req =>
      req.trailers.read.map { state =>
        observed.set(render(state)): Unit
        Response.ok(Body.Text("hello"))
      }

    withServer(handler) { address =>
      val socket = new Socket(address.host, address.port)
      try {
        socket.setSoTimeout(3000)
        socket.getOutputStream.write(
          "HEAD / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
        )
        socket.getOutputStream.flush()
        val raw = new String(socket.getInputStream.readAllBytes(), StandardCharsets.ISO_8859_1)
        val response = parseRaw(raw)
        assertEquals(response.status, 200)
        assertEquals(response.body, "")
        assertEquals(observed.get(), "Available()")
      } finally Try(socket.close()): Unit
    }
  }

  test("request trailer handle survives Request.copy, withBody, and a middleware copy") {
    val baseHandler: RequestHandler = req =>
      req.body match {
        case stream: Body.Stream =>
          stream.asString().flatMap { _ =>
            req.trailers.read.map {
              case InboundTrailers.State.Available(fields) =>
                Response.ok(Body.Text(fieldsText(fields)))
              case other =>
                Response(StatusCode.InternalServerError, Headers.empty, Body.Text(render(other)))
            }
          }
        case _ => Eru.succeed(Response(StatusCode.InternalServerError, Headers.empty, Body.Text("no stream")))
      }

    val copyMiddleware: Middleware = inner => req => inner(req.copy(uri = req.uri).withBody(req.body))

    withServer(copyMiddleware(baseHandler)) { address =>
      val socket = new Socket(address.host, address.port)
      try {
        socket.setSoTimeout(3000)
        socket.getOutputStream.write(
          postRequest("/copy", "X-Copy: kept\r\n", connection = "close").getBytes(StandardCharsets.US_ASCII)
        )
        socket.getOutputStream.flush()
        val response = readResponse(socket.getInputStream)
        assertEquals(response.status, 200)
        assertEquals(response.body, "X-Copy:kept")
      } finally Try(socket.close()): Unit
    }
  }
}
