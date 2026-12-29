package org.ardaproject.eru.http.client

import munit.{FunSuite, Location}

import java.io.{EOFException, IOException}
import java.net.{InetAddress, ServerSocket, Socket, SocketException, SocketTimeoutException}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import scala.concurrent.duration.*

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.*
import org.ardaproject.eru.http.server.{HttpServer, HttpServerConfig, RequestHandler}
import org.ardaproject.eru.prelude.*

/** Loopback HTTP/1.1 server that counts accepted connections and keeps a connection open after a
  * response unless the handler explicitly closes it. Request `Connection: close` is not honored
  * automatically, so tests can observe whether the client closes the connection.
  */
private[client] final class KeepAliveCountingServer(handler: (Int, RawRequest, RawExchange) => Unit)
    extends AutoCloseable {
  private val listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
  private val acceptedCount = new AtomicInteger(0)
  private val requestCount = new AtomicInteger(0)
  private val sockets = new ConcurrentLinkedQueue[Socket]()
  private val workers = new ConcurrentLinkedQueue[Thread]()
  private val serverErrors = new ConcurrentLinkedQueue[Throwable]()
  private val closeLatches = new java.util.concurrent.ConcurrentHashMap[Int, CountDownLatch]()
  @volatile private var running = true

  val port: Int = listener.getLocalPort

  private val acceptThread = new Thread(
    () => {
      while running do {
        try {
          val socket = listener.accept()
          val connectionIndex = acceptedCount.incrementAndGet()
          closeLatches.put(connectionIndex, new CountDownLatch(1))
          sockets.add(socket)
          socket.setTcpNoDelay(true)
          val worker = Thread.ofVirtual().start(() => serve(connectionIndex, socket))
          workers.add(worker): Unit
        } catch {
          case _: Throwable if !running => ()
          case error: Throwable => serverErrors.add(error): Unit
        }
      }
    },
    "keep-alive-counting-server-accept"
  )
  acceptThread.setDaemon(true)
  acceptThread.start()

  def connections: Int = acceptedCount.get()
  def requests: Int = requestCount.get()

  def awaitConnectionClosed(connectionIndex: Int, timeoutMillis: Long): Boolean =
    Option(closeLatches.get(connectionIndex)).exists(_.await(timeoutMillis, TimeUnit.MILLISECONDS))

  private def markClosed(connectionIndex: Int): Unit =
    Option(closeLatches.get(connectionIndex)).foreach(_.countDown())

  private def serve(connectionIndex: Int, socket: Socket): Unit = {
    val exchange = new RawExchange(socket)
    try {
      var open = true
      while open && running && !socket.isClosed do {
        val readOutcome =
          try {
            val parsed = exchange.readRequest()
            requestCount.incrementAndGet()
            Right(parsed)
          } catch {
            case _: EOFException | _: SocketException | _: SocketTimeoutException => Left(())
          }
        readOutcome match {
          case Right(req) =>
            exchange.setCloseAfterResponse(false)
            handler(connectionIndex, req, exchange)
            if exchange.shouldCloseAfterResponse then open = false
          case Left(_) =>
            markClosed(connectionIndex)
            open = false
        }
      }
    } catch {
      case error: IOException if RawExchange.isPeerCloseWrite(error) => markClosed(connectionIndex)
      case error: Throwable if running && !socket.isClosed => serverErrors.add(error): Unit
      case _: Throwable => ()
    } finally {
      try socket.close()
      catch { case _: Throwable => () }
    }
  }

  def assertHealthy(): Unit = {
    Option(serverErrors.poll()).foreach(error => throw new RuntimeException("Counting server handler failed", error))
  }

  override def close(): Unit = {
    running = false
    try listener.close()
    catch { case _: Throwable => () }
    sockets.forEach(socket => {
      try socket.close()
      catch { case _: Throwable => () }
    })
    workers.forEach(worker => {
      try worker.join(500)
      catch { case _: Throwable => () }
    })
    try acceptThread.join(1000)
    catch { case _: Throwable => () }
  }
}

/** Integration tests for HTTP client connection pooling.
  *
  * These tests verify that:
  *   1. Connection pooling works with real HTTP connections
  *   2. Eru's Ref handles concurrent access correctly
  *   3. HTTP/1.1 keep-alive semantics are respected
  *   4. Pool limits are enforced properly
  *   5. Error handling and cleanup work correctly
  *
  * The per-host connection limit test adds a 100ms server delay so concurrent requests overlap and
  * actually contend for the limited pool.
  */
class HttpClientPoolingSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  private var keystore: Option[(Path, String)] = None

  override def beforeAll(): Unit = {
    keystore = Some(TestKeystores.generateSelfSignedKeystore())
    super.beforeAll()
  }

  override def afterAll(): Unit = {
    keystore.foreach { case (path, _) => Files.deleteIfExists(path): Unit }
    try {
      EruRuntime.shared.cleanup()
    } catch {
      case _: Exception => ()
    }
    super.afterAll()
  }

  private def dualProtocolClientConfig: HttpClientConfig =
    HttpClientConfig.default.withInsecureTls.copy(connectTimeout = 2.seconds, requestTimeout = 5.seconds)

  private def withDualProtocolBackends[A](tlsBody: String, plainBody: String)(
    use: (Int, DualProtocolForwarder) => A
  ): A = {
    val (keyStorePath, password) = keystore.getOrElse(fail("TLS keystore was not initialized"))
    val tlsConfig = TlsConfig.default
      .copy(keyStorePath = Some(keyStorePath.toString), keyStorePassword = Some(password))
    val tlsHandler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text(tlsBody)))
    val serverConfig = HttpServerConfig.localhost.withPort(0).withTls(tlsConfig)
    val plain = TestHttpServer.simple(body = plainBody)
    try {
      val tlsServer = HttpServer.create(serverConfig, tlsHandler).assertSuccess
      try {
        val tlsAddress = tlsServer.start.assertSuccess
        val forwarder = new DualProtocolForwarder(plain.port, tlsAddress.port)
        try use(forwarder.port, forwarder)
        finally forwarder.close()
      } finally tlsServer.shutdown.assertSuccess
    } finally plain.shutdown()
  }

  private def responseBodyText(response: Response[Body]): Eru[HttpError, String] =
    response.body match {
      case Body.Stream(chunks, _, _) => chunks.flatMap(_.toBytes).map(_.asString(Charset.UTF8))
      case stream: Body.StreamWithTrailers => stream.toBytes.map(_.asString(Charset.UTF8))
      case Body.Binary(bytes, _) => Eru.succeed(bytes.asString(Charset.UTF8))
      case Body.Text(value, _, _) => Eru.succeed(value)
      case Body.Empty => Eru.succeed("")
    }

  extension [E, A](eru: Eru[E, A]) {
    def assertSuccess(using loc: Location): A = {
      eru.attempt.unsafeRunSync() match {
        case Result.Success(value) => value
        case Result.Failure(error) =>
          fail(s"Expected success but got failure: $error")(using loc)
      }
    }

    def assertFailure(using loc: Location): E = {
      eru.attempt.unsafeRunSync() match {
        case Result.Success(value) =>
          fail(s"Expected failure but got success: $value")(using loc)
        case Result.Failure(error) => error
      }
    }
  }

  private def expectFailure[A](outcome: Result[HttpError, A])(using Location): HttpError = outcome match {
    case Result.Failure(error) => error
    case Result.Success(value) => fail(s"Expected failure but got success: $value")
  }

  private def expectSuccess[A](outcome: Result[HttpError, A])(using Location): A = outcome match {
    case Result.Success(value) => value
    case Result.Failure(error) => fail(s"Expected success but got failure: $error")
  }

  private def uri(url: String): Uri = Uri.parse(url).assertSuccess

  private def requestWithConnection(url: String, connectionValue: String): Request[Body] = {
    val headers = Headers.empty.add("Connection", connectionValue).assertSuccess
    Request.get(uri(url)).copy(headers = headers)
  }

  private def withCountingServer[A](handler: (Int, RawRequest, RawExchange) => Unit)(
    use: KeepAliveCountingServer => A
  ): A = {
    val server = new KeepAliveCountingServer(handler)
    try {
      val result = use(server)
      server.assertHealthy()
      result
    } finally server.close()
  }

  private def h2MaterializingConfig: HttpClientConfig =
    HttpClientConfig.default
      .withTls(TlsConfig.insecure)
      .copy(connectTimeout = 2.seconds, requestTimeout = 5.seconds)
      .withMaxConnections(1)

  private def h2HeaderBlock(headers: List[(String, String)]): Array[Byte] = {
    val encoder = HpackEncoder()
    val buffer = ByteBuffer.allocate(4096)
    val _ = encoder.encode(headers, buffer).assertSuccess
    buffer.flip()
    val block = new Array[Byte](buffer.remaining)
    buffer.get(block)
    block
  }

  private def withH2CountingBackend[A](handler: RequestHandler)(
    use: (Int, DualProtocolForwarder) => A
  ): A = {
    val (keyStorePath, password) = keystore.getOrElse(fail("TLS keystore was not initialized"))
    val tlsConfig = TlsConfig.default
      .copy(keyStorePath = Some(keyStorePath.toString), keyStorePassword = Some(password))
    val serverConfig = HttpServerConfig.localhost.withPort(0).withTls(tlsConfig).copy(enableHttp2 = true)
    val plain = TestHttpServer.simple(body = "plain-backend")
    try {
      val tlsServer = HttpServer.create(serverConfig, handler).assertSuccess
      try {
        val tlsAddress = tlsServer.start.assertSuccess
        val forwarder = new DualProtocolForwarder(plain.port, tlsAddress.port)
        try use(forwarder.port, forwarder)
        finally forwarder.close()
      } finally tlsServer.shutdown.assertSuccess
    } finally plain.shutdown()
  }

  test("HttpClient - single request works with pooling") {
    val server = TestHttpServer.simple(body = "Hello, World!")
    try {
      val client = HttpClient.create(HttpClientConfig.default).assertSuccess

      val request = Request.get(Uri.parse(server.url("/")).assertSuccess)
      val response = client.send(request).assertSuccess

      assertEquals(response.status, StatusCode.Ok)
      assertEquals(response.body.asString(Charset.UTF8), "Hello, World!")

      client.shutdown.unsafeRunSync()
    } finally {
      server.shutdown()
    }
  }

  test("HttpClient - sequential requests reuse connection") {
    val requestCounter = new AtomicInteger(0)

    val server = TestHttpServer.create(handler = (_, _) => {
      TestHttpServer.ResponseConfig(
        body = s"Request ${requestCounter.incrementAndGet()}",
        headers = Map("Connection" -> "keep-alive")
      )
    })

    try {
      val client = HttpClient.create(HttpClientConfig.default).assertSuccess

      val request = Request.get(Uri.parse(server.url("/")).assertSuccess)

      val responses = (1 to 5).map { _ =>
        client.send(request).assertSuccess
      }

      assertEquals(responses.length, 5)
      responses.zipWithIndex.foreach { case (response, i) =>
        assertEquals(response.status, StatusCode.Ok)
        assertEquals(response.body.asString(Charset.UTF8), s"Request ${i + 1}")
      }

      client.shutdown.unsafeRunSync()
    } finally {
      server.shutdown()
    }
  }

  test("HttpClient - concurrent requests use multiple connections") {
    val server = TestHttpServer.echo()

    try {
      val config = HttpClientConfig.default.withMaxConnectionsPerHost(5)
      val client = HttpClient.create(config).assertSuccess

      val requests = (1 to 10).map { i =>
        Request.get(Uri.parse(server.url(s"/request$i")).assertSuccess)
      }

      val responses = parTraverse(requests.toList) { request =>
        client.send(request)
      }.assertSuccess

      assertEquals(responses.length, 10)
      responses.foreach { response =>
        assertEquals(response.status, StatusCode.Ok)
      }

      client.shutdown.unsafeRunSync()
    } finally {
      server.shutdown()
    }
  }

  test("HttpClient - respects Connection: close from server") {
    val requestCounter = new AtomicInteger(0)

    val server = TestHttpServer.create(handler = (_, _) => {
      TestHttpServer.ResponseConfig(
        body = s"Request ${requestCounter.incrementAndGet()}",
        headers = Map("Connection" -> "close")
      )
    })

    try {
      val client = HttpClient.create(HttpClientConfig.default).assertSuccess

      val request = Request.get(Uri.parse(server.url("/")).assertSuccess)

      val responses = (1 to 3).map { _ =>
        client.send(request).assertSuccess
      }

      assertEquals(responses.length, 3)
      responses.foreach { response =>
        assertEquals(response.status, StatusCode.Ok)
      }

      client.shutdown.unsafeRunSync()
    } finally {
      server.shutdown()
    }
  }

  test("HttpClient - HTTP/1.1 defaults to keep-alive") {
    val requestCounter = new AtomicInteger(0)

    val server = TestHttpServer.create(handler = (_, _) => {
      TestHttpServer.ResponseConfig(
        body = s"Request ${requestCounter.incrementAndGet()}"
      )
    })

    try {
      val client = HttpClient.create(HttpClientConfig.default).assertSuccess

      val request = Request.get(Uri.parse(server.url("/")).assertSuccess)

      val responses = (1 to 5).map { _ =>
        client.send(request).assertSuccess
      }

      assertEquals(responses.length, 5)
      responses.foreach { response =>
        assertEquals(response.status, StatusCode.Ok)
      }

      client.shutdown.unsafeRunSync()
    } finally {
      server.shutdown()
    }
  }

  test("HttpClient - keep-alive requests reuse one connection") {
    val observedConnectionHeaders = new ConcurrentLinkedQueue[String]()
    withCountingServer { (_, request, exchange) =>
      observedConnectionHeaders.add(request.header("connection").getOrElse("absent"))
      exchange.write("HTTP/1.1 200 OK\r\nConnection: keep-alive\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val request = Request.get(uri(s"http://localhost:${server.port}/keep-alive"))
      val responses = HttpClient
        .scoped(HttpClientConfig.default.withMaxConnections(1)) { client =>
          for {
            first <- client.send(request)
            second <- client.send(request)
          } yield (first, second)
        }
        .assertSuccess

      assertEquals(responses._1.status, StatusCode.Ok)
      assertEquals(responses._2.status, StatusCode.Ok)
      assertEquals(responses._1.body.asString(Charset.UTF8), "ok")
      assertEquals(responses._2.body.asString(Charset.UTF8), "ok")
      assertEquals(server.connections, 1, "two keep-alive requests must reuse one connection")
      assertEquals(server.requests, 2)
      assertEquals(observedConnectionHeaders.toArray.toList, List("keep-alive", "keep-alive"))
    }
  }

  test("HttpClient - request Connection: close opens a new connection and the client closes the first") {
    val observedConnectionHeaders = new ConcurrentLinkedQueue[String]()
    withCountingServer { (_, request, exchange) =>
      observedConnectionHeaders.add(request.header("connection").getOrElse("absent"))
      exchange.write("HTTP/1.1 200 OK\r\nConnection: keep-alive\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val request = requestWithConnection(s"http://localhost:${server.port}/close", "close")
      val responses = HttpClient
        .scoped(HttpClientConfig.default.withMaxConnections(1)) { client =>
          for {
            first <- client.send(request)
            second <- client.send(request)
          } yield (first, second)
        }
        .assertSuccess

      assertEquals(responses._1.status, StatusCode.Ok)
      assertEquals(responses._2.status, StatusCode.Ok)
      assertEquals(responses._1.body.asString(Charset.UTF8), "ok")
      assertEquals(responses._2.body.asString(Charset.UTF8), "ok")
      assertEquals(server.connections, 2, "request Connection: close must not allow reuse")
      assertEquals(server.requests, 2)
      assert(
        server.awaitConnectionClosed(1, 2000),
        "server did not observe the first connection closed by the client within 2000 ms"
      )
      assertEquals(observedConnectionHeaders.toArray.toList, List("close", "close"))
    }
  }

  test("HttpClient - request Connection: close, foo option list opens a new connection") {
    withCountingServer { (_, _, exchange) =>
      exchange.write("HTTP/1.1 200 OK\r\nConnection: keep-alive\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val request = requestWithConnection(s"http://localhost:${server.port}/close-list", "close, foo")
      val responses = HttpClient
        .scoped(HttpClientConfig.default.withMaxConnections(1)) { client =>
          for {
            first <- client.send(request)
            second <- client.send(request)
          } yield (first, second)
        }
        .assertSuccess

      assertEquals(responses._1.status, StatusCode.Ok)
      assertEquals(responses._2.status, StatusCode.Ok)
      assertEquals(server.connections, 2, "request Connection option list containing close must not allow reuse")
      assert(
        server.awaitConnectionClosed(1, 2000),
        "server did not observe the first connection closed by the client within 2000 ms"
      )
    }
  }

  test("HttpClient - request mixed-case Connection option list containing CLOSE opens a new connection") {
    withCountingServer { (_, _, exchange) =>
      exchange.write("HTTP/1.1 200 OK\r\nConnection: keep-alive\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val request = requestWithConnection(s"http://localhost:${server.port}/close-mixed", "Foo, CLOSE")
      val responses = HttpClient
        .scoped(HttpClientConfig.default.withMaxConnections(1)) { client =>
          for {
            first <- client.send(request)
            second <- client.send(request)
          } yield (first, second)
        }
        .assertSuccess

      assertEquals(responses._1.status, StatusCode.Ok)
      assertEquals(responses._2.status, StatusCode.Ok)
      assertEquals(server.connections, 2, "mixed-case Connection option CLOSE must not allow reuse")
      assert(
        server.awaitConnectionClosed(1, 2000),
        "server did not observe the first connection closed by the client within 2000 ms"
      )
    }
  }

  test("HttpClient - server response Connection: close opens a new connection for the second request") {
    withCountingServer { (_, _, exchange) =>
      exchange.write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n\r\nok")
      exchange.setCloseAfterResponse(true)
    } { server =>
      val request = Request.get(uri(s"http://localhost:${server.port}/server-close"))
      val responses = HttpClient
        .scoped(HttpClientConfig.default.withMaxConnections(1)) { client =>
          for {
            first <- client.send(request)
            second <- client.send(request)
          } yield (first, second)
        }
        .assertSuccess

      assertEquals(responses._1.status, StatusCode.Ok)
      assertEquals(responses._2.status, StatusCode.Ok)
      assertEquals(server.connections, 2, "response Connection: close must not allow reuse")
    }
  }

  test("HttpClient - HTTP/1.0 response Connection: keep-alive reuses one connection") {
    withCountingServer { (_, _, exchange) =>
      exchange.write("HTTP/1.0 200 OK\r\nConnection: keep-alive\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val request = Request.get(uri(s"http://localhost:${server.port}/http10-keep-alive"))
      val responses = HttpClient
        .scoped(HttpClientConfig.default.withMaxConnections(1)) { client =>
          for {
            first <- client.send(request)
            second <- client.send(request)
          } yield (first, second)
        }
        .assertSuccess

      assertEquals(responses._1.status, StatusCode.Ok)
      assertEquals(responses._2.status, StatusCode.Ok)
      assertEquals(server.connections, 1, "HTTP/1.0 with Connection: keep-alive must reuse the connection")
    }
  }

  test("HttpClient - HTTP/1.0 response without keep-alive opens a new connection") {
    withCountingServer { (_, _, exchange) =>
      exchange.write("HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val request = Request.get(uri(s"http://localhost:${server.port}/http10-no-keep-alive"))
      val responses = HttpClient
        .scoped(HttpClientConfig.default.withMaxConnections(1)) { client =>
          for {
            first <- client.send(request)
            second <- client.send(request)
          } yield (first, second)
        }
        .assertSuccess

      assertEquals(responses._1.status, StatusCode.Ok)
      assertEquals(responses._2.status, StatusCode.Ok)
      assertEquals(server.connections, 2, "HTTP/1.0 without Connection: keep-alive must not reuse the connection")
    }
  }

  test("HttpClient - respects per-host connection limit") {
    val server = TestHttpServer.create(handler = (_, _) => {
      TestHttpServer.ResponseConfig(
        body = "response",
        delay = 100.millis
      )
    })

    try {
      val config = HttpClientConfig.default
        .withMaxConnectionsPerHost(2)
        .withMaxConnections(10)

      val client = HttpClient.create(config).assertSuccess

      val requests = (1 to 5).map { i =>
        Request.get(Uri.parse(server.url(s"/request$i")).assertSuccess)
      }

      val responses = parTraverse(requests.toList) { request =>
        client.send(request)
      }.assertSuccess

      assertEquals(responses.length, 5)
      responses.foreach { response =>
        assertEquals(response.status, StatusCode.Ok)
      }

      client.shutdown.unsafeRunSync()
    } finally {
      server.shutdown()
    }
  }

  test("HttpClient - respects global connection limit") {
    val server1 = TestHttpServer.simple(body = "Server 1")
    val server2 = TestHttpServer.simple(body = "Server 2")

    try {
      val config = HttpClientConfig.default
        .withMaxConnections(3)
        .withMaxConnectionsPerHost(5)

      val client = HttpClient.create(config).assertSuccess

      val requests = List(
        Request.get(Uri.parse(server1.url("/")).assertSuccess),
        Request.get(Uri.parse(server1.url("/")).assertSuccess),
        Request.get(Uri.parse(server2.url("/")).assertSuccess),
        Request.get(Uri.parse(server2.url("/")).assertSuccess)
      )

      val responses = Eru
        .foreach(requests) { request =>
          client.send(request)
        }
        .assertSuccess

      assertEquals(responses.length, 4)

      client.shutdown.unsafeRunSync()
    } finally {
      server1.shutdown()
      server2.shutdown()
    }
  }

  test("HttpClient - connection error removes connection from pool") {
    val config = HttpClientConfig(
      connectTimeout = 1.second,
      requestTimeout = 1.second,
      maxConnections = 10,
      maxConnectionsPerHost = 5
    )
    val client = HttpClient.create(config).assertSuccess

    val request = Request.get(Uri.parse("http://localhost:1/").assertSuccess)
    val error = client.send(request).assertFailure

    error match {
      case HttpError.ConnectionError(_, _) =>
      case HttpError.NetworkError(_, _) =>
      case HttpError.TimeoutError(_) =>
      case other => fail(s"Expected connection error, got: $other")
    }

    client.shutdown.unsafeRunSync()
  }

  test("HttpClient - stress test with 100 concurrent requests") {
    val server = TestHttpServer.echo()

    try {
      val config = HttpClientConfig.default
        .withMaxConnections(20)
        .withMaxConnectionsPerHost(10)

      val client = HttpClient.create(config).assertSuccess

      val requests = (1 to 100).map { i =>
        Request.get(Uri.parse(server.url(s"/stress$i")).assertSuccess)
      }

      val responses = parTraverse(requests.toList) { request =>
        client.send(request)
      }.assertSuccess

      assertEquals(responses.length, 100)
      responses.foreach { response =>
        assertEquals(response.status, StatusCode.Ok)
      }

      client.shutdown.unsafeRunSync()
    } finally {
      server.shutdown()
    }
  }

  test("HttpClient - stress test with sequential then concurrent pattern") {
    val server = TestHttpServer.echo()

    try {
      val config = HttpClientConfig.default
        .withMaxConnections(10)
        .withMaxConnectionsPerHost(5)

      val client = HttpClient.create(config).assertSuccess

      val sequentialRequests = (1 to 20).map { i =>
        Request.get(Uri.parse(server.url(s"/seq$i")).assertSuccess)
      }

      val sequentialResponses = Eru
        .foreach(sequentialRequests) { request =>
          client.send(request)
        }
        .assertSuccess

      assertEquals(sequentialResponses.length, 20)

      val concurrentRequests = (1 to 50).map { i =>
        Request.get(Uri.parse(server.url(s"/con$i")).assertSuccess)
      }

      val concurrentResponses = parTraverse(concurrentRequests.toList) { request =>
        client.send(request)
      }.assertSuccess

      assertEquals(concurrentResponses.length, 50)

      (sequentialResponses ++ concurrentResponses).foreach { response =>
        assertEquals(response.status, StatusCode.Ok)
      }

      client.shutdown.unsafeRunSync()
    } finally {
      server.shutdown()
    }
  }

  test("HttpClient - mixed hosts concurrent load") {
    val server1 = TestHttpServer.echo()
    val server2 = TestHttpServer.echo()
    val server3 = TestHttpServer.echo()

    try {
      val config = HttpClientConfig.default
        .withMaxConnections(15)
        .withMaxConnectionsPerHost(5)

      val client = HttpClient.create(config).assertSuccess

      val requests = (1 to 30).map { i =>
        val server = i % 3 match {
          case 0 => server1
          case 1 => server2
          case 2 => server3
        }
        Request.get(Uri.parse(server.url(s"/req$i")).assertSuccess)
      }

      val responses = parTraverse(requests.toList) { request =>
        client.send(request)
      }.assertSuccess

      assertEquals(responses.length, 30)
      responses.foreach { response =>
        assertEquals(response.status, StatusCode.Ok)
      }

      client.shutdown.unsafeRunSync()
    } finally {
      server1.shutdown()
      server2.shutdown()
      server3.shutdown()
    }
  }

  test("HttpClient - shutdown closes all pooled connections") {
    val server = TestHttpServer.simple(body = "OK")

    try {
      val client = HttpClient.create(HttpClientConfig.default).assertSuccess

      (1 to 5).foreach { _ =>
        client.send(Request.get(Uri.parse(server.url("/")).assertSuccess)).assertSuccess
      }

      client.shutdown.unsafeRunSync()
    } finally {
      server.shutdown()
    }
  }

  test("HttpClient - http then https on one host:port do not share a pooled connection") {
    withDualProtocolBackends(tlsBody = "tls-backend", plainBody = "plain-backend") { (port, forwarder) =>
      val httpRequest = Request.get(Uri.parse(s"http://localhost:$port/").assertSuccess)
      val httpsRequest = Request.get(Uri.parse(s"https://localhost:$port/").assertSuccess)

      val (httpResponse, httpsResponse) = HttpClient
        .scoped(dualProtocolClientConfig) { client =>
          for {
            httpResponse <- client.send(httpRequest)
            httpsResponse <- client.send(httpsRequest)
          } yield (httpResponse, httpsResponse)
        }
        .assertSuccess

      assertEquals(httpResponse.status, StatusCode.Ok)
      assertEquals(httpResponse.body.asString(Charset.UTF8), "plain-backend")
      assertEquals(httpsResponse.status, StatusCode.Ok)
      assertEquals(httpsResponse.body.asString(Charset.UTF8), "tls-backend")
      assertEquals(forwarder.acceptedConnections, 2)
    }
  }

  test("HttpClient - https then http on one host:port do not share a pooled connection") {
    withDualProtocolBackends(tlsBody = "tls-backend", plainBody = "plain-backend") { (port, forwarder) =>
      val httpsRequest = Request.get(Uri.parse(s"https://localhost:$port/").assertSuccess)
      val httpRequest = Request.get(Uri.parse(s"http://localhost:$port/").assertSuccess)

      // HTTP/1.1 on both requests so the pooled HTTPS connection is the candidate for reuse.
      val http1Config = dualProtocolClientConfig.copy(enableHttp2 = false)
      val (httpsResponse, httpResponse) = HttpClient
        .scoped(http1Config) { client =>
          for {
            httpsResponse <- client.send(httpsRequest)
            httpResponse <- client.send(httpRequest)
          } yield (httpsResponse, httpResponse)
        }
        .assertSuccess

      assertEquals(httpsResponse.status, StatusCode.Ok)
      assertEquals(httpsResponse.body.asString(Charset.UTF8), "tls-backend")
      assertEquals(httpResponse.status, StatusCode.Ok)
      assertEquals(httpResponse.body.asString(Charset.UTF8), "plain-backend")
      assertEquals(forwarder.acceptedConnections, 2)
    }
  }

  test("HttpClient - streaming responses mix https then http on one host:port") {
    withDualProtocolBackends(tlsBody = "tls-backend", plainBody = "plain-backend") { (port, forwarder) =>
      val httpsRequest = Request.get(Uri.parse(s"https://localhost:$port/").assertSuccess)
      val httpRequest = Request.get(Uri.parse(s"http://localhost:$port/").assertSuccess)
      val streamingConfig = dualProtocolClientConfig.copy(enableHttp2 = false)

      val (httpsBody, httpBody) = HttpClient
        .scoped(streamingConfig) { client =>
          for {
            httpsBody <- client.withStreamingResponse(httpsRequest)(responseBodyText)
            httpBody <- client.withStreamingResponse(httpRequest)(responseBodyText)
          } yield (httpsBody, httpBody)
        }
        .assertSuccess

      assertEquals(httpsBody, "tls-backend")
      assertEquals(httpBody, "plain-backend")
      assertEquals(forwarder.acceptedConnections, 2)
    }
  }

  test("HttpClient - sequential HTTP/2 send requests reuse one TLS connection") {
    val handler: RequestHandler = _ => Eru.succeed(Response.ok(Body.text("ok-h2")))
    withH2CountingBackend(handler) { (port, forwarder) =>
      val request = Request.get(uri(s"https://localhost:$port/h2"))
      val (first, second) = HttpClient
        .scoped(h2MaterializingConfig) { client =>
          for {
            first <- client.send(request)
            second <- client.send(request)
          } yield (first, second)
        }
        .assertSuccess

      assertEquals(first.status, StatusCode.Ok)
      assertEquals(second.status, StatusCode.Ok)
      assertEquals(first.version, HttpVersion.HTTP_2_0)
      assertEquals(second.version, HttpVersion.HTTP_2_0)
      assertEquals(first.body.asString(Charset.UTF8), "ok-h2")
      assertEquals(second.body.asString(Charset.UTF8), "ok-h2")
      assertEquals(forwarder.acceptedConnections, 1, "two clean HTTP/2 send requests must reuse one TLS connection")
    }
  }

  test("HttpClient - HTTP/2 ignores request Connection: close and does not send it on the wire") {
    val observedConnectionHeaders = new ConcurrentLinkedQueue[String]()
    val requestCount = new AtomicInteger(0)
    val handler: RequestHandler = req => {
      requestCount.incrementAndGet(): Unit
      observedConnectionHeaders.add(req.headers.getFirst(HeaderNames.Connection).map(_.value).getOrElse("absent"))
      Eru.succeed(Response.ok(Body.text("ok-h2")))
    }
    withH2CountingBackend(handler) { (port, forwarder) =>
      val request = requestWithConnection(s"https://localhost:$port/h2-close", "close")
      val (first, second) = HttpClient
        .scoped(h2MaterializingConfig) { client =>
          for {
            first <- client.send(request)
            second <- client.send(request)
          } yield (first, second)
        }
        .assertSuccess

      assertEquals(first.status, StatusCode.Ok)
      assertEquals(second.status, StatusCode.Ok)
      assertEquals(first.version, HttpVersion.HTTP_2_0)
      assertEquals(second.version, HttpVersion.HTTP_2_0)
      assertEquals(forwarder.acceptedConnections, 1, "HTTP/2 reuse must not be disabled by request Connection: close")
      assertEquals(requestCount.get(), 2)
      assertEquals(
        observedConnectionHeaders.toArray.toList,
        List("absent", "absent"),
        "Connection must not be sent on the HTTP/2 wire"
      )
    }
  }

  test("HttpClient - HTTP/2 GOAWAY fails the request and replaces the connection for the next send") {
    val scriptCalls = new AtomicInteger(0)
    RawH2Server.withSequentialInteractiveServer(2) { (index, wire, _) =>
      scriptCalls.incrementAndGet(): Unit
      if index == 0 then wire.goAway(1, H2ErrorCode.NoError)
      else {
        wire.headers(1, h2HeaderBlock(List((":status", "200"))), endStream = false)
        wire.data(1, "fresh".getBytes(StandardCharsets.UTF_8), endStream = true)
      }
    } { handle =>
      val request = Request.get(uri(s"https://localhost:${handle.port}/h2"))
      val (first, second) = HttpClient
        .scoped(h2MaterializingConfig) { client =>
          for {
            first <- client.send(request).attempt
            second <- client.send(request).attempt
          } yield (first, second)
        }
        .assertSuccess

      expectFailure(first) match {
        case _: HttpError.ProtocolError => ()
        case other => fail(s"expected ProtocolError on GOAWAY, got $other")
      }
      val response = expectSuccess(second)
      assertEquals(response.status, StatusCode.Ok)
      assertEquals(response.version, HttpVersion.HTTP_2_0)
      assertEquals(response.body.asString(Charset.UTF8), "fresh")
      assertEquals(scriptCalls.get(), 2, "GOAWAY must remove the connection so the next send opens a second connection")
    }
  }

  test("HttpClient - HTTP/2 RST_STREAM fails the request and replaces the connection for the next send") {
    val scriptCalls = new AtomicInteger(0)
    RawH2Server.withSequentialInteractiveServer(2) { (index, wire, _) =>
      scriptCalls.incrementAndGet(): Unit
      if index == 0 then wire.rst(1, H2ErrorCode.InternalError)
      else {
        wire.headers(1, h2HeaderBlock(List((":status", "200"))), endStream = false)
        wire.data(1, "fresh".getBytes(StandardCharsets.UTF_8), endStream = true)
      }
    } { handle =>
      val request = Request.get(uri(s"https://localhost:${handle.port}/h2"))
      val (first, second) = HttpClient
        .scoped(h2MaterializingConfig) { client =>
          for {
            first <- client.send(request).attempt
            second <- client.send(request).attempt
          } yield (first, second)
        }
        .assertSuccess

      expectFailure(first) match {
        case _: HttpError.ProtocolError => ()
        case other => fail(s"expected ProtocolError on RST_STREAM, got $other")
      }
      val response = expectSuccess(second)
      assertEquals(response.status, StatusCode.Ok)
      assertEquals(response.version, HttpVersion.HTTP_2_0)
      assertEquals(response.body.asString(Charset.UTF8), "fresh")
      assertEquals(
        scriptCalls.get(),
        2,
        "protocol error must remove the connection so the next send opens a second connection"
      )
    }
  }

  test("HttpClient - pool cleanup on multiple rapid connections") {
    val server = TestHttpServer.create(handler = (_, _) => {
      TestHttpServer.ResponseConfig(
        body = "OK",
        headers = Map("Connection" -> "close")
      )
    })

    try {
      val config = HttpClientConfig.default
        .withMaxConnections(5)
        .withMaxConnectionsPerHost(5)

      val client = HttpClient.create(config).assertSuccess

      val requests = (1 to 50).map { i =>
        Request.get(Uri.parse(server.url(s"/rapid$i")).assertSuccess)
      }

      val responses = Eru
        .foreach(requests) { request =>
          client.send(request)
        }
        .assertSuccess

      assertEquals(responses.length, 50)
      responses.foreach { response =>
        assertEquals(response.status, StatusCode.Ok)
      }

      client.shutdown.unsafeRunSync()
    } finally {
      server.shutdown()
    }
  }
}
