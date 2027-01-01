package org.ardaproject.melian.server.hostile

import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.hostile.{HostileTestBase, ResourceSnapshot}
import org.ardaproject.eru.http.server.{HttpServer, HttpServerConfig, ServerAddress}
import org.ardaproject.eru.{Eru, EruRuntime, Result as EruResult}
import org.ardaproject.melian.*
import org.ardaproject.melian.router.{Router, SaratiBridge}
import org.ardaproject.melian.server.{MelianServer, ProtocolTestSupport, ShutdownConfig}
import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.codec.Encoder

class ShutdownDrainHostileSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  given Encoder[String, JsonValue] with {
    def encode(value: String): JsonValue = JsonValue.Str(value)
  }

  import SaratiBridge.given

  private val healthHandler: () => Eru[Nothing, Ok[String]] =
    () => Eru.succeed(Ok("health-ok"))
  private val appHandler: () => Eru[Nothing, Ok[String]] =
    () => Eru.succeed(Ok("app-ok"))
  private val postHealthHandler: BodyStream => Eru[Nothing, Ok[String]] =
    (_: BodyStream) => Eru.succeed(Ok("post-health"))
  private val readyHandler: () => Eru[Nothing, Ok[String]] =
    () => Eru.succeed(Ok("ready-ok"))

  private def baseRouter(): Router =
    Router.builder
      .get("/health", healthHandler)
      .get("/app", appHandler)
      .post("/health", postHealthHandler)
      .build
      .getOrElse(fail("router build failed"))

  private def readyzRouter(): Router =
    Router.builder
      .get("/readyz", readyHandler)
      .get("/health", healthHandler)
      .build
      .getOrElse(fail("router build failed"))

  private def getLive(address: ServerAddress, path: String) =
    ProtocolTestSupport.sendHttp1(
      address,
      s"GET $path HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
    )

  private def postLive(address: ServerAddress, path: String) =
    ProtocolTestSupport.sendHttp1(
      address,
      s"POST $path HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    )

  private def assertBounds(before: ResourceSnapshot, after: ResourceSnapshot): Unit = {
    val delta = after.minus(before)
    val heapMb = delta.heapUsedBytes / (1024 * 1024)
    assert(heapMb < 50L, s"Retained heap delta ${heapMb}MB exceeded 50MB bound: $delta")
    assert(delta.threadCount <= 8, s"Thread delta exceeded bound: $delta")
    if ResourceSnapshot.fdCountSupported then
      assert(delta.openFileDescriptors <= 8L, s"FD delta exceeded bound: $delta")
  }

  private def withDrainServer(
    router: Router,
    draining: AtomicBoolean,
    shutdown: ShutdownConfig
  )(check: ServerAddress => Unit): Unit = {
    val handler = MelianServer.drainAwareHandler(router.toHandler, draining, shutdown)
    val program = HttpServer.scoped(HttpServerConfig.localhost.withPort(0).copy(acceptorThreads = 1))(handler) {
      server =>
        for {
          address <- server.start
          _ <- Eru.defer {
            check(address)
            Eru.succeed(())
          }
        } yield ()
    }
    program.attempt.unsafeRunSync() match {
      case EruResult.Success(_) => ()
      case EruResult.Failure(error) => fail(s"Drain server test failed: $error")
    }
  }

  test(
    "live MelianServer.start and stop transition drain state and cut a blocked in-flight request within the grace bound"
  ) {
    requireHostileMode()
    val started = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val completed = new CountDownLatch(1)
    val slowHandler: () => Eru[HttpError, Ok[String]] =
      () =>
        Eru.effect {
          started.countDown()
          val _ = release.await(5, TimeUnit.SECONDS)
          completed.countDown()
          Ok("slow")
        }
          .mapError(e => HttpError.NetworkError(s"slow: ${e.getMessage}", Some(e)))

    val router = Router.builder
      .get("/slow", slowHandler)
      .get("/health", healthHandler)
      .get("/app", appHandler)
      .build
      .getOrElse(fail("router build failed"))

    val config = HttpServerConfig.localhost.withPort(0).copy(acceptorThreads = 1)
    val running = MelianServer
      .start(config, router, ShutdownConfig(gracePeriod = 2.seconds))
      .attempt
      .unsafeRunSync() match {
      case EruResult.Success(server) => server
      case EruResult.Failure(error) => fail(s"MelianServer.start failed: $error")
    }

    val slowSocket = new Socket()
    try {
      assert(running.isRunning, "Server must be running after start")
      assert(!running.isDraining, "Fresh server must not be draining")
      assert(running.address.port > 0, s"Expected a bound ephemeral port: ${running.address}")

      val healthy = getLive(running.address, "/health")
      assertEquals(healthy.status, 200)
      assert(healthy.body.contains("health-ok"), s"Unexpected healthy body: ${healthy.body}")

      slowSocket.setSoTimeout(3000)
      slowSocket.connect(new InetSocketAddress(running.address.host, running.address.port), 3000)
      slowSocket.getOutputStream.write(
        "GET /slow HTTP/1.1\r\nHost: x\r\nConnection: keep-alive\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
      )
      slowSocket.getOutputStream.flush()
      assert(started.await(5, TimeUnit.SECONDS), "Slow handler did not start")

      val stopError = new AtomicReference[String]("none")
      val stopElapsedNanos = new AtomicLong(0L)
      val stopDone = new CountDownLatch(1)

      // RunningServer.stop evaluates its draining block and server.shutdown eagerly; isRunning
      // flips false when shutdown is entered, while the in-flight drain is bounded by gracePeriod.
      val stopEffect = running.stop
      assert(running.isDraining, "stop must mark the server draining")
      assert(!running.isRunning, "stop must clear isRunning before the in-flight drain completes")

      val stopThread = new Thread(new Runnable {
        def run(): Unit = {
          val startNanos = System.nanoTime()
          stopEffect.attempt.unsafeRunSync() match {
            case EruResult.Success(_) => ()
            case EruResult.Failure(error) => stopError.set(error.toString)
          }
          stopElapsedNanos.set(System.nanoTime() - startNanos)
          stopDone.countDown()
        }
      })
      stopThread.start()

      val cutStarted = System.nanoTime()
      val cutOutcome = Try {
        val buffer = new Array[Byte](256)
        slowSocket.getInputStream.read(buffer)
      }
      val cutMillis = (System.nanoTime() - cutStarted) / 1_000_000L
      cutOutcome match {
        case scala.util.Success(n) if n < 0 => ()
        case scala.util.Failure(_: java.io.IOException) => ()
        case other => fail(s"Expected in-flight request to be cut, got: $other")
      }
      assert(cutMillis < 3000L, s"In-flight socket cut took ${cutMillis}ms")

      assert(stopDone.await(4, TimeUnit.SECONDS), "stop did not return within the grace bound")
      val stopMillis = stopElapsedNanos.get() / 1_000_000L
      assert(stopMillis < 4000L, s"stop took ${stopMillis}ms with a 2s grace period")
      assertEquals(stopError.get(), "none")
      assert(running.isDraining, "Server must still be draining after stop")
      assert(!running.isRunning, "Server must not be running after stop")
      assert(
        completed.getCount() == 1L,
        "The blocked in-flight handler was cut before it could complete"
      )
      stopThread.join(5000)
    } finally {
      release.countDown()
      Try(slowSocket.close()): Unit
    }
  }

  test(
    "production drainAwareHandler answers 503 on GET healthPath while draining and honors healthDuringDrain controls"
  ) {
    requireHostileMode()
    val router = baseRouter()

    val flag = new AtomicBoolean(false)
    withDrainServer(router, flag, ShutdownConfig(healthDuringDrain = false, healthPath = "/health")) { address =>
      val healthy = getLive(address, "/health")
      assertEquals(healthy.status, 200)
      assert(healthy.body.contains("health-ok"), s"Unexpected healthy body: ${healthy.body}")

      val healthyApp = getLive(address, "/app")
      assertEquals(healthyApp.status, 200)
      assert(healthyApp.body.contains("app-ok"), s"Unexpected healthy app body: ${healthyApp.body}")

      flag.set(true)
      val draining = getLive(address, "/health")
      assertEquals(draining.status, 503)
      assertEquals(draining.header("Content-Type"), Some("text/plain; charset=utf-8"))
      assertEquals(draining.body, "draining")

      val appWhileDraining = getLive(address, "/app")
      assertEquals(appWhileDraining.status, 200)
      assert(
        appWhileDraining.body.contains("app-ok"),
        s"Non-health GET changed while draining: ${appWhileDraining.body}"
      )

      val postHealth = postLive(address, "/health")
      assertEquals(postHealth.status, 200)
      assert(postHealth.body.contains("post-health"), s"Non-GET health changed while draining: ${postHealth.body}")

      flag.set(false)
      val recovered = getLive(address, "/health")
      assertEquals(recovered.status, 200)
      assert(recovered.body.contains("health-ok"), s"Health did not recover: ${recovered.body}")
    }

    val customFlag = new AtomicBoolean(true)
    withDrainServer(
      readyzRouter(),
      customFlag,
      ShutdownConfig(healthDuringDrain = false, healthPath = "/readyz")
    ) { address =>
      val readyz = getLive(address, "/readyz")
      assertEquals(readyz.status, 503)
      assertEquals(readyz.body, "draining")
      val health = getLive(address, "/health")
      assertEquals(health.status, 200)
      assert(health.body.contains("health-ok"), s"Non-configured health path changed: ${health.body}")
    }

    val passThroughFlag = new AtomicBoolean(true)
    withDrainServer(
      router,
      passThroughFlag,
      ShutdownConfig(healthDuringDrain = true, healthPath = "/health")
    ) { address =>
      val health = getLive(address, "/health")
      assertEquals(health.status, 200)
      assert(
        health.body.contains("health-ok"),
        s"healthDuringDrain=true must leave health to the handler: ${health.body}"
      )
    }
  }

  test("repeated start and stop cycles stay within ResourceSnapshot bounds") {
    requireHostileMode()
    val router = baseRouter()
    val config = HttpServerConfig.localhost.withPort(0).copy(acceptorThreads = 1)

    def cycle(): Unit = {
      val running = MelianServer
        .start(config, router, ShutdownConfig(gracePeriod = 500.millis))
        .attempt
        .unsafeRunSync() match {
        case EruResult.Success(server) => server
        case EruResult.Failure(error) => fail(s"start failed in cycle: $error")
      }
      val response = getLive(running.address, "/health")
      assertEquals(response.status, 200)
      assert(response.body.contains("health-ok"), s"Unexpected cycle body: ${response.body}")
      running.stop.attempt.unsafeRunSync() match {
        case EruResult.Success(_) => ()
        case EruResult.Failure(error) => fail(s"stop failed in cycle: $error")
      }
      assert(running.isDraining, "Cycle server must be draining after stop")
      assert(!running.isRunning, "Cycle server must be stopped after stop")
    }

    cycle()
    val before = ResourceSnapshot.capture()
    var i = 0
    while i < 10 do {
      cycle()
      i += 1
    }
    val after = ResourceSnapshot.capture()
    assertBounds(before, after)
  }
}
