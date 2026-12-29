package org.ardaproject.eru.http.server

import munit.FunSuite

import java.io.{ByteArrayOutputStream, DataInputStream, EOFException}
import java.net.{InetSocketAddress, Socket, SocketTimeoutException}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.H2ErrorCode
import org.ardaproject.eru.http.server.H2StreamingTestSupport.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** Tests for the server response-write deadline (`HttpServerConfig.responseWriteTimeout`).
  *
  * Covers stalled HTTP/1.1 response writes (chunked and fixed), stalled HTTP/2 frame writes and
  * send-window waits, healthy SSE idle gaps larger than the timeout, and shutdown interaction. The
  * deadline bounds one pending write or window wait; idle gaps with no write pending do not trip
  * it, and shutdown remains bounded by `gracefulShutdownTimeout`.
  */
class ResponseWriteTimeoutSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private def sleepMillis(millis: Long): Unit = {
    val _ = Eru.effect { Thread.sleep(millis); () }.attempt.unsafeRunSync()
  }

  private def endlessChunks(pulls: AtomicInteger, chunk: Chunk): ChunkStream = {
    def loop(): ChunkStream =
      ChunkStream.eval(
        Eru.effect { pulls.incrementAndGet(): Unit }.attempt.map(_ => ChunkStream.single(chunk) ++ loop())
      )
    loop()
  }

  private def readAllUntilEof(socket: Socket): Array[Byte] = {
    val collected = new ByteArrayOutputStream()
    val buffer = new Array[Byte](8192)
    var done = false
    while !done do {
      val n =
        try socket.getInputStream.read(buffer)
        catch {
          case e: SocketTimeoutException => throw e
          case _: java.io.IOException => -1
        }
      if n < 0 then done = true
      else collected.write(buffer, 0, n)
    }
    collected.toByteArray
  }

  private def readUntilMarker(socket: Socket, marker: Array[Byte]): Array[Byte] = {
    val collected = new ByteArrayOutputStream()
    val buffer = new Array[Byte](4096)
    var done = false
    while !done do {
      val n = socket.getInputStream.read(buffer)
      if n < 0 then done = true
      else {
        collected.write(buffer, 0, n)
        val bytes = collected.toByteArray
        if bytes.length >= marker.length && java.util.Arrays.equals(
            java.util.Arrays.copyOfRange(bytes, bytes.length - marker.length, bytes.length),
            marker
          )
        then done = true
      }
    }
    collected.toByteArray
  }

  private def stalledChunkedHandler(pulls: AtomicInteger): RequestHandler = {
    val chunk = Chunk.fromString("x" * (32 * 1024))
    _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(endlessChunks(pulls, chunk)), None)))
  }

  test("HTTP/1.1 stalled chunked response write times out, closes, and stops pulls") {
    val pulls = new AtomicInteger(0)
    val cfg = HttpServerConfig.localhost
      .withPort(0)
      .withResponseWriteTimeout(300.millis)
      .copy(acceptorThreads = 1, maxConnections = 16)

    HttpServer
      .scoped(cfg)(stalledChunkedHandler(pulls)) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val socket = new Socket()
            socket.setReceiveBufferSize(4096)
            socket.connect(new InetSocketAddress(address.host, address.port))
            try {
              socket.setSoTimeout(4000)
              val out = socket.getOutputStream
              out.write("GET /stream HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"))
              out.flush()

              // Leave the response unread so the server socket send buffer fills and the write blocks.
              sleepMillis(1500)

              val started = System.nanoTime()
              val bytes = readAllUntilEof(socket)
              val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
              val text = new String(bytes, "ISO-8859-1")
              assert(text.startsWith("HTTP/1.1 200"), s"expected response headers, got: ${text.take(80)}")
              assert(
                !text.endsWith("0\r\n\r\n"),
                "expired connection must not deliver the terminal successful chunk"
              )
              assert(elapsedMillis < 2500L, s"slow consumer close took ${elapsedMillis}ms")
              val pullsAtClose = pulls.get()
              assert(pullsAtClose > 0, "handler stream should have been pulled before the stall")
              sleepMillis(300)
              assertEquals(pulls.get(), pullsAtClose, "no handler pulls may run after the write timeout")
            } finally Try(socket.close()): Unit
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("HTTP/1.1 stalled fixed in-memory response write times out and closes") {
    val fixed = new Array[Byte](16 * 1024 * 1024)
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.Binary(Bytes.fromArray(fixed), None)))
    val cfg = HttpServerConfig.localhost
      .withPort(0)
      .withResponseWriteTimeout(300.millis)
      .copy(acceptorThreads = 1, maxConnections = 16)

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val socket = new Socket()
            socket.setReceiveBufferSize(4096)
            socket.connect(new InetSocketAddress(address.host, address.port))
            try {
              socket.setSoTimeout(4000)
              val out = socket.getOutputStream
              out.write("GET /fixed HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"))
              out.flush()
              sleepMillis(1500)
              val started = System.nanoTime()
              val bytes = readAllUntilEof(socket)
              val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
              val text = new String(bytes, "ISO-8859-1")
              assert(text.startsWith("HTTP/1.1 200"), s"expected response headers, got: ${text.take(80)}")
              assert(elapsedMillis < 2500L, s"slow consumer close took ${elapsedMillis}ms")
              assert(
                bytes.length < fixed.length + 1024,
                s"fixed body should be truncated by timeout close, got ${bytes.length} bytes"
              )
            } finally Try(socket.close()): Unit
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("HTTP/1.1 healthy SSE idle gap larger than responseWriteTimeout delivers both events and keeps the connection") {
    val first = "data: one\n\n"
    val second = "data: two\n\n"
    val events: ChunkStream =
      ChunkStream.fromString(first) ++ ChunkStream.eval(
        Eru.effect { Thread.sleep(600); () }.attempt
          .map(_ => ChunkStream.fromString(second))
      )
    val handler: RequestHandler = req =>
      if req.uri.path == "/sse" then
        Response
          .sse(events)
          .mapError(e => HttpError.InvalidResponse(InvalidResponse(s"SSE setup failed: $e", "RFC 9110 Section 15.6.1")))
      else Eru.succeed(Response.ok(Body.text("ok")))
    val cfg = HttpServerConfig.localhost
      .withPort(0)
      .withResponseWriteTimeout(200.millis)
      .copy(acceptorThreads = 1, maxConnections = 16)

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val socket = new Socket(address.host, address.port)
            try {
              socket.setSoTimeout(5000)
              val out = socket.getOutputStream
              out.write("GET /sse HTTP/1.1\r\nHost: x\r\nConnection: keep-alive\r\n\r\n".getBytes("US-ASCII"))
              out.flush()
              val firstResponse = readUntilMarker(socket, "0\r\n\r\n".getBytes("US-ASCII"))
              val firstText = new String(firstResponse, UTF_8)
              assert(firstText.contains("data: one"), s"first SSE event missing: $firstText")
              assert(firstText.contains("data: two"), s"second SSE event missing: $firstText")

              out.write("GET /ok HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"))
              out.flush()
              val secondText = new String(readAllUntilEof(socket), UTF_8)
              assert(secondText.startsWith("HTTP/1.1 200"), s"connection should stay open, got: ${secondText.take(80)}")
              assert(secondText.contains("ok"), s"second response body missing: $secondText")
            } finally Try(socket.close()): Unit
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("shutdown bounds an HTTP/1.1 blocked response write despite a longer responseWriteTimeout") {
    val pulls = new AtomicInteger(0)
    val cfg = HttpServerConfig.localhost
      .withPort(0)
      .withResponseWriteTimeout(60.seconds)
      .withGracefulShutdownTimeout(500.millis)
      .copy(acceptorThreads = 1, maxConnections = 16)
    val server = HttpServer.create(cfg, stalledChunkedHandler(pulls)).assertSuccess
    val address = server.start.assertSuccess
    val socket = new Socket()
    try {
      socket.setReceiveBufferSize(4096)
      socket.connect(new InetSocketAddress(address.host, address.port))
      socket.setSoTimeout(4000)
      val out = socket.getOutputStream
      out.write("GET /stream HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"))
      out.flush()
      val deadline = System.nanoTime() + 3_000_000_000L
      while pulls.get() == 0 && System.nanoTime() < deadline do Thread.sleep(5)
      assert(pulls.get() > 0, "server should have started streaming before shutdown")
      sleepMillis(300)

      val started = System.nanoTime()
      server.shutdown.assertSuccess
      val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
      assert(elapsedMillis < 2500L, s"shutdown took ${elapsedMillis}ms with gracefulShutdownTimeout 500ms")
      val closedText = new String(readAllUntilEof(socket), "ISO-8859-1")
      assert(!closedText.endsWith("0\r\n\r\n"), "shutdown must close a stalled response, not complete it")
      val pullsAfterShutdown = pulls.get()
      sleepMillis(200)
      assertEquals(pulls.get(), pullsAfterShutdown, "no more pulls after shutdown")
    } finally {
      Try(socket.close()): Unit
      Try(server.shutdown.assertSuccess): Unit
    }
  }

  test("HTTP/2 send-window wait times out with GOAWAY(NoError), closes, and stops pulls") {
    val pulls = new AtomicInteger(0)
    val chunk = Chunk.fromString("p" * 4096)
    val handler: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(endlessChunks(pulls, chunk)), None)))

    withTlsH2Server(handler, _.withResponseWriteTimeout(300.millis)) { address =>
      withRawH2(address, clientSettings = List((4, 0))) { (_, out, in) =>
        sendRequest(out, 1, address, path = "/stream")
        out.flush()
        val frames = readFramesUntil(in, maxFrames = 64)(_.frameType == FrameGoAway)
        val goaway = frames.find(_.frameType == FrameGoAway)
        assert(goaway.isDefined, s"expected GOAWAY on send-window timeout; frames: ${describe(frames)}")
        assertEquals(goaway.flatMap(_.goAwayErrorCode), Some(H2ErrorCode.NoError.value))
        assert(
          !frames.exists(f => f.streamId == 1 && f.frameType == FrameData && f.isEndStream),
          s"timed-out stream must not end successfully; frames: ${describe(frames)}"
        )
        val eof = {
          try {
            val next = readFrame(in)
            fail(s"connection stayed open after timeout GOAWAY: $next")
          } catch {
            case _: EOFException | _: java.io.IOException => true
          }
        }
        assert(eof, "connection must close after timeout GOAWAY")
        val pullsAtClose = pulls.get()
        assert(pullsAtClose <= 2, s"unexpected pulls before wait timeout: $pullsAtClose")
        Thread.sleep(250)
        assertEquals(pulls.get(), pullsAtClose, "no pulls may run after the wait timeout")
      }
    }
  }

  test("HTTP/2 stalled frame write times out and closes the connection") {
    val pulls = new AtomicInteger(0)
    val chunk = Chunk.fromString("q" * (64 * 1024))
    val handler: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(endlessChunks(pulls, chunk)), None)))

    withTlsH2Server(handler, _.withResponseWriteTimeout(300.millis)) { address =>
      withRawH2(address) { (tls, out, _) =>
        // Grant a large send window so the stall is in the socket write, not flow control.
        // openRawH2 already sent default SETTINGS; send a large initial window update for the
        // connection and raise the stream window via a fresh SETTINGS frame.
        writeFrame(out, FrameSettings, 0, 0, settingsPayload(List((4, 64 * 1024 * 1024))))
        writeFrame(
          out,
          FrameWindowUpdate,
          0,
          0,
          ByteBuffer.allocate(4).putInt(64 * 1024 * 1024).array()
        )
        sendRequest(out, 1, address, path = "/stream")
        out.flush()

        // Do not read: the server fills the socket and its frame write blocks until timeout.
        Thread.sleep(1500)
        tls.setSoTimeout(5000)
        val started = System.nanoTime()
        val buffer = new Array[Byte](8192)
        var done = false
        var total = 0L
        while !done do {
          val n =
            try tls.getInputStream.read(buffer)
            catch {
              case e: SocketTimeoutException => throw e
              case _: java.io.IOException => -1
            }
          if n < 0 then done = true
          else total += n
        }
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
        assert(elapsedMillis < 2500L, s"frame write timeout close took ${elapsedMillis}ms")
        assert(total > 0, "expected response bytes before the stalled write was cut")
        val pullsAtClose = pulls.get()
        assert(pullsAtClose > 0, "expected at least one pulled chunk")
        Thread.sleep(250)
        assertEquals(pulls.get(), pullsAtClose, "no pulls may run after the frame write timeout")
      }
    }
  }

  test("HTTP/2 healthy SSE idle gap larger than responseWriteTimeout delivers both events and keeps the connection") {
    val first = "data: one\n\n"
    val second = "data: two\n\n"
    val events: ChunkStream =
      ChunkStream.fromString(first) ++ ChunkStream.eval(
        Eru.effect { Thread.sleep(600); () }.attempt
          .map(_ => ChunkStream.fromString(second))
      )
    val handler: RequestHandler = req =>
      if req.uri.path == "/sse" then
        Response
          .sse(events)
          .mapError(e => HttpError.InvalidResponse(InvalidResponse(s"SSE setup failed: $e", "RFC 9110 Section 15.6.1")))
      else Eru.succeed(Response.ok(Body.text("ok")))

    withTlsH2Server(handler, _.withResponseWriteTimeout(200.millis)) { address =>
      val (channel, connection) = connectH2Client(address)
      try {
        val streamId = connection.sendRequest("GET", "/sse", s"${address.host}:${address.port}").assertSuccess
        val (headers, bodyStream) = connection
          .receiveResponseStreaming(streamId, 1024 * 1024)
          .timeout(Duration.ofSeconds(5))
          .assertSuccess
        assertEquals(headers.collectFirst { case (":status", v) => v }, Some("200"))
        val stream = bodyStream.getOrElse(fail("expected streaming body"))
        val builder = new StringBuilder
        var current = stream
        var done = false
        while !done do {
          streamPull(current) match {
            case None => done = true
            case Some((chunk, rest)) =>
              builder.append(chunk.asString())
              current = rest
          }
        }
        assertEquals(builder.toString(), first + second)
        assert(!channel.underlyingSocket.isClosed, "connection should stay open after healthy idle gap")

        val secondStreamId = connection.sendRequest("GET", "/ok", s"${address.host}:${address.port}").assertSuccess
        val (secondHeaders, secondBody) = connection
          .receiveResponseStreaming(secondStreamId, 1024 * 1024)
          .timeout(Duration.ofSeconds(5))
          .assertSuccess
        assertEquals(secondHeaders.collectFirst { case (":status", v) => v }, Some("200"))
        assert(secondBody.isDefined || secondHeaders.nonEmpty)
      } finally Try(channel.close()): Unit
    }
  }

  private def streamPull(stream: ChunkStream): Option[(Chunk, ChunkStream)] =
    stream.pull.timeout(Duration.ofSeconds(5)).assertSuccess

  test("shutdown bounds an HTTP/2 zero-window wait despite a longer responseWriteTimeout") {
    val pulls = new AtomicInteger(0)
    val chunk = Chunk.fromString("z" * 1024)
    val handler: RequestHandler =
      _ => Eru.succeed(Response.ok(Body.Stream(Eru.succeed(endlessChunks(pulls, chunk)), None)))

    val handle = startTlsH2Server(
      handler,
      _.withResponseWriteTimeout(60.seconds).withGracefulShutdownTimeout(500.millis)
    )
    try {
      val client = new Socket(handle.address.host, handle.address.port)
      try {
        trustAllSocketFactory.createSocket(client, handle.address.host, handle.address.port, true) match {
          case tls: SSLSocket =>
            val params = tls.getSSLParameters
            params.setApplicationProtocols(Array("h2"))
            tls.setSSLParameters(params)
            tls.setSoTimeout(4000)
            tls.startHandshake()
            val out = tls.getOutputStream
            out.write(ClientPreface)
            writeFrame(out, FrameSettings, 0, 0, settingsPayload(List((4, 0))))
            sendRequest(out, 1, handle.address, path = "/stream")
            out.flush()
            val in = new DataInputStream(tls.getInputStream)
            val headers = readFramesUntil(in, maxFrames = 16)(f => f.streamId == 1 && f.frameType == FrameHeaders)
            assertEquals(
              headers
                .find(f => f.streamId == 1 && f.frameType == FrameHeaders)
                .map(f => decodeHeaders(f).collectFirst { case (":status", v) => v }),
              Some(Some("200"))
            )
            val deadline = System.nanoTime() + 3_000_000_000L
            while pulls.get() == 0 && System.nanoTime() < deadline do Thread.sleep(5)
            assert(pulls.get() > 0, "server should have pulled a chunk before parking on the zero window")

            val started = System.nanoTime()
            handle.server.shutdown.assertSuccess
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
            assert(elapsedMillis < 2500L, s"shutdown took ${elapsedMillis}ms with gracefulShutdownTimeout 500ms")
            val pullsAfterShutdown = pulls.get()
            Thread.sleep(200)
            assertEquals(pulls.get(), pullsAfterShutdown, "no pulls may run after shutdown")
            val eof =
              try {
                readFrame(in)
                false
              } catch {
                case _: EOFException | _: java.io.IOException => true
              }
            assert(eof, "socket must close on shutdown")
          case other => fail(s"expected an SSLSocket, got: ${other.getClass.getName}")
        }
      } finally Try(client.close()): Unit
    } finally handle.shutdown()
  }
}
