package org.ardaproject.eru.http.client.hostile

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.*

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.client.*
import org.ardaproject.eru.http.client.TestHelpers.*
import org.ardaproject.eru.http.h2.*
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.eru.prelude.*

private[hostile] enum ReuseCallbackFailure {
  case CallbackFailed
}

/** Hostile client connection-reuse and scoped-stream cleanup tests.
  *
  * Covers HTTP/1.1 request `Connection: close` variants (plain, mixed-case, comma list) on chunked
  * and fixed responses through `send` and `withStreamingResponse`, HTTP/2 mid-response GOAWAY and
  * RST_STREAM removal with a fresh follow-up connection, an HTTP/2 `Connection: close` control
  * (header stripped, reuse preserved), and generic `withStreamingResponse` callback failures before
  * any stream consumption for both `E` and `HttpError` on HTTP/1.1 and HTTP/2.
  *
  * Measurement limits: `ResourceSnapshot` observes retained heap after two GC hints, platform
  * thread count (virtual threads are not included), and Unix FD count where supported. Connection
  * counts and close latches are observed by the loopback servers; timing is wall-clock in the
  * forked test JVM.
  */
class ClientReuseCleanupHostileSpec extends HostileTestBase {

  given EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    super.afterAll()
  }

  private val HeapBoundBytes = 32L * 1024 * 1024
  private val ThreadBound = 8
  private val FdBound = 8
  private val Iterations = 8

  private val chunkedHeaders =
    "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n"

  private def effect[A](body: => A): Eru[HttpError, A] =
    Eru
      .effect(body)
      .mapError(t => HttpError.NetworkError(s"Hostile reuse test helper failed: ${t.getMessage}", Some(t)))

  private def runScoped[A](label: String, config: HttpClientConfig)(use: HttpClient => Eru[HttpError, A]): A =
    HttpClient
      .scoped(config)(use)
      .timeout(java.time.Duration.ofSeconds(30))
      .attempt
      .unsafeRunSync() match {
      case Result.Success(value) => value
      case Result.Failure(error) => fail(s"$label: scoped client failed: $error")
    }

  private def httpUri(port: Int, path: String): Uri =
    Uri.parse(s"http://localhost:$port$path").assertSuccess

  private def h2Uri(port: Int, path: String = "/"): Uri =
    Uri.parse(s"https://localhost:$port$path").assertSuccess

  private def h2Config: HttpClientConfig =
    HttpClientConfig.default.withTls(TlsConfig.insecure)

  private def streamText(response: Response[Body]): Eru[HttpError, String] =
    response.body match {
      case Body.Stream(chunks, _, _) =>
        chunks.flatMap(_.toBytes).map(_.asString(Charset.UTF8))
      case stream: Body.StreamWithTrailers => stream.toBytes.map(_.asString(Charset.UTF8))
      case Body.Binary(bytes, _) => Eru.succeed(bytes.asString(Charset.UTF8))
      case Body.Text(value, _, _) => Eru.succeed(value)
      case Body.Empty => Eru.succeed("")
    }

  private def h2HeaderBlock(headers: List[(String, String)]): Array[Byte] = {
    val encoder = HpackEncoder()
    val buffer = ByteBuffer.allocate(4096)
    val _ = encoder.encode(headers, buffer).assertSuccess
    buffer.flip()
    val block = new Array[Byte](buffer.remaining)
    buffer.get(block)
    block
  }

  private val h2Status200: Array[Byte] = h2HeaderBlock(List((":status", "200")))

  private def isGoAway(frame: H2ParsedFrame): Boolean = frame match {
    case _: GoAwayFrame => true
    case _ => false
  }

  private def hasHeadersFor(frames: List[H2ParsedFrame], streamId: Int): Boolean =
    frames.exists {
      case headers: HeadersFrame => headers.streamId == streamId
      case _ => false
    }

  private def h2AwaitGoAwayCount(handle: RawH2Server.Handle, minimum: Int): Int =
    handle.awaitObserved(3000)(frames => frames.count(isGoAway) >= minimum).count(isGoAway)

  private def assertResourceBounds(
    label: String,
    delta: ResourceSnapshot,
    details: String
  ): Unit = {
    println(
      s"Client reuse/cleanup hostile $label: $details delta=$delta " +
        s"heapBytes=${delta.heapUsedBytes} nonHeapBytes=${delta.nonHeapUsedBytes} " +
        s"fds=${delta.openFileDescriptors} threads=${delta.threadCount} peakThreads=${delta.peakThreadCount} " +
        s"bounds=heap<$HeapBoundBytes threads<=$ThreadBound fds<=$FdBound " +
        "conditions=HOSTILE=true forked-test-jvm ResourceSnapshot.capture=2xSystem.gc+50ms"
    )
    assert(
      delta.heapUsedBytes < HeapBoundBytes,
      s"$label heap delta ${delta.heapUsedBytes} bytes exceeds $HeapBoundBytes"
    )
    assert(
      delta.threadCount <= ThreadBound,
      s"$label thread delta ${delta.threadCount} exceeds $ThreadBound"
    )
    if ResourceSnapshot.fdCountSupported then {
      assert(
        delta.openFileDescriptors <= FdBound,
        s"$label FD delta ${delta.openFileDescriptors} exceeds $FdBound"
      )
    }
  }

  test(
    "HTTP/1.1 request Connection: close variants remove the connection on chunked and fixed responses through send and withStreamingResponse"
  ) {
    requireHostileMode()

    val variants = List(
      ("plain", "close"),
      ("mixed-case", "ClOsE"),
      ("comma-list", "close, x-hop")
    )
    val framings = List("chunked", "fixed")
    val modes = List("send", "streaming")

    variants.foreach { case (variantName, headerValue) =>
      framings.foreach { framing =>
        modes.foreach { mode =>
          val observedConnectionHeaders = new ConcurrentLinkedQueue[String]()
          val server = new KeepAliveCountingServer((_, request, exchange) => {
            observedConnectionHeaders.add(request.header("connection").getOrElse("absent")): Unit
            if request.path == "/close" then {
              if framing == "chunked" then {
                exchange.write(chunkedHeaders)
                exchange.writeChunk("closing")
                exchange.finishChunks()
              } else {
                exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 7\r\n\r\nclosing")
              }
            } else {
              exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
            }
          })
          try {
            val requestHeaders = Headers.empty.add("Connection", headerValue).assertSuccess
            val firstRequest = Request.get(httpUri(server.port, "/close")).copy(headers = requestHeaders)
            val secondRequest = Request.get(httpUri(server.port, "/ok"))
            val config = HttpClientConfig.default.copy(maxConnections = 1, requestTimeout = 3.seconds)

            val (firstOutcome, closed, secondOutcome) =
              runScoped(s"request Connection: close $variantName/$framing/$mode", config) { client =>
                for {
                  first <-
                    (if mode == "send" then
                       client.send(firstRequest).map(response => response.body.asString(Charset.UTF8))
                     else client.withStreamingResponse(firstRequest)(streamText)).attempt
                  closed <- effect(server.awaitConnectionClosed(1, 3000L))
                  second <- client.send(secondRequest).attempt
                } yield (first, closed, second)
              }

            firstOutcome match {
              case Result.Success(body) => assertEquals(body, "closing", s"$variantName/$framing/$mode first body")
              case Result.Failure(error) =>
                fail(s"$variantName/$framing/$mode first request failed: $error")
            }
            assert(
              closed,
              s"$variantName/$framing/$mode server did not observe the client close within 3000 ms"
            )
            assertEquals(
              server.connections,
              2,
              s"$variantName/$framing/$mode request Connection: close must open a fresh connection for the next request"
            )
            assertEquals(server.requests, 2, s"$variantName/$framing/$mode request count")
            secondOutcome match {
              case Result.Success(response) => assertEquals(response.status, StatusCode.Ok)
              case Result.Failure(error) => fail(s"$variantName/$framing/$mode second request failed: $error")
            }
            assertEquals(
              Option(observedConnectionHeaders.poll()).getOrElse(""),
              headerValue,
              s"$variantName/$framing/$mode request Connection header changed on the wire"
            )
            server.assertHealthy()
          } finally server.close()
        }
      }
    }
  }

  test("HTTP/1.1 keep-alive positive control reuses one connection across send and withStreamingResponse") {
    requireHostileMode()

    val server = new KeepAliveCountingServer((_, request, exchange) => {
      if request.path == "/chunked" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("reuse-")
        exchange.finishChunks()
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    })
    try {
      val config = HttpClientConfig.default.copy(maxConnections = 1, requestTimeout = 3.seconds)
      val (first, second) = runScoped("HTTP/1.1 keep-alive positive control", config) { client =>
        for {
          first <- client.send(Request.get(httpUri(server.port, "/chunked"))).attempt
          second <- client.withStreamingResponse(Request.get(httpUri(server.port, "/fixed")))(streamText).attempt
        } yield (first, second)
      }
      first match {
        case Result.Success(response) => assertEquals(response.body.asString(Charset.UTF8), "reuse-")
        case Result.Failure(error) => fail(s"positive control first request failed: $error")
      }
      second match {
        case Result.Success(body) => assertEquals(body, "ok")
        case Result.Failure(error) => fail(s"positive control second request failed: $error")
      }
      assertEquals(server.connections, 1, "keep-alive positive control must reuse the connection")
      assertEquals(server.requests, 2)
      server.assertHealthy()
    } finally server.close()
  }

  test(
    "HTTP/2 GOAWAY and RST_STREAM during a response fail the scope, remove the connection with GOAWAY, and next request is fresh"
  ) {
    requireHostileMode()

    val scriptsRun = new AtomicInteger(0)
    RawH2Server.withSequentialInteractiveServer(3) { (index, wire, _) =>
      scriptsRun.incrementAndGet(): Unit
      wire.headers(1, h2Status200, endStream = false)
      index match {
        case 0 =>
          wire.data(1, "partial-goaway".getBytes(StandardCharsets.UTF_8), endStream = false)
          wire.goAway(1, H2ErrorCode.NoError)
        case 1 =>
          wire.data(1, "partial-rst".getBytes(StandardCharsets.UTF_8), endStream = false)
          wire.rst(1, H2ErrorCode.InternalError)
        case _ =>
          wire.data(1, "fresh".getBytes(StandardCharsets.UTF_8), endStream = true)
      }
    } { handle =>
      val config = h2Config.withMaxConnections(1)
      val (first, goAwaysAfterFirst, second, goAwaysAfterSecond, third) =
        runScoped("H2 GOAWAY and RST removal", config) { client =>
          def call(): Eru[Nothing, Result[HttpError, String]] =
            client.withStreamingResponse(Request.get(h2Uri(handle.port)))(streamText).attempt
          for {
            first <- call()
            goAwaysAfterFirst <- effect(h2AwaitGoAwayCount(handle, 1))
            second <- call()
            goAwaysAfterSecond <- effect(h2AwaitGoAwayCount(handle, 2))
            third <- call()
          } yield (first, goAwaysAfterFirst, second, goAwaysAfterSecond, third)
        }

      first match {
        case Result.Failure(HttpError.ProtocolError(message, _)) =>
          assert(message.contains("GOAWAY"), s"expected GOAWAY failure message, got: $message")
        case other => fail(s"expected ProtocolError for GOAWAY during response, got $other")
      }
      assert(
        goAwaysAfterFirst >= 1,
        s"client did not send GOAWAY after mid-response GOAWAY removal: observed $goAwaysAfterFirst"
      )
      second match {
        case Result.Failure(HttpError.ProtocolError(message, _)) =>
          assert(message.toLowerCase.contains("reset"), s"expected RST_STREAM failure message, got: $message")
        case other => fail(s"expected ProtocolError for RST_STREAM during response, got $other")
      }
      assert(
        goAwaysAfterSecond >= 2,
        s"client did not send GOAWAY after mid-response RST_STREAM removal: observed $goAwaysAfterSecond"
      )
      third match {
        case Result.Success(body) => assertEquals(body, "fresh")
        case Result.Failure(error) => fail(s"fresh HTTP/2 request after broken connections failed: $error")
      }
      assertEquals(
        scriptsRun.get(),
        3,
        "the two broken connections and the fresh follow-up must be separate accepted connections"
      )
    }
  }

  test("HTTP/2 clean scoped response reuses one connection") {
    requireHostileMode()

    val observedAfterSecond = new AtomicReference[List[H2ParsedFrame]](Nil)
    RawH2Server.withInteractiveServer() { (wire, handle) =>
      wire.headers(1, h2Status200, endStream = false)
      wire.data(1, "one".getBytes(StandardCharsets.UTF_8), endStream = true)
      handle.awaitObserved(3000)(frames => hasHeadersFor(frames, 3)): Unit
      wire.headers(3, h2Status200, endStream = false)
      wire.data(3, "two".getBytes(StandardCharsets.UTF_8), endStream = true)
    } { handle =>
      val result = runScoped("H2 clean reuse positive control", h2Config.withMaxConnections(1)) { client =>
        for {
          first <- client.withStreamingResponse(Request.get(h2Uri(handle.port)))(streamText)
          second <- client.withStreamingResponse(Request.get(h2Uri(handle.port)))(streamText)
          _ <- effect(observedAfterSecond.set(handle.observedFrames))
        } yield (first, second)
      }
      assertEquals(result, ("one", "two"))
      val observed = observedAfterSecond.get()
      assert(hasHeadersFor(observed, 3), s"second request must use stream 3 on the same connection: $observed")
      assert(!observed.exists(isGoAway), "clean scoped completion must not send GOAWAY")
    }
  }

  test("HTTP/2 request Connection: close is stripped and does not disable reuse") {
    requireHostileMode()

    val observedHeaders = new AtomicReference[List[(String, String)]](Nil)
    RawH2Server.withServerObservingRequest { (wire, requestFrames) =>
      val parsed = requestFrames.map(frame => H2FrameCodec.parseFrame(ByteBuffer.wrap(frame)).assertSuccess)
      val headerFrame = parsed.collect { case headers: HeadersFrame => headers }.head
      val decoded = new HpackDecoder()
        .decode(ByteBuffer.wrap(headerFrame.headerBlock))
        .assertSuccess
        .map { case (name, value, _) => (name, value) }
      observedHeaders.set(decoded)
      val _ = wire.headers(1, h2Status200, endStream = true)
    } { handle =>
      val request = Request
        .get(h2Uri(handle.port))
        .copy(headers = Headers.empty.add("Connection", "close").assertSuccess)
      val outcome = runScoped("H2 Connection: close header strip", h2Config.withMaxConnections(1)) { client =>
        client.withStreamingResponse(request)(streamText).attempt
      }
      outcome match {
        case Result.Success(body) => assertEquals(body, "")
        case Result.Failure(error) => fail(s"H2 request with Connection: close failed: $error")
      }
      val headers = observedHeaders.get()
      assert(headers.exists(_._1 == ":method"), s"request headers did not decode as expected: $headers")
      assert(
        !headers.exists(_._1 == "connection"),
        s"Connection header must be stripped from an HTTP/2 request: $headers"
      )
    }

    val observedAfterSecond = new AtomicReference[List[H2ParsedFrame]](Nil)
    RawH2Server.withInteractiveServer() { (wire, handle) =>
      wire.headers(1, h2Status200, endStream = false)
      wire.data(1, "one".getBytes(StandardCharsets.UTF_8), endStream = true)
      handle.awaitObserved(3000)(frames => hasHeadersFor(frames, 3)): Unit
      wire.headers(3, h2Status200, endStream = false)
      wire.data(3, "two".getBytes(StandardCharsets.UTF_8), endStream = true)
    } { handle =>
      val result = runScoped("H2 Connection: close reuse control", h2Config.withMaxConnections(1)) { client =>
        val firstRequest = Request
          .get(h2Uri(handle.port))
          .copy(headers = Headers.empty.add("Connection", "close").assertSuccess)
        for {
          first <- client.withStreamingResponse(firstRequest)(streamText)
          second <- client.withStreamingResponse(Request.get(h2Uri(handle.port)))(streamText)
          _ <- effect(observedAfterSecond.set(handle.observedFrames))
        } yield (first, second)
      }
      assertEquals(result, ("one", "two"))
      val observed = observedAfterSecond.get()
      assert(hasHeadersFor(observed, 3), s"second request must reuse the same H2 connection: $observed")
      assert(!observed.exists(isGoAway), "clean H2 Connection: close control must not send GOAWAY")
    }
  }

  test(
    "HTTP/1.1 withStreamingResponse callback failure before stream consumption removes the connection for E and HttpError"
  ) {
    requireHostileMode()

    List("E", "HttpError").foreach { kind =>
      val closeObservations = new AtomicInteger(0)
      val closeMisses = new AtomicInteger(0)
      val server = new KeepAliveCountingServer((_, request, exchange) => {
        if request.path == "/fail" then {
          exchange.write(chunkedHeaders)
          val closed = exchange.awaitClientClose(2000)
          if closed then closeObservations.incrementAndGet(): Unit
          else closeMisses.incrementAndGet(): Unit
        } else {
          exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
        }
      })
      try {
        val config = HttpClientConfig.default.copy(maxConnections = 1, requestTimeout = 3.seconds)
        val (firstOutcome, secondOutcome) =
          runScoped(s"HTTP/1.1 pre-consumption callback failure $kind", config) { client =>
            for {
              first <-
                if kind == "E" then
                  client
                    .withStreamingResponse(Request.get(httpUri(server.port, "/fail")))(_ =>
                      Eru.fail[ReuseCallbackFailure](ReuseCallbackFailure.CallbackFailed)
                    )
                    .attempt
                else
                  client
                    .withStreamingResponse(Request.get(httpUri(server.port, "/fail")))(_ =>
                      Eru.fail[HttpError](
                        HttpError.ProtocolError("callback failed before stream consumption", "test")
                      )
                    )
                    .attempt
              second <- client.send(Request.get(httpUri(server.port, "/ok"))).attempt
            } yield (first, second)
          }

        if kind == "E" then {
          firstOutcome match {
            case Result.Failure(ReuseCallbackFailure.CallbackFailed) => ()
            case other => fail(s"expected exact ReuseCallbackFailure.CallbackFailed, got $other")
          }
        } else {
          firstOutcome match {
            case Result.Failure(HttpError.ProtocolError(message, _)) =>
              assertEquals(message, "callback failed before stream consumption")
            case other => fail(s"expected HttpError.ProtocolError callback failure, got $other")
          }
        }
        secondOutcome match {
          case Result.Success(response) => assertEquals(response.status, StatusCode.Ok)
          case Result.Failure(error) => fail(s"$kind follow-up request failed: $error")
        }
        assert(
          server.awaitConnectionClosed(1, 3000L),
          s"$kind server did not observe the failed scope connection close within 3000 ms"
        )
        assertEquals(server.connections, 2, s"$kind failed scope must not leave a pooled connection")
        assertEquals(server.requests, 2, s"$kind request count")
        assertEquals(closeObservations.get(), 1, s"$kind handler did not observe the client close")
        assertEquals(closeMisses.get(), 0, s"$kind handler timed out waiting for the client close")
        server.assertHealthy()
      } finally server.close()
    }
  }

  test(
    "HTTP/2 withStreamingResponse callback failure before stream consumption removes the connection for E and HttpError"
  ) {
    requireHostileMode()

    List("E", "HttpError").foreach { kind =>
      val scriptsRun = new AtomicInteger(0)
      RawH2Server.withSequentialInteractiveServer(2) { (index, wire, _) =>
        scriptsRun.incrementAndGet(): Unit
        wire.headers(1, h2Status200, endStream = false)
        if index == 0 then () // headers only: no response body consumed before the callback fails
        else wire.data(1, "fresh".getBytes(StandardCharsets.UTF_8), endStream = true)
      } { handle =>
        val config = h2Config.withMaxConnections(1)
        val (firstOutcome, goAwaysAfterFirst, secondOutcome) =
          runScoped(s"H2 pre-consumption callback failure $kind", config) { client =>
            for {
              first <-
                if kind == "E" then
                  client
                    .withStreamingResponse(Request.get(h2Uri(handle.port)))(_ =>
                      Eru.fail[ReuseCallbackFailure](ReuseCallbackFailure.CallbackFailed)
                    )
                    .attempt
                else
                  client
                    .withStreamingResponse(Request.get(h2Uri(handle.port)))(_ =>
                      Eru.fail[HttpError](
                        HttpError.ProtocolError("callback failed before stream consumption", "test")
                      )
                    )
                    .attempt
              goAwaysAfterFirst <- effect(h2AwaitGoAwayCount(handle, 1))
              second <- client.withStreamingResponse(Request.get(h2Uri(handle.port)))(streamText).attempt
            } yield (first, goAwaysAfterFirst, second)
          }

        if kind == "E" then {
          firstOutcome match {
            case Result.Failure(ReuseCallbackFailure.CallbackFailed) => ()
            case other => fail(s"expected exact ReuseCallbackFailure.CallbackFailed, got $other")
          }
        } else {
          firstOutcome match {
            case Result.Failure(HttpError.ProtocolError(message, _)) =>
              assertEquals(message, "callback failed before stream consumption")
            case other => fail(s"expected HttpError.ProtocolError callback failure, got $other")
          }
        }
        assert(
          goAwaysAfterFirst >= 1,
          s"$kind failed scope must remove the H2 connection with GOAWAY, observed $goAwaysAfterFirst"
        )
        secondOutcome match {
          case Result.Success(body) => assertEquals(body, "fresh")
          case Result.Failure(error) => fail(s"$kind fresh H2 follow-up request failed: $error")
        }
        assertEquals(
          scriptsRun.get(),
          2,
          s"$kind failed scope must not leave a pooled connection; the follow-up needs a fresh accepted connection"
        )
      }
    }
  }

  test("repeated HTTP/1.1 pre-consumption callback failures stay within resource bounds") {
    requireHostileMode()

    val closeMisses = new AtomicInteger(0)
    val server = new KeepAliveCountingServer((_, request, exchange) => {
      if request.path == "/fail" then {
        exchange.write(chunkedHeaders)
        val closed = exchange.awaitClientClose(2000)
        if !closed then closeMisses.incrementAndGet(): Unit
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    })
    try {
      val config = HttpClientConfig.default.copy(maxConnections = 1, requestTimeout = 3.seconds)
      val (before, failures, finalOutcome, after) =
        runScoped("HTTP/1.1 repeated callback failure cleanup", config) { client =>
          for {
            before <- effect(ResourceSnapshot.capture())
            failures <- Eru.foreach(1 to Iterations) { iteration =>
              for {
                failure <- client
                  .withStreamingResponse(Request.get(httpUri(server.port, "/fail")))(_ =>
                    Eru.fail[ReuseCallbackFailure](ReuseCallbackFailure.CallbackFailed)
                  )
                  .attempt
                closed <- effect(server.awaitConnectionClosed(iteration, 3000L))
              } yield (failure, closed)
            }
            finalOutcome <- client.withStreamingResponse(Request.get(httpUri(server.port, "/ok")))(streamText).attempt
            after <- effect(ResourceSnapshot.capture())
          } yield (before, failures, finalOutcome, after)
        }

      failures.foreach { case (failure, closed) =>
        failure match {
          case Result.Failure(ReuseCallbackFailure.CallbackFailed) => ()
          case other => fail(s"expected exact callback failure during repetition, got $other")
        }
        assert(closed, "server did not observe the repeated failed scope connection close within 3000 ms")
      }
      finalOutcome match {
        case Result.Success(body) => assertEquals(body, "ok")
        case Result.Failure(error) => fail(s"final request after repeated failures failed: $error")
      }
      assertEquals(closeMisses.get(), 0, "a handler timed out waiting for a repeated failed scope to close")
      assertEquals(server.connections, Iterations + 1, "each failed scope must open a fresh connection")
      assertEquals(server.requests, Iterations + 1)
      server.assertHealthy()
      assertResourceBounds(
        "HTTP/1.1 repeated callback failures",
        after.minus(before),
        s"iterations=$Iterations connections=${Iterations + 1} requests=${Iterations + 1} maxConnections=1"
      )
    } finally server.close()
  }

  test("repeated HTTP/2 pre-consumption callback failures stay within resource bounds") {
    requireHostileMode()

    val scriptsRun = new AtomicInteger(0)
    RawH2Server.withSequentialInteractiveServer(Iterations + 1) { (index, wire, _) =>
      scriptsRun.incrementAndGet(): Unit
      wire.headers(1, h2Status200, endStream = false)
      if index >= Iterations then wire.data(1, "ok".getBytes(StandardCharsets.UTF_8), endStream = true)
      else ()
    } { handle =>
      val config = h2Config.withMaxConnections(1)
      val (before, failures, finalOutcome, after) =
        runScoped("HTTP/2 repeated callback failure cleanup", config) { client =>
          for {
            before <- effect(ResourceSnapshot.capture())
            failures <- Eru.foreach(1 to Iterations) { _ =>
              client
                .withStreamingResponse(Request.get(h2Uri(handle.port)))(_ =>
                  Eru.fail[ReuseCallbackFailure](ReuseCallbackFailure.CallbackFailed)
                )
                .attempt
            }
            finalOutcome <- client.withStreamingResponse(Request.get(h2Uri(handle.port)))(streamText).attempt
            after <- effect(ResourceSnapshot.capture())
          } yield (before, failures, finalOutcome, after)
        }

      failures.foreach { failure =>
        failure match {
          case Result.Failure(ReuseCallbackFailure.CallbackFailed) => ()
          case other => fail(s"expected exact callback failure during HTTP/2 repetition, got $other")
        }
      }
      finalOutcome match {
        case Result.Success(body) => assertEquals(body, "ok")
        case Result.Failure(error) => fail(s"final HTTP/2 request after repeated failures failed: $error")
      }
      assertEquals(
        scriptsRun.get(),
        Iterations + 1,
        "each failed HTTP/2 scope must remove its connection so the next request is accepted fresh"
      )
      assertResourceBounds(
        "HTTP/2 repeated callback failures",
        after.minus(before),
        s"iterations=$Iterations connections=${Iterations + 1} maxConnections=1"
      )
    }
  }
}
