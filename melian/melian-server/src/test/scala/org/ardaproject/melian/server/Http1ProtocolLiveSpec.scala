package org.ardaproject.melian.server

import munit.FunSuite

import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.util.Try

import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.server.{HttpServerConfig, ServerAddress}
import org.ardaproject.eru.{Eru, EruRuntime}
import org.ardaproject.melian.*
import org.ardaproject.melian.router.Router
import org.ardaproject.melian.server.ProtocolTestSupport.*

/** Live HTTP/1.1 protocol tests for M23 increment 3: SSE (`EventStream`), the
  * `responseWriteTimeout` stalled-write close and recovery, and `maxRequestSize` on a chunked
  * `BodyStream` request.
  *
  * M23: melian-closeout-goal.md objective 4; melian-closeout-decisions-2026-12-30.md M23;
  * melian-audit-findings-v2-2026-12-30.md M23. Existing HTTP/1.1 streaming-response/trailer and
  * streaming-request/trailer coverage stays in `StreamResponseSpec` and `BodyStreamSpec`.
  */
class Http1ProtocolLiveSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def munitTimeout: Duration = 30.seconds

  private given httpErrorRenderer: ErrorRenderer[HttpError] with {
    def render(error: HttpError): Eru[Nothing, Response[Body]] = error match {
      case tooLarge: HttpError.PayloadTooLarge =>
        Eru.succeed(
          ResponseContentType.ensureSync(
            Response(StatusCode.ContentTooLarge, Headers.empty, Body.text(tooLarge.message))
          )
        )
      case _ =>
        Eru.succeed(
          ResponseContentType.ensureSync(
            Response(StatusCode.InternalServerError, Headers.empty, Body.text("http error"))
          )
        )
    }
  }

  private val plainConfig: HttpServerConfig =
    HttpServerConfig.localhost.withPort(0).copy(acceptorThreads = 1)

  private val okHandler: () => Eru[Nothing, Ok[String]] =
    () => Eru.succeed(Ok("ok"))

  private val sseHandler: () => Eru[Nothing, EventStream[ServerSentEvent]] =
    () =>
      Eru.succeed(
        EventStream(
          EventSource.fromServerSentEvents(List(ServerSentEvent.data("one"), ServerSentEvent.data("two")))
        )
      )

  private def consume(body: BodyStream): Eru[HttpError, String] =
    body.chunks.flatMap { initial =>
      def loop(current: ChunkStream, acc: StringBuilder): Eru[HttpError, String] =
        current.pull.flatMap {
          case None => Eru.succeed(acc.toString)
          case Some((chunk, rest)) => loop(rest, acc.append(chunk.asString(Charset.UTF8)))
        }
      loop(initial, new StringBuilder)
    }

  private val uploadHandler: BodyStream => Eru[HttpError, Ok[String]] =
    (body: BodyStream) => consume(body).map(text => Ok(text))

  private val baseRouter: Router = Router.builder
    .get("/ok", okHandler)
    .get("/events", sseHandler)
    .post("/upload", uploadHandler)
    .build
    .getOrElse(sys.error("router build failed"))

  private def withServer[A](config: HttpServerConfig, router: Router)(body: ServerAddress => A): A = {
    val running = MelianServer.start(config, router, ShutdownConfig(gracePeriod = 1.second)).unsafeRunSync()
    try body(running.address)
    finally Try(running.stop.attempt.unsafeRunSync()): Unit
  }

  private def endlessChunks(pulls: AtomicInteger, chunk: Chunk): ChunkStream = {
    def loop(): ChunkStream =
      ChunkStream.eval(
        Eru.effect { pulls.incrementAndGet(): Unit }.attempt.map(_ => ChunkStream.single(chunk) ++ loop())
      )
    loop()
  }

  test("live HTTP/1.1 SSE EventStream streams chunked events with a clean terminal chunk") {
    withServer(plainConfig, baseRouter) { address =>
      val response = sendHttp1(address, "GET /events HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
      assertEquals(response.status, 200)
      assert(
        response.header("Content-Type").exists(_.toLowerCase(java.util.Locale.ROOT).startsWith("text/event-stream")),
        s"Missing event-stream Content-Type: ${response.headers}"
      )
      assertEquals(response.header("Transfer-Encoding"), Some("chunked"))
      assert(response.chunked, "SSE response must use chunked framing")
      assert(response.terminalChunkSeen, "SSE response must end with a clean zero-size chunk")
      assert(response.body.contains("data: one"), s"Missing first SSE event: ${response.body}")
      assert(response.body.contains("data: two"), s"Missing second SSE event: ${response.body}")
    }
  }

  test("live HTTP/1.1 BodyStream enforces maxRequestSize on chunked requests") {
    val config = plainConfig.withMaxRequestSize(8)
    withServer(config, baseRouter) { address =>
      val atCap = sendHttp1(address, chunkedPost("/upload", List("12345678")))
      assertEquals(atCap.status, 200, s"Body: ${atCap.body}")
      assertEquals(atCap.body, "12345678")

      val overCap = sendHttp1(address, chunkedPost("/upload", List("12345678", "9")))
      assertEquals(overCap.status, 413, s"Expected PayloadTooLarge mapped to 413, got: ${overCap.statusLine}")
      assert(!overCap.body.contains("123456789"), s"Oversized body must not be echoed: ${overCap.body}")
    }
  }

  test("live HTTP/1.1 responseWriteTimeout closes a stalled StreamResponse and a fresh request succeeds") {
    val pulls = new AtomicInteger(0)
    val chunk = Chunk.fromString("x" * (32 * 1024))
    val stalledHandler: () => Eru[Nothing, StreamResponse] =
      () => Eru.succeed(StreamResponse(Eru.succeed(endlessChunks(pulls, chunk)), Some(MediaType.textPlain)))
    val router = Router.builder
      .get("/stalled", stalledHandler)
      .get("/ok", okHandler)
      .build
      .getOrElse(sys.error("router build failed"))
    val config = plainConfig.withResponseWriteTimeout(300.millis)

    withServer(config, router) { address =>
      val socket = new Socket()
      try {
        socket.setReceiveBufferSize(4096)
        socket.connect(new InetSocketAddress(address.host, address.port))
        socket.setSoTimeout(4000)
        val started = System.nanoTime()
        val out = socket.getOutputStream
        out.write("GET /stalled HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII))
        out.flush()
        // Leave the response unread so the socket send buffer fills and the server write blocks.
        Thread.sleep(1500L)
        val readStarted = System.nanoTime()
        val bytes = readAllUntilEof(socket)
        val closeMillis = (System.nanoTime() - readStarted) / 1_000_000L
        val totalMillis = (System.nanoTime() - started) / 1_000_000L
        val text = new String(bytes, StandardCharsets.ISO_8859_1)
        assert(text.startsWith("HTTP/1.1 200"), s"Expected response headers, got: ${text.take(80)}")
        assert(!text.endsWith("0\r\n\r\n"), "Expired connection must not deliver the terminal successful chunk")
        assert(closeMillis < 2500L, s"Slow-consumer close took ${closeMillis}ms")
        val pullsAtClose = pulls.get()
        assert(pullsAtClose > 0, "Handler stream should have been pulled before the stall")
        println(
          s"http1-response-write-timeout stall=1500ms close=${closeMillis}ms total=${totalMillis}ms pulls=${pullsAtClose}"
        )
      } finally Try(socket.close()): Unit

      val fresh = sendHttp1(address, "GET /ok HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
      assertEquals(fresh.status, 200, s"Fresh request after timeout: ${fresh.statusLine}")
      assertEquals(fresh.body, "ok")
    }
  }
}
