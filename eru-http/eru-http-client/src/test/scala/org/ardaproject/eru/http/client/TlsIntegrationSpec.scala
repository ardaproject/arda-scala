package org.ardaproject.eru.http.client

import munit.FunSuite

import java.io.IOException
import java.net.{InetAddress, ServerSocket, Socket, SocketTimeoutException}
import java.nio.file.Files
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import scala.concurrent.duration.*

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.client.TestHelpers.*
import org.ardaproject.eru.http.server.*
import org.ardaproject.eru.prelude.*

/** Integration tests for TLS/SSL support.
  *
  * These tests verify end-to-end HTTPS communication:
  *   1. Server starts with TLS enabled using self-signed certificate
  *   2. Client connects with TlsConfig.insecure (for self-signed certs)
  *   3. Request/response cycle works over encrypted connection
  */
class TlsIntegrationSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try {
      EruRuntime.shared.cleanup()
    } catch {
      case _: Exception => ()
    }
    super.afterAll()
  }

  private def parseUri(url: String): Eru[HttpError, Uri] =
    Uri
      .parse(url)
      .mapError(e =>
        HttpError.InvalidRequest(
          InvalidRequest(s"Invalid URI: ${e.reason}", e.rfc)
        )
      )

  test("TLS - client can connect to HTTPS server with self-signed certificate") {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val handler: RequestHandler =
        _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("Hello from HTTPS!")))

      val tlsConfig = TlsConfig.default
        .copy(keyStorePath = Some(keystorePath.toString), keyStorePassword = Some(password))
      val serverConfig = HttpServerConfig.localhost
        .withPort(0)
        .withTls(tlsConfig)

      val testProgram = for {
        server <- HttpServer.create(serverConfig, handler)
        addr <- server.start

        clientConfig = HttpClientConfig.default.withInsecureTls

        result <- HttpClient.scoped(clientConfig) { client =>
          for {
            uri <- parseUri(s"https://localhost:${addr.port}/test")
            request = Request.get(uri)
            response <- client.send(request)
          } yield {
            assertEquals(response.status, StatusCode.Ok)
            assertEquals(response.body.asString(Charset.UTF8), "Hello from HTTPS!")
          }
        }

        _ <- server.shutdown
      } yield result

      testProgram.assertSuccess
    } finally {
      Files.deleteIfExists(keystorePath): Unit
    }
  }

  test("TLS - HTTPS request with POST body") {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val handler: RequestHandler = request => {
        val bodyEffect: Eru[HttpError, String] = request.body match {
          case Body.Text(text, _, _) => Eru.succeed(text)
          case Body.Binary(bytes, _) =>
            Eru.succeed(new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8))
          case stream: Body.Stream => stream.asString()
          case stream: Body.StreamWithTrailers => stream.asString()
          case Body.Empty => Eru.succeed("")
        }
        bodyEffect.map(bodyText => Response(StatusCode.Ok, Headers.empty, Body.text(s"Received: $bodyText")))
      }

      val tlsConfig = TlsConfig.default
        .copy(keyStorePath = Some(keystorePath.toString), keyStorePassword = Some(password))
      val serverConfig = HttpServerConfig.localhost
        .withPort(0)
        .withTls(tlsConfig)

      val testProgram = for {
        server <- HttpServer.create(serverConfig, handler)
        addr <- server.start

        clientConfig = HttpClientConfig.default.withInsecureTls

        result <- HttpClient.scoped(clientConfig) { client =>
          for {
            uri <- parseUri(s"https://localhost:${addr.port}/submit")
            request = Request.post(uri, Body.text("Secure data"))
            response <- client.send(request)
          } yield {
            assertEquals(response.status, StatusCode.Ok)
            assertEquals(response.body.asString(Charset.UTF8), "Received: Secure data")
          }
        }

        _ <- server.shutdown
      } yield result

      testProgram.assertSuccess
    } finally {
      Files.deleteIfExists(keystorePath): Unit
    }
  }

  test("TLS - multiple HTTPS requests on same connection") {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      var requestCount = 0
      val handler: RequestHandler = _ => {
        requestCount += 1
        Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text(s"Request #$requestCount")))
      }

      val tlsConfig = TlsConfig.default
        .copy(keyStorePath = Some(keystorePath.toString), keyStorePassword = Some(password))
      val serverConfig = HttpServerConfig.localhost
        .withPort(0)
        .withTls(tlsConfig)

      val testProgram = for {
        server <- HttpServer.create(serverConfig, handler)
        addr <- server.start

        clientConfig = HttpClientConfig.default.withInsecureTls

        result <- HttpClient.scoped(clientConfig) { client =>
          for {
            uri <- parseUri(s"https://localhost:${addr.port}/test")
            response1 <- client.send(Request.get(uri))
            response2 <- client.send(Request.get(uri))
            response3 <- client.send(Request.get(uri))
          } yield {
            assertEquals(response1.body.asString(Charset.UTF8), "Request #1")
            assertEquals(response2.body.asString(Charset.UTF8), "Request #2")
            assertEquals(response3.body.asString(Charset.UTF8), "Request #3")
          }
        }

        _ <- server.shutdown
      } yield result

      testProgram.assertSuccess
    } finally {
      Files.deleteIfExists(keystorePath): Unit
    }
  }

  private final class StalledTlsServer extends AutoCloseable {
    private val listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val accepted = new AtomicInteger(0)
    private val closedAt = new AtomicLong(-1L)
    private val closedLatch = new CountDownLatch(1)
    private val sockets = new ConcurrentLinkedQueue[Socket]()
    private val workers = new ConcurrentLinkedQueue[Thread]()
    @volatile private var running = true

    val port: Int = listener.getLocalPort

    private def markClientClosed(): Unit =
      if closedAt.compareAndSet(-1L, System.nanoTime()) then closedLatch.countDown(): Unit

    private def serve(socket: Socket): Unit = {
      try {
        socket.setSoTimeout(250)
        val input = socket.getInputStream
        val buffer = new Array[Byte](8192)
        var open = true
        while open && running do {
          try {
            val read = input.read(buffer)
            if read < 0 then {
              if running then markClientClosed()
              open = false
            }
          } catch {
            case _: SocketTimeoutException => ()
            case _: IOException =>
              if running then markClientClosed()
              open = false
          }
        }
      } catch {
        case _: IOException =>
          if running then markClientClosed()
      }
    }

    private val acceptThread = new Thread(
      () => {
        while running do {
          try {
            val socket = listener.accept()
            accepted.incrementAndGet(): Unit
            sockets.add(socket)
            val worker = Thread.ofVirtual().name("stalled-tls-worker").start(() => serve(socket))
            workers.add(worker): Unit
          } catch {
            case _: Throwable if !running => ()
            case _: Throwable => ()
          }
        }
      },
      "stalled-tls-server-accept"
    )
    acceptThread.setDaemon(true)
    acceptThread.start()

    def acceptedConnections: Int = accepted.get()

    def clientClosedAtNanos: Long = closedAt.get()

    def awaitClientClose(timeoutMillis: Long): Boolean =
      closedLatch.await(timeoutMillis, TimeUnit.MILLISECONDS)

    override def close(): Unit = {
      running = false
      try listener.close()
      catch { case _: Throwable => () }
      sockets.forEach { socket =>
        try socket.close()
        catch { case _: Throwable => () }
      }
      workers.forEach { worker =>
        try worker.join(1000L)
        catch { case _: Throwable => () }
      }
      try acceptThread.join(1000L)
      catch { case _: Throwable => () }
    }
  }

  private def runStalledHandshakeScenario(enableHttp2: Boolean): Unit = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val stalled = new StalledTlsServer()
    try {
      val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("tls-ok")))
      val tlsConfig = TlsConfig.default
        .copy(keyStorePath = Some(keystorePath.toString), keyStorePassword = Some(password))
      val serverConfig = HttpServerConfig.localhost
        .withPort(0)
        .withTls(tlsConfig)
        .withHttp2(enableHttp2)

      val clientConfig = HttpClientConfig.default.withInsecureTls.copy(
        connectTimeout = 200.millis,
        requestTimeout = 5.seconds,
        maxConnections = 1,
        enableHttp2 = enableHttp2
      )

      val startNanos = new AtomicLong(0L)
      val elapsedMillis = new AtomicLong(-1L)
      val boundedOutcome =
        new AtomicReference[Option[Result[Throwable, Result[HttpError, Response[Bytes]]]]](None)
      val workingOutcome =
        new AtomicReference[Option[Result[HttpError, Response[Bytes]]]](None)

      val outerDeadline = java.time.Duration.ofMillis(2500L)

      val program = HttpServer.scoped(serverConfig)(handler) { server =>
        for {
          address <- server.start
          stalledUri <- parseUri(s"https://localhost:${stalled.port}/")
          workingUri <- parseUri(s"https://localhost:${address.port}/")
          _ <- HttpClient.scoped(clientConfig) { client =>
            for {
              _ <- Eru
                .effect(startNanos.set(System.nanoTime()))
                .mapError(error => HttpError.NetworkError(s"test clock failed: ${error.getMessage}", Some(error)))
              bounded <- client
                .send(Request.get(stalledUri))
                .attempt
                .timeoutAwaitingCleanup(outerDeadline)
                .attempt
              _ <- Eru.effect {
                boundedOutcome.set(Some(bounded))
                elapsedMillis.set((System.nanoTime() - startNanos.get()) / 1000000L)
              }
                .mapError(error => HttpError.NetworkError(s"test recorder failed: ${error.getMessage}", Some(error)))
              _ <- bounded match {
                case Result.Success(Result.Failure(HttpError.TimeoutError(_))) =>
                  client.send(Request.get(workingUri)).attempt.map(result => workingOutcome.set(Some(result)))
                case _ => Eru.unit
              }
            } yield ()
          }
        } yield ()
      }

      program.attempt.unsafeRunSync() match {
        case Result.Success(_) => ()
        case Result.Failure(error) => fail(s"scenario program failed: $error")
      }

      val elapsed = elapsedMillis.get()
      val outcome = boundedOutcome.get().getOrElse(fail("no request outcome was recorded"))

      outcome match {
        case Result.Success(Result.Failure(error: HttpError.TimeoutError)) =>
          val message = error.message
          assert(message.contains("TLS handshake timeout"), s"unexpected timeout message: $message")
          assert(message.contains("localhost"), s"timeout message must name the host: $message")
          assert(message.contains("200"), s"timeout message must name the configured timeout: $message")
          assertEquals(stalled.acceptedConnections, 1, "the stalled handshake must open exactly one connection")
          assert(elapsed < 2000L, s"handshake timeout returned after $elapsed ms, expected under 2000 ms")
          assert(stalled.awaitClientClose(2000L), "stalled server did not observe the client close within 2000 ms")
          val closedAfterMs = (stalled.clientClosedAtNanos - startNanos.get()) / 1000000L
          assert(closedAfterMs < 2000L, s"client close observed after $closedAfterMs ms, expected under 2000 ms")
          workingOutcome.get() match {
            case Some(Result.Success(response)) =>
              assertEquals(response.status, StatusCode.Ok)
              assertEquals(response.body.asString(Charset.UTF8), "tls-ok")
              if enableHttp2 then assertEquals(response.version, HttpVersion.HTTP_2_0)
              else assertEquals(response.version, HttpVersion.HTTP_1_1)
            case Some(Result.Failure(error)) =>
              fail(s"follow-up request on the same client failed: $error")
            case None =>
              fail("follow-up request on the same client did not run")
          }
        case Result.Failure(outerError) =>
          fail(
            s"request did not fail with HttpError.TimeoutError within ${outerDeadline.toMillis} ms; " +
              s"got outer failure: $outerError"
          )
        case other =>
          fail(s"expected HttpError.TimeoutError, got $other")
      }
    } finally {
      stalled.close()
      Files.deleteIfExists(keystorePath): Unit
    }
  }

  test("TLS - stalled handshake times out at connectTimeout, closes the socket, and reuses the client (HTTP/1.1)") {
    runStalledHandshakeScenario(enableHttp2 = false)
  }

  test(
    "TLS - stalled handshake with HTTP/2 ALPN times out at connectTimeout, closes the socket, and reuses the client"
  ) {
    runStalledHandshakeScenario(enableHttp2 = true)
  }

  test("TLS - HTTPS with compression") {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val largeText = "x" * 10240
      val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text(largeText)))
      val compressedHandler = Middleware.compression(CompressionConfig.default).apply(handler)

      val tlsConfig = TlsConfig.default
        .copy(keyStorePath = Some(keystorePath.toString), keyStorePassword = Some(password))
      val serverConfig = HttpServerConfig.localhost
        .withPort(0)
        .withTls(tlsConfig)

      val testProgram = for {
        server <- HttpServer.create(serverConfig, compressedHandler)
        addr <- server.start

        clientConfig = HttpClientConfig.default.withInsecureTls

        result <- HttpClient.scoped(clientConfig) { client =>
          for {
            uri <- parseUri(s"https://localhost:${addr.port}/test")
            request = Request.get(uri)
            response <- client.send(request)
          } yield {
            assertEquals(response.body.length, 10240)
            assertEquals(response.body.asString(Charset.UTF8), largeText)
          }
        }

        _ <- server.shutdown
      } yield result

      testProgram.assertSuccess
    } finally {
      Files.deleteIfExists(keystorePath): Unit
    }
  }
}
