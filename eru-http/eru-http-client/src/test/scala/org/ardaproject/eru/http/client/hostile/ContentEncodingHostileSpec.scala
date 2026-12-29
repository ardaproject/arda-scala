package org.ardaproject.eru.http.client.hostile

import munit.Location

import java.util.concurrent.atomic.AtomicInteger

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.client.*
import org.ardaproject.eru.http.client.TestHelpers.*
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.eru.prelude.*

/** Hostile `Content-Encoding` cases: long coding lists, multi-stage decompression bombs, and
  * repeated cleanup/cancellation runs with heap/thread/FD deltas from [[ResourceSnapshot]].
  *
  * Measurement limits: `ResourceSnapshot` sees retained heap after two GC hints, platform thread
  * count (virtual threads are not counted), and Unix FD count where supported. It does not see
  * native allocator memory held by zlib `Inflater` instances, so decompressor stage closure is
  * additionally inferred from connection removal, next-request success on a new connection, and the
  * client's stage-registration cleanup path.
  */
class ContentEncodingHostileSpec extends HostileTestBase {

  given EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    super.afterAll()
  }

  private val HeapBoundBytes = 32L * 1024 * 1024

  private def plainBytes(text: String): Bytes = Bytes.fromString(text, Charset.UTF8)

  private def gzipBytes(bytes: Bytes): Bytes =
    Compression.compress(bytes, ContentEncoding.Gzip).assertSuccess

  private def deflateBytes(bytes: Bytes): Bytes =
    Compression.compress(bytes, ContentEncoding.Deflate).assertSuccess

  private def nestedGzipBytes(bytes: Bytes, stages: Int): Bytes =
    (1 to stages).foldLeft(bytes) { (current, _) =>
      gzipBytes(current)
    }

  private def encodingHeaderLines(entries: List[String]): String =
    entries.map(entry => s"Content-Encoding: $entry\r\n").mkString

  private def uri(port: Int, path: String): Uri =
    Uri.parse(s"http://localhost:$port$path").assertSuccess

  private def withRawServer[A](handler: (RawRequest, RawExchange) => Unit)(use: RawServer => A): A = {
    val server = new RawServer(handler)
    try {
      val result = use(server)
      server.assertHealthy()
      result
    } finally server.close()
  }

  private def runScoped[A](
    config: HttpClientConfig
  )(use: HttpClient => Eru[HttpError, A]): Result[HttpError | Throwable, A] =
    HttpClient
      .scoped(config)(use)
      .timeout(java.time.Duration.ofSeconds(30))
      .attempt
      .unsafeRunSync()

  private def expectStageCap[A](
    effect: Eru[HttpError, A],
    entries: Int,
    limit: Int
  ): Eru[HttpError, Unit] =
    effect.attempt.flatMap {
      case Result.Failure(HttpError.ProtocolError(message, rfc)) =>
        if message.contains(s"Content-Encoding list has $entries coding stages") &&
          message.contains(s"maxContentEncodingStages=$limit") &&
          rfc == "RFC 9110 Section 8.4"
        then Eru.succeed(())
        else Eru.fail[HttpError](HttpError.ProtocolError(s"unexpected stage-cap error: $message ($rfc)", "test"))
      case other =>
        Eru.fail[HttpError](HttpError.ProtocolError(s"expected stage-cap ProtocolError, got $other", "test"))
    }

  private def expectDecompressionCapOutcome[A](
    outcome: Result[HttpError, A],
    cap: Long
  ): Eru[HttpError, Unit] =
    outcome match {
      case Result.Failure(HttpError.NetworkError(message, _)) =>
        if message.contains("Decompression failed") && message.contains(s"maxDecompressedBytes=$cap") then
          Eru.succeed(())
        else Eru.fail[HttpError](HttpError.ProtocolError(s"unexpected decompression error: $message", "test"))
      case other =>
        Eru.fail[HttpError](HttpError.ProtocolError(s"expected decompression NetworkError, got $other", "test"))
    }

  private def expectDecompressionCap[A](
    effect: Eru[HttpError, A],
    cap: Long
  ): Eru[HttpError, Unit] =
    effect.attempt.flatMap(outcome => expectDecompressionCapOutcome(outcome, cap))

  private def streamText(response: Response[Body]): Eru[HttpError, String] =
    response.body match {
      case Body.Stream(chunks, _, _) =>
        chunks.flatMap(_.toBytes).map(_.asString(Charset.UTF8))
      case stream: Body.StreamWithTrailers => stream.toBytes.map(_.asString(Charset.UTF8))
      case Body.Binary(bytes, _) => Eru.succeed(bytes.asString(Charset.UTF8))
      case Body.Text(value, _, _) => Eru.succeed(value)
      case Body.Empty => Eru.succeed("")
    }

  private def recordClose(
    exchange: RawExchange,
    closedTrue: AtomicInteger,
    closedFalse: AtomicInteger
  ): Unit = {
    val closed = exchange.awaitClientClose(2000)
    if closed then closedTrue.incrementAndGet(): Unit else closedFalse.incrementAndGet(): Unit
  }

  private def awaitCloseCount(
    closedTrue: AtomicInteger,
    closedFalse: AtomicInteger,
    expected: Int,
    label: String
  )(using Location): Unit = {
    // Server handler threads increment closedTrue/closedFalse after awaitClientClose returns,
    // asynchronously relative to the client scope completing, so wait for the expected count.
    val deadline = System.nanoTime() + 5L * 1000 * 1000 * 1000
    while closedTrue.get() < expected && closedFalse.get() == 0 && System.nanoTime() < deadline do {
      Thread.sleep(10)
    }
    assertEquals(
      closedTrue.get(),
      expected,
      s"$label: expected $expected closed connections, observed closedTrue=${closedTrue.get()} closedFalse=${closedFalse.get()}"
    )
  }

  private def assertResourceBounds(
    label: String,
    delta: ResourceSnapshot,
    details: String
  )(using Location): Unit = {
    println(
      s"Content-Encoding hostile $label: $details delta=$delta " +
        s"heapBytes=${delta.heapUsedBytes} nonHeapBytes=${delta.nonHeapUsedBytes} " +
        s"fds=${delta.openFileDescriptors} threads=${delta.threadCount} peakThreads=${delta.peakThreadCount} " +
        s"heapBound=$HeapBoundBytes conditions=HOSTILE=true forked-test-jvm " +
        "ResourceSnapshot.capture=2xSystem.gc+50ms"
    )
    assert(
      delta.heapUsedBytes < HeapBoundBytes,
      s"$label heap delta ${delta.heapUsedBytes} bytes exceeds $HeapBoundBytes"
    )
    assert(delta.threadCount <= 8, s"$label thread delta ${delta.threadCount}")
    if ResourceSnapshot.fdCountSupported then
      assert(delta.openFileDescriptors <= 4, s"$label FD delta ${delta.openFileDescriptors}")
  }

  test("1000-entry Content-Encoding list is rejected before decompression and body pull") {
    requireHostileMode()

    val identityHeaders = encodingHeaderLines(List.fill(1000)("identity"))
    val gzipHeaders = encodingHeaderLines(List.fill(1000)("gzip"))
    val closedTrue = new AtomicInteger(0)
    val closedFalse = new AtomicInteger(0)
    val callbackCount = new AtomicInteger(0)

    withRawServer { (request, exchange) =>
      if request.path == "/long-send" then {
        exchange.write(s"HTTP/1.1 200 OK\r\n${identityHeaders}Transfer-Encoding: chunked\r\n\r\n")
        recordClose(exchange, closedTrue, closedFalse)
        exchange.setCloseAfterResponse(true)
      } else if request.path == "/long-stream" then {
        exchange.write(s"HTTP/1.1 200 OK\r\n${gzipHeaders}Transfer-Encoding: chunked\r\n\r\n")
        recordClose(exchange, closedTrue, closedFalse)
        exchange.setCloseAfterResponse(true)
      } else exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)

      def oneRound(client: HttpClient): Eru[HttpError, Unit] =
        for {
          _ <- expectStageCap(client.send(Request.get(uri(server.port, "/long-send"))), 1000, 4)
          ok1 <- client.send(Request.get(uri(server.port, "/ok")))
          _ <-
            if ok1.status == StatusCode.Ok then Eru.unit
            else Eru.fail[HttpError](HttpError.ProtocolError("expected ok after long send failure", "test"))
          _ <- expectStageCap(
            client.withStreamingResponse(Request.get(uri(server.port, "/long-stream"))) { response =>
              callbackCount.incrementAndGet(): Unit
              streamText(response)
            },
            1000,
            4
          )
          ok2 <- client.send(Request.get(uri(server.port, "/ok")))
          _ <-
            if ok2.status == StatusCode.Ok then Eru.unit
            else Eru.fail[HttpError](HttpError.ProtocolError("expected ok after long streaming failure", "test"))
        } yield ()

      runScoped(config)(oneRound) match {
        case Result.Success(_) => ()
        case Result.Failure(error) => fail(s"warmup failed: $error")
      }

      awaitCloseCount(closedTrue, closedFalse, 2, "long-list warmup")
      val baselineConnections = server.connections
      val baselineClosed = closedTrue.get()
      val iterations = 8
      val before = ResourceSnapshot.capture()
      val main = runScoped(config) { client =>
        (1 to iterations).foldLeft(Eru.succeed(()): Eru[HttpError, Unit]) { (acc, _) =>
          acc.flatMap(_ => oneRound(client))
        }
      }
      val after = ResourceSnapshot.capture()
      val delta = after.minus(before)

      main match {
        case Result.Success(_) => ()
        case Result.Failure(error) => fail(s"long-list loop failed: $error")
      }
      awaitCloseCount(closedTrue, closedFalse, baselineClosed + iterations * 2, "long-list main")
      assertEquals(callbackCount.get(), 0, "stage-cap failure must not invoke use")
      assertEquals(closedFalse.get(), 0, "every rejected long-list connection must close")
      assertEquals(closedTrue.get() - baselineClosed, iterations * 2)
      assertEquals(server.connections - baselineConnections, iterations * 2 + 1)
      assertResourceBounds(
        "long-coding-list",
        delta,
        s"iterations=$iterations entries=1000 failures=${iterations * 2}"
      )
    }
  }

  test("four-stage nested gzip bomb fails maxDecompressedBytes on send and streaming") {
    requireHostileMode()

    val plain = Bytes.fromArray(Array.fill[Byte](1024 * 1024)('b'.toByte))
    val encoded = nestedGzipBytes(plain, 4)
    val headerLines = encodingHeaderLines(List.fill(4)("gzip"))
    val cap = 64L * 1024
    val config = HttpClientConfig.default
      .withMaxDecompressedBytes(cap)
      .withMaxConnections(1)
    val streamDelivered = new AtomicInteger(0)

    withRawServer { (request, exchange) =>
      if request.path == "/bomb-send" || request.path == "/bomb-stream" then {
        exchange.write(s"HTTP/1.1 200 OK\r\n${headerLines}Transfer-Encoding: chunked\r\n\r\n")
        exchange.writeChunkBytes(encoded.unsafeArray)
        exchange.finishChunks()
      } else exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      def bombSend(client: HttpClient): Eru[HttpError, Unit] =
        expectDecompressionCap(client.send(Request.get(uri(server.port, "/bomb-send"))), cap)

      def bombStream(client: HttpClient): Eru[HttpError, Unit] = {
        val baselineDelivered = streamDelivered.get()
        client
          .withStreamingResponse(Request.get(uri(server.port, "/bomb-stream"))) { response =>
            response.body match {
              case streamBody: Body.Stream =>
                streamBody.chunks.flatMap { stream =>
                  def loop(current: ChunkStream): Eru[HttpError, Unit] =
                    current.pull.flatMap {
                      case None => Eru.succeed(())
                      case Some((chunk, rest)) =>
                        val delivered = streamDelivered.addAndGet(chunk.bytes.length) - baselineDelivered
                        if delivered > cap.toInt then
                          Eru.fail[HttpError](
                            HttpError
                              .ProtocolError(s"delivered $delivered bytes past maxDecompressedBytes=$cap", "test")
                          )
                        else loop(rest)
                    }
                  loop(stream)
                }
              case other => Eru.fail[HttpError](HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
            }
          }
          .attempt
          .flatMap { outcome =>
            expectDecompressionCapOutcome(outcome, cap).flatMap { _ =>
              val delivered = streamDelivered.get() - baselineDelivered
              if delivered > cap.toInt then
                Eru.fail[HttpError](
                  HttpError.ProtocolError(
                    s"delivered $delivered bytes past maxDecompressedBytes=$cap",
                    "test"
                  )
                )
              else Eru.succeed(())
            }
          }
      }

      def oneRound(client: HttpClient): Eru[HttpError, Unit] =
        for {
          _ <- bombSend(client)
          _ <- bombStream(client)
        } yield ()

      runScoped(config)(oneRound) match {
        case Result.Success(_) => ()
        case Result.Failure(error) => fail(s"warmup failed: $error")
      }

      val baselineConnections = server.connections
      val iterations = 6
      val before = ResourceSnapshot.capture()
      val main = runScoped(config) { client =>
        (1 to iterations).foldLeft(Eru.succeed(()): Eru[HttpError, Unit]) { (acc, _) =>
          acc.flatMap(_ => oneRound(client))
        }
      }
      val after = ResourceSnapshot.capture()
      val delta = after.minus(before)

      main match {
        case Result.Success(_) => ()
        case Result.Failure(error) => fail(s"bomb loop failed: $error")
      }
      assertEquals(server.connections - baselineConnections, iterations * 2)
      assertResourceBounds(
        "multi-stage-bomb",
        delta,
        s"iterations=$iterations stages=4 cap=$cap plainBytes=${plain.length}"
      )
    }
  }

  test("repeated cleanup and cancellation runs stay within resource bounds") {
    requireHostileMode()

    val iterations = 20
    val plain = Bytes.fromArray(Array.fill[Byte](64 * 1024)('c'.toByte))
    val encoded = nestedGzipBytes(plain, 4)
    val midFailEncoded = gzipBytes(plainBytes("not gzip bytes"))
    val header = "Content-Encoding: gzip, gzip, gzip, gzip"
    val closedTrue = new AtomicInteger(0)
    val closedFalse = new AtomicInteger(0)

    withRawServer { (request, exchange) =>
      if request.path == "/early" || request.path == "/callback" || request.path == "/midfail" then {
        val body = if request.path == "/midfail" then midFailEncoded else encoded
        exchange.write(s"HTTP/1.1 200 OK\r\n$header\r\nTransfer-Encoding: chunked\r\n\r\n")
        exchange.writeChunkBytes(body.unsafeArray)
        exchange.finishChunks()
        recordClose(exchange, closedTrue, closedFalse)
        exchange.setCloseAfterResponse(true)
      } else exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)

      def early(client: HttpClient): Eru[HttpError, Unit] =
        client.withStreamingResponse(Request.get(uri(server.port, "/early"))) { response =>
          response.body match {
            case streamBody: Body.Stream =>
              streamBody.chunks.flatMap { stream =>
                stream.pull.map {
                  case Some((chunk, _)) if chunk.bytes.length > 0 => ()
                  case Some(_) => fail("expected a non-empty decompressed chunk")
                  case None => fail("expected a chunk before early return")
                }
              }
            case other => Eru.fail[HttpError](HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
          }
        }

      def expectFailureMatching[A](
        effect: Eru[HttpError, A],
        label: String
      )(matches: HttpError => Boolean): Eru[HttpError, Unit] =
        effect.attempt.flatMap {
          case Result.Failure(error) if matches(error) => Eru.succeed(())
          case other =>
            Eru.fail[HttpError](HttpError.ProtocolError(s"$label: unexpected outcome $other", "test"))
        }

      def callbackFailure(client: HttpClient): Eru[HttpError, Unit] =
        expectFailureMatching(
          client.withStreamingResponse(Request.get(uri(server.port, "/callback"))) { response =>
            response.body match {
              case streamBody: Body.Stream =>
                streamBody.chunks.flatMap { stream =>
                  stream.pull.flatMap {
                    case Some((chunk, _)) if chunk.bytes.length > 0 =>
                      Eru.fail[HttpError](HttpError.ProtocolError("callback failed", "test"))
                    case _ => Eru.fail[HttpError](HttpError.ProtocolError("expected a chunk", "test"))
                  }
                }
              case other => Eru.fail[HttpError](HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
            }
          },
          "callback failure"
        ) {
          case HttpError.ProtocolError(message, _) => message == "callback failed"
          case _ => false
        }

      def midChainFailure(client: HttpClient): Eru[HttpError, Unit] =
        expectFailureMatching(
          client.withStreamingResponse(Request.get(uri(server.port, "/midfail"))) { response =>
            streamText(response)
          },
          "mid-chain failure"
        ) {
          case HttpError.NetworkError(message, _) =>
            message.contains("Decompression failed") && message.contains("maxDecompressedBytes=")
          case _ => false
        }

      def oneRound(client: HttpClient): Eru[HttpError, Unit] =
        for {
          _ <- early(client)
          _ <- callbackFailure(client)
          _ <- midChainFailure(client)
        } yield ()

      runScoped(config)(oneRound) match {
        case Result.Success(_) => ()
        case Result.Failure(error) => fail(s"warmup failed: $error")
      }

      awaitCloseCount(closedTrue, closedFalse, 3, "cleanup warmup")
      val baselineConnections = server.connections
      val baselineClosed = closedTrue.get()
      val before = ResourceSnapshot.capture()
      val main = runScoped(config) { client =>
        (1 to iterations).foldLeft(Eru.succeed(()): Eru[HttpError, Unit]) { (acc, _) =>
          acc.flatMap(_ => oneRound(client))
        }
      }
      val after = ResourceSnapshot.capture()
      val delta = after.minus(before)

      main match {
        case Result.Success(_) => ()
        case Result.Failure(error) => fail(s"cleanup loop failed: $error")
      }
      awaitCloseCount(closedTrue, closedFalse, baselineClosed + iterations * 3, "cleanup main")
      assertEquals(closedFalse.get(), 0, "every early-return, failed, and mid-chain failure connection must close")
      assertEquals(closedTrue.get() - baselineClosed, iterations * 3)
      assertEquals(server.connections - baselineConnections, iterations * 3)
      assertResourceBounds(
        "cleanup-cancellation",
        delta,
        s"iterations=$iterations scenarioRuns=${iterations * 3} stages=4"
      )
    }
  }

  test("two-stage gzip/deflate control decodes plaintext and updates headers") {
    requireHostileMode()

    val plainText = "hostile-two-stage-control-" * 256
    val plain = plainBytes(plainText)
    val encoded = deflateBytes(gzipBytes(plain))
    val header = "Content-Encoding: gzip, deflate"

    withRawServer { (request, exchange) =>
      if request.path == "/send" then {
        exchange.write(s"HTTP/1.1 200 OK\r\n$header\r\nContent-Length: ${encoded.length}\r\n\r\n")
        exchange.writeBytes(encoded.unsafeArray)
      } else if request.path == "/stream" then {
        exchange.write(s"HTTP/1.1 200 OK\r\n$header\r\nTransfer-Encoding: chunked\r\n\r\n")
        exchange.writeChunkBytes(encoded.unsafeArray)
        exchange.finishChunks()
      } else exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val result = runScoped(HttpClientConfig.default) { client =>
        for {
          sent <- client.send(Request.get(uri(server.port, "/send")))
          streamed <- client.withStreamingResponse(Request.get(uri(server.port, "/stream"))) { response =>
            val encoding = response.headers.get(HeaderNames.ContentEncoding)
            val contentLengthHeader = response.headers.getFirst(HeaderNames.ContentLength)
            val bodyContentLength = response.body match {
              case streamBody: Body.Stream => streamBody.contentLength
              case _ => None
            }
            streamText(response).map(text => (text, encoding, contentLengthHeader, bodyContentLength))
          }
        } yield (sent, streamed)
      }
      result match {
        case Result.Success((sent, (text, encoding, contentLengthHeader, bodyContentLength))) =>
          assertEquals(sent.body.asString(Charset.UTF8), plainText)
          assertEquals(sent.headers.get(HeaderNames.ContentEncoding), None)
          assertEquals(sent.headers.getFirst(HeaderNames.ContentLength).map(_.value), Some(plain.length.toString))
          assertEquals(text, plainText)
          assertEquals(encoding, None)
          assertEquals(contentLengthHeader, None)
          assertEquals(bodyContentLength, None)
        case Result.Failure(error) => fail(s"positive control failed: $error")
      }
    }
  }
}
