package org.ardaproject.eru.http.client.hostile

import java.io.IOException
import java.net.{InetAddress, ServerSocket, Socket, SocketTimeoutException}
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import scala.concurrent.duration.*

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.client.*
import org.ardaproject.eru.http.client.TestHelpers.*
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.eru.http.server.*
import org.ardaproject.eru.prelude.*

/** Hostile client TLS handshake deadline tests.
  *
  * A raw TCP server accepts connections and reads client bytes without ever completing a TLS
  * handshake. The client must fail each attempt near `connectTimeout` with
  * `HttpError.TimeoutError`, close the socket so the server observes the close, release the
  * `maxConnections = 1` permit, and still serve a working TLS request on the same client.
  *
  * Measurement limits: `ResourceSnapshot` observes retained heap after two GC hints, platform
  * thread count (virtual threads are not included), and Unix FD count where supported. Timing is
  * wall-clock elapsed around the bounded request in the forked test JVM; the spread includes
  * scheduling and timer granularity.
  */
class TlsHandshakeHostileSpec extends HostileTestBase {

  given EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    super.afterAll()
  }

  private val HeapBoundBytes = 32L * 1024 * 1024
  private val ThreadBound = 8
  private val FdBound = 8
  private val Attempts = 10
  private val ConnectTimeout = 200.millis
  private val OuterDeadlineMillis = 2000L
  private val LowerBoundMillis = 150L
  private val UpperBoundMillis = 1500L

  private def effect[A](body: => A): Eru[HttpError, A] =
    Eru
      .effect(body)
      .mapError(t => HttpError.NetworkError(s"Hostile TLS test helper failed: ${t.getMessage}", Some(t)))

  private def parseUri(url: String): Eru[HttpError, Uri] =
    Uri
      .parse(url)
      .mapError(error => HttpError.InvalidRequest(InvalidRequest(s"Invalid URI: ${error.reason}", error.rfc)))

  private final class StalledTlsServer extends AutoCloseable {
    private val listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val accepted = new AtomicInteger(0)
    private val closeLatches = new ConcurrentHashMap[Int, CountDownLatch]()
    private val sockets = new ConcurrentLinkedQueue[Socket]()
    private val workers = new ConcurrentLinkedQueue[Thread]()
    @volatile private var running = true

    val port: Int = listener.getLocalPort

    private def latchFor(index: Int): CountDownLatch = {
      val fresh = new CountDownLatch(1)
      Option(closeLatches.putIfAbsent(index, fresh)).getOrElse(fresh)
    }

    private def serve(index: Int, socket: Socket): Unit = {
      val latch = latchFor(index)
      try {
        socket.setSoTimeout(200)
        val input = socket.getInputStream
        val buffer = new Array[Byte](8192)
        var open = true
        while open && running do {
          try {
            val read = input.read(buffer)
            if read < 0 then {
              if running then latch.countDown(): Unit
              open = false
            }
          } catch {
            case _: SocketTimeoutException => ()
            case _: IOException =>
              if running then latch.countDown(): Unit
              open = false
          }
        }
      } catch {
        case _: IOException => if running then latch.countDown(): Unit
      } finally {
        try socket.close()
        catch { case _: Throwable => () }
      }
    }

    private val acceptThread = new Thread(
      () => {
        while running do {
          try {
            val socket = listener.accept()
            val index = accepted.incrementAndGet()
            val _ = latchFor(index)
            sockets.add(socket)
            val worker = Thread.ofVirtual().name(s"stalled-tls-hostile-$index").start(() => serve(index, socket))
            workers.add(worker): Unit
          } catch {
            case _: Throwable if !running => ()
            case _: Throwable => ()
          }
        }
      },
      "stalled-tls-hostile-accept"
    )
    acceptThread.setDaemon(true)
    acceptThread.start()

    def acceptedConnections: Int = accepted.get()

    def awaitClientClose(index: Int, timeoutMillis: Long): Boolean =
      latchFor(index).await(timeoutMillis, TimeUnit.MILLISECONDS)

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

  private final case class StalledAttempt(
    index: Int,
    elapsedMillis: Long,
    outcome: Result[Throwable, Result[HttpError, Response[Bytes]]],
    accepted: Int,
    clientCloseObserved: Boolean
  )

  private final case class TlsScenarioResult(
    before: ResourceSnapshot,
    after: ResourceSnapshot,
    attempts: List[StalledAttempt],
    working: Result[HttpError, Response[Bytes]]
  )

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
        connectTimeout = ConnectTimeout,
        requestTimeout = 5.seconds,
        maxConnections = 1,
        enableHttp2 = enableHttp2
      )

      val program = HttpServer.scoped(serverConfig)(handler) { server =>
        for {
          address <- server.start
          stalledUri <- parseUri(s"https://localhost:${stalled.port}/")
          workingUri <- parseUri(s"https://localhost:${address.port}/")
          result <- HttpClient.scoped(clientConfig) { client =>
            for {
              before <- effect(ResourceSnapshot.capture())
              attempts <- Eru.foreach(1 to Attempts) { attempt =>
                for {
                  startNanos <- effect(System.nanoTime())
                  outcome <- client
                    .send(Request.get(stalledUri))
                    .attempt
                    .timeoutAwaitingCleanup(java.time.Duration.ofMillis(OuterDeadlineMillis))
                    .attempt
                  elapsedMillis <- effect((System.nanoTime() - startNanos) / 1000000L)
                  clientCloseObserved <- effect(stalled.awaitClientClose(attempt, 2000L))
                  acceptedCount <- effect(stalled.acceptedConnections)
                } yield StalledAttempt(attempt, elapsedMillis, outcome, acceptedCount, clientCloseObserved)
              }
              working <- client.send(Request.get(workingUri)).attempt
              after <- effect(ResourceSnapshot.capture())
            } yield TlsScenarioResult(before, after, attempts, working)
          }
        } yield result
      }

      val scenario = program.assertSuccess
      val protocol = if enableHttp2 then "HTTP/2 ALPN" else "HTTP/1.1"
      val elapsedValues = scenario.attempts.map(_.elapsedMillis)
      val minElapsed = elapsedValues.min
      val maxElapsed = elapsedValues.max
      val meanElapsed = elapsedValues.sum / elapsedValues.size.toDouble

      scenario.attempts.foreach { attempt =>
        attempt.outcome match {
          case Result.Success(Result.Failure(error: HttpError.TimeoutError)) =>
            val message = error.message
            assert(message.contains("TLS handshake timeout"), s"unexpected timeout message: $message")
            assert(message.contains("localhost"), s"timeout message must name the host: $message")
            assert(
              message.contains(ConnectTimeout.toString),
              s"timeout message must name the configured timeout '$ConnectTimeout': $message"
            )
          case Result.Failure(outerError) =>
            fail(
              s"$protocol attempt ${attempt.index} did not fail with HttpError.TimeoutError within " +
                s"$OuterDeadlineMillis ms; outer failure: $outerError"
            )
          case other =>
            fail(s"$protocol attempt ${attempt.index} expected HttpError.TimeoutError, got $other")
        }
        assertEquals(
          attempt.accepted,
          attempt.index,
          s"$protocol attempt ${attempt.index} must open exactly one stalled connection"
        )
        assert(
          attempt.clientCloseObserved,
          s"$protocol attempt ${attempt.index} server did not observe the client close within 2000 ms"
        )
        assert(
          attempt.elapsedMillis >= LowerBoundMillis,
          s"$protocol attempt ${attempt.index} returned after ${attempt.elapsedMillis} ms, below the " +
            s"$LowerBoundMillis ms floor for a $ConnectTimeout deadline"
        )
        assert(
          attempt.elapsedMillis < UpperBoundMillis,
          s"$protocol attempt ${attempt.index} returned after ${attempt.elapsedMillis} ms, expected under " +
            s"$UpperBoundMillis ms"
        )
      }

      scenario.working match {
        case Result.Success(response) =>
          assertEquals(response.status, StatusCode.Ok)
          assertEquals(response.body.asString(Charset.UTF8), "tls-ok")
          if enableHttp2 then assertEquals(response.version, HttpVersion.HTTP_2_0)
          else assertEquals(response.version, HttpVersion.HTTP_1_1)
        case Result.Failure(error) =>
          fail(s"$protocol follow-up TLS request on the same client failed: $error")
      }

      val delta = scenario.after.minus(scenario.before)
      println(
        s"TLS handshake hostile $protocol: attempts=$Attempts deadline=$ConnectTimeout " +
          s"elapsedMs=${elapsedValues.mkString("[", ",", "]")} min=$minElapsed max=$maxElapsed " +
          f"mean=$meanElapsed%.1f spread=${maxElapsed - minElapsed}ms " +
          s"bounds=[$LowerBoundMillis,$UpperBoundMillis)ms delta=$delta " +
          s"heapBytes=${delta.heapUsedBytes} nonHeapBytes=${delta.nonHeapUsedBytes} " +
          s"fds=${delta.openFileDescriptors} threads=${delta.threadCount} peakThreads=${delta.peakThreadCount} " +
          s"bounds=heap<$HeapBoundBytes threads<=$ThreadBound fds<=$FdBound " +
          "conditions=HOSTILE=true forked-test-jvm ResourceSnapshot.capture=2xSystem.gc+50ms"
      )
      assert(
        delta.heapUsedBytes < HeapBoundBytes,
        s"$protocol heap delta ${delta.heapUsedBytes} bytes exceeds $HeapBoundBytes"
      )
      assert(
        delta.threadCount <= ThreadBound,
        s"$protocol thread delta ${delta.threadCount} exceeds $ThreadBound"
      )
      if ResourceSnapshot.fdCountSupported then {
        assert(
          delta.openFileDescriptors <= FdBound,
          s"$protocol FD delta ${delta.openFileDescriptors} exceeds $FdBound"
        )
      }
    } finally {
      stalled.close()
      Files.deleteIfExists(keystorePath): Unit
    }
  }

  test(
    "client TLS handshake deadline - HTTP/1.1 stalled handshakes time out near the deadline, close each socket, and stay bounded"
  ) {
    requireHostileMode()
    runStalledHandshakeScenario(enableHttp2 = false)
  }

  test(
    "client TLS handshake deadline - HTTP/2 ALPN stalled handshakes time out near the deadline, close each socket, and stay bounded"
  ) {
    requireHostileMode()
    runStalledHandshakeScenario(enableHttp2 = true)
  }

  test("client connectTimeout rejects zero, negative, and infinite values at construction") {
    requireHostileMode()
    List(0.seconds, 0.millis, (-1).millis, (-100).millis, Duration.Inf, Duration.MinusInf).foreach { value =>
      val error = intercept[IllegalArgumentException] {
        HttpClientConfig.default.copy(connectTimeout = value)
      }
      assert(error.getMessage.contains("connectTimeout must be a positive finite duration"), error.getMessage)
    }
  }
}
