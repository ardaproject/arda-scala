package org.ardaproject.eru.http.server.hostile

import java.io.{DataInputStream, EOFException, OutputStream}
import java.net.{Socket, SocketTimeoutException}
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import javax.net.ssl.{SSLContext, SSLSocket, SSLSocketFactory}
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.{H2ErrorCode, HpackDecoder}
import org.ardaproject.eru.http.hostile.HostileTestBase
import org.ardaproject.eru.http.server.*
import org.ardaproject.eru.http.server.TestHelpers.*
import org.ardaproject.eru.prelude.*

/** Hostile tests for the HTTP/2 request-body cap (AUDIT C-01), updated for Phase 7 pull-driven
  * request streaming.
  *
  * The handler is dispatched on HEADERS with a pull-driven `Body.Stream`. A body exactly at the cap
  * is consumed by the handler to a clean end and receives a 200 response. DATA that crosses the cap
  * is rejected before enqueueing with `RST_STREAM(ENHANCE_YOUR_CALM)` and no receive-window credit
  * for the offending frame; the handler body stream fails with `HttpError.PayloadTooLarge` and no
  * response HEADERS is delivered. A declared `Content-Length` above the cap is still rejected at
  * HEADERS before handler dispatch and before DATA. Accepted frames replenish stream and connection
  * credit only as the handler pulls them.
  */
class H2BodyCapSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private val maxRequestSize = 1024
  private val streamId = 1

  private val FrameData = 0x0
  private val FrameHeaders = 0x1
  private val FrameRstStream = 0x3
  private val FrameSettings = 0x4
  private val FrameGoAway = 0x7
  private val FrameWindowUpdate = 0x8
  private val FlagEndStream = 0x1
  private val FlagEndHeaders = 0x4

  private val clientPreface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes("US-ASCII")

  private final case class RawFrame(frameType: Int, flags: Int, streamId: Int, payload: Array[Byte])

  private def trustAllSocketFactory: SSLSocketFactory = {
    val trustAll = new javax.net.ssl.X509TrustManager {
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
    }
    val ctx = SSLContext.getInstance("TLS")
    // scalafix:off DisableSyntax.null
    ctx.init(null, Array(trustAll), new SecureRandom())
    // scalafix:on DisableSyntax.null
    ctx.getSocketFactory
  }

  private def writeFrame(
    out: OutputStream,
    frameType: Int,
    flags: Int,
    frameStreamId: Int,
    payload: Array[Byte]
  ): Unit = {
    val header = new Array[Byte](9)
    header(0) = ((payload.length >>> 16) & 0xff).toByte
    header(1) = ((payload.length >>> 8) & 0xff).toByte
    header(2) = (payload.length & 0xff).toByte
    header(3) = frameType.toByte
    header(4) = flags.toByte
    header(5) = ((frameStreamId >>> 24) & 0x7f).toByte
    header(6) = ((frameStreamId >>> 16) & 0xff).toByte
    header(7) = ((frameStreamId >>> 8) & 0xff).toByte
    header(8) = (frameStreamId & 0xff).toByte
    out.write(header)
    out.write(payload)
  }

  private def readFrame(in: DataInputStream): RawFrame = {
    val header = new Array[Byte](9)
    in.readFully(header)
    val length = ((header(0) & 0xff) << 16) | ((header(1) & 0xff) << 8) | (header(2) & 0xff)
    val frameType = header(3) & 0xff
    val flags = header(4) & 0xff
    val frameStreamId =
      ((header(5) & 0x7f) << 24) | ((header(6) & 0xff) << 16) | ((header(7) & 0xff) << 8) | (header(8) & 0xff)
    val payload = new Array[Byte](length)
    if length > 0 then in.readFully(payload)
    RawFrame(frameType, flags, frameStreamId, payload)
  }

  /** HPACK literal header field without indexing, new name, no Huffman. */
  private def literalHeader(name: String, value: String): Array[Byte] = {
    def string(s: String): Array[Byte] = {
      val bytes = s.getBytes("US-ASCII")
      val out = new Array[Byte](1 + bytes.length)
      out(0) = bytes.length.toByte
      System.arraycopy(bytes, 0, out, 1, bytes.length)
      out
    }
    val out = new Array[Byte](1)
    out(0) = 0x00.toByte
    out ++ string(name) ++ string(value)
  }

  private def requestHeaderBlock(address: ServerAddress, extra: List[(String, String)] = Nil): Array[Byte] = {
    val headers = List(
      (":method", "POST"),
      (":scheme", "https"),
      (":path", "/"),
      (":authority", s"${address.host}:${address.port}")
    ) ++ extra
    headers.map { case (name, value) => literalHeader(name, value) }.reduce(_ ++ _)
  }

  private def consumingHandler(
    calls: AtomicInteger,
    observedAccepted: AtomicInteger,
    failure: AtomicReference[Option[HttpError]],
    done: CountDownLatch
  ): RequestHandler = req => {
    calls.incrementAndGet(): Unit
    req.body match {
      case Body.Stream(chunks, _, _) =>
        chunks.flatMap { stream =>
          def loop(current: ChunkStream): Eru[HttpError, Response[Body]] =
            current.pull.attempt.flatMap {
              case Result.Success(None) =>
                done.countDown(): Unit
                Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Empty))
              case Result.Success(Some((chunk, rest))) =>
                observedAccepted.addAndGet(chunk.size): Unit
                loop(rest)
              case Result.Failure(error) =>
                failure.set(Some(error)): Unit
                done.countDown(): Unit
                Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Empty))
            }
          loop(stream)
        }
      case _ =>
        done.countDown(): Unit
        Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Empty))
    }
  }

  private def isResponseOrReset(frame: RawFrame): Boolean =
    (frame.streamId == streamId && (frame.frameType == FrameHeaders || frame.frameType == FrameRstStream)) ||
      frame.frameType == FrameGoAway

  private def readFramesUntil(in: DataInputStream, stop: RawFrame => Boolean): List[RawFrame] = {
    val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
    var done = false
    while !done && frames.length < 64 do {
      try {
        val frame = readFrame(in)
        frames += frame
        if stop(frame) then done = true
      } catch {
        case _: EOFException => done = true
      }
    }
    frames.toList
  }

  private def describe(frames: List[RawFrame]): String =
    frames
      .map(f =>
        s"type=0x${f.frameType.toHexString} stream=${f.streamId} flags=0x${f.flags.toHexString} len=${f.payload.length}"
      )
      .mkString("[", ", ", "]")

  private def decodeStatus(frame: RawFrame): Option[String] = {
    val decoded = new HpackDecoder().decode(ByteBuffer.wrap(frame.payload)).assertSuccess
    decoded.collectFirst { case (name, value, _) if name == ":status" => value }
  }

  private def withTlsH2Server[A](handler: RequestHandler)(body: ServerAddress => A): Unit = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val tlsConfig = TlsConfig.default.copy(
      keyStorePath = Some(keystorePath.toString),
      keyStorePassword = Some(password)
    )
    val cfg = HttpServerConfig.localhost
      .withPort(0)
      .withTls(tlsConfig)
      .withHttp2(true)
      .withMaxRequestSize(maxRequestSize)
      .copy(acceptorThreads = 1)

    val _ = HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect(body(address)).mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .ensure(Eru.effect(Files.deleteIfExists(keystorePath)).attempt.map(_ => ()))
      .assertSuccess
  }

  private def withRawH2[A](address: ServerAddress)(script: (SSLSocket, OutputStream, DataInputStream) => A): A = {
    val raw = new Socket(address.host, address.port)
    try {
      trustAllSocketFactory.createSocket(raw, address.host, address.port, true) match {
        case tls: SSLSocket =>
          try {
            val params = tls.getSSLParameters
            params.setApplicationProtocols(Array("h2"))
            tls.setSSLParameters(params)
            tls.setSoTimeout(5000)
            tls.startHandshake()

            val out = tls.getOutputStream
            out.write(clientPreface)
            writeFrame(out, FrameSettings, 0, 0, Array.emptyByteArray)
            val in = new DataInputStream(tls.getInputStream)
            script(tls, out, in)
          } finally Try(tls.close()): Unit
        case other =>
          fail(s"expected an SSLSocket, got: ${other.getClass.getName}")
      }
    } finally Try(raw.close()): Unit
  }

  test("HTTP/2 body exactly at maxRequestSize is consumed by the handler and answers 200") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val observed = new AtomicInteger(0)
    val failure = new AtomicReference[Option[HttpError]](None)
    val done = new CountDownLatch(1)
    val handler = consumingHandler(calls, observed, failure, done)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        writeFrame(out, FrameHeaders, FlagEndHeaders, streamId, requestHeaderBlock(address))
        writeFrame(out, FrameData, FlagEndStream, streamId, new Array[Byte](maxRequestSize))
        out.flush()

        val frames = readFramesUntil(in, isResponseOrReset)
        assert(
          !frames.exists(f => f.streamId == streamId && f.frameType == FrameRstStream),
          s"server reset the stream: ${describe(frames)}"
        )
        val responseHeaders = frames.find(f => f.streamId == streamId && f.frameType == FrameHeaders)
        assert(responseHeaders.isDefined, s"no response HEADERS received: ${describe(frames)}")
        assertEquals(decodeStatus(responseHeaders.get), Some("200"))
        assert(done.await(3, TimeUnit.SECONDS), "handler did not observe body completion")
        assertEquals(calls.get(), 1, "handler must run for an at-cap body")
        assertEquals(observed.get(), maxRequestSize, "handler must consume the full at-cap body")
        assertEquals(failure.get(), None, s"at-cap body stream must not fail: ${failure.get()}")
      }
    }
  }

  test("HTTP/2 DATA frame above maxRequestSize fails the body stream and sends RST_STREAM(EnhanceYourCalm)") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val observed = new AtomicInteger(0)
    val failure = new AtomicReference[Option[HttpError]](None)
    val done = new CountDownLatch(1)
    val handler = consumingHandler(calls, observed, failure, done)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        writeFrame(out, FrameHeaders, FlagEndHeaders, streamId, requestHeaderBlock(address))
        writeFrame(out, FrameData, FlagEndStream, streamId, new Array[Byte](2 * maxRequestSize))
        out.flush()

        val frames = readFramesUntil(in, isResponseOrReset)
        val rst = frames.find(f => f.streamId == streamId && f.frameType == FrameRstStream)
        assert(
          rst.isDefined,
          s"expected RST_STREAM(EnhanceYourCalm) on stream $streamId; got ${describe(frames)}; " +
            s"handler calls=${calls.get()}"
        )
        val errorCode = ByteBuffer.wrap(rst.get.payload).getInt
        assertEquals(
          errorCode,
          H2ErrorCode.EnhanceYourCalm.value,
          s"expected ENHANCE_YOUR_CALM (0x${H2ErrorCode.EnhanceYourCalm.value.toHexString}); got ${describe(frames)}"
        )
        assert(
          !frames.exists(f => f.streamId == streamId && f.frameType == FrameHeaders),
          s"server delivered a response HEADERS frame for an oversized body: ${describe(frames)}"
        )
        assert(done.await(3, TimeUnit.SECONDS), "handler did not observe body stream failure")
        assertEquals(calls.get(), 1, "handler is dispatched on HEADERS for a streaming request")
        assertEquals(observed.get(), 0, "the offending DATA frame must not be delivered to the handler")
        assertEquals(
          failure.get().map(_.message),
          Some(
            s"Request payload of ${2 * maxRequestSize} bytes exceeds maximum $maxRequestSize bytes " +
              "(RFC 9110 Section 15.5.14)"
          ),
          "handler body stream must fail with HttpError.PayloadTooLarge"
        )
        assert(
          !frames.exists(_.frameType == FrameWindowUpdate),
          s"no WINDOW_UPDATE credit may be issued for the offending frame: ${describe(frames)}"
        )
      }
    }
  }

  test("HTTP/2 body crossing maxRequestSize across frames rejects on accumulation with accepted-byte credit only") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val observed = new AtomicInteger(0)
    val failure = new AtomicReference[Option[HttpError]](None)
    val done = new CountDownLatch(1)
    val handler = consumingHandler(calls, observed, failure, done)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        writeFrame(out, FrameHeaders, FlagEndHeaders, streamId, requestHeaderBlock(address))
        // Four 256-byte frames fill the cap exactly; the final 1024-byte frame is at the cap on its
        // own but pushes the accumulated total to 2048, so only accumulation catches the overflow.
        (1 to 4).foreach { _ =>
          writeFrame(out, FrameData, 0, streamId, new Array[Byte](256))
        }
        out.flush()

        val deadline = System.nanoTime() + 3_000_000_000L
        while observed.get() < maxRequestSize && System.nanoTime() < deadline do Thread.sleep(2L)
        assertEquals(
          observed.get(),
          maxRequestSize,
          "handler must consume the accepted frames before the offending frame"
        )

        writeFrame(out, FrameData, FlagEndStream, streamId, new Array[Byte](maxRequestSize))
        out.flush()

        val frames = readFramesUntil(in, isResponseOrReset)
        val rst = frames.find(f => f.streamId == streamId && f.frameType == FrameRstStream)
        assert(
          rst.isDefined,
          s"expected RST_STREAM(EnhanceYourCalm) on stream $streamId; got ${describe(frames)}; " +
            s"handler calls=${calls.get()}"
        )
        val errorCode = ByteBuffer.wrap(rst.get.payload).getInt
        assertEquals(
          errorCode,
          H2ErrorCode.EnhanceYourCalm.value,
          s"expected ENHANCE_YOUR_CALM; got ${describe(frames)}"
        )
        assert(
          !frames.exists(f => f.streamId == streamId && f.frameType == FrameHeaders),
          s"server delivered a response HEADERS frame for an oversized body: ${describe(frames)}"
        )
        assert(done.await(3, TimeUnit.SECONDS), "handler did not observe body stream failure")
        assertEquals(calls.get(), 1)
        assertEquals(observed.get(), maxRequestSize)
        assertEquals(
          failure.get().map(_.message),
          Some(
            s"Request payload of ${2 * maxRequestSize} bytes exceeds maximum $maxRequestSize bytes " +
              "(RFC 9110 Section 15.5.14)"
          )
        )

        def windowIncrement(frame: RawFrame): Long =
          ByteBuffer.wrap(frame.payload).getInt.toLong & 0x7fffffffL
        val windowUpdates = frames.filter(_.frameType == FrameWindowUpdate)
        val streamCredit = windowUpdates.filter(_.streamId == streamId).map(windowIncrement).sum
        val connectionCredit = windowUpdates.filter(_.streamId == 0).map(windowIncrement).sum
        assertEquals(
          streamCredit,
          maxRequestSize.toLong,
          s"stream receive window must be replenished only for accepted pulled frames; got ${describe(frames)}"
        )
        assertEquals(
          connectionCredit,
          maxRequestSize.toLong,
          s"connection receive window must be replenished only for accepted pulled frames; got ${describe(frames)}"
        )
      }
    }
  }

  test("HTTP/2 declared Content-Length above maxRequestSize is rejected before dispatch and DATA") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val observed = new AtomicInteger(0)
    val failure = new AtomicReference[Option[HttpError]](None)
    val done = new CountDownLatch(1)
    val handler = consumingHandler(calls, observed, failure, done)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (tls, out, in) =>
        val headers = requestHeaderBlock(address, List("content-length" -> (maxRequestSize + 1).toString))
        writeFrame(out, FrameHeaders, FlagEndHeaders, streamId, headers)
        out.flush()

        // The fixed server rejects at HEADERS. A server without the precheck waits for DATA; the
        // short timeout lets that case send the terminating DATA frame and fail on the error code.
        tls.setSoTimeout(1500)
        var frames =
          try readFramesUntil(in, isResponseOrReset)
          catch { case _: SocketTimeoutException => Nil }
        if !frames.exists(isResponseOrReset) then {
          tls.setSoTimeout(5000)
          writeFrame(out, FrameData, FlagEndStream, streamId, Array[Byte](0x61))
          out.flush()
          frames = frames ++ readFramesUntil(in, isResponseOrReset)
        }

        val rst = frames.find(f => f.streamId == streamId && f.frameType == FrameRstStream)
        assert(
          rst.isDefined,
          s"expected RST_STREAM(EnhanceYourCalm) on stream $streamId; got ${describe(frames)}; " +
            s"handler calls=${calls.get()}"
        )
        val errorCode = ByteBuffer.wrap(rst.get.payload).getInt
        assertEquals(
          errorCode,
          H2ErrorCode.EnhanceYourCalm.value,
          s"expected ENHANCE_YOUR_CALM; got ${describe(frames)}"
        )
        assert(
          !frames.exists(f => f.streamId == streamId && f.frameType == FrameHeaders),
          s"server delivered a response HEADERS frame for an oversized declared body: ${describe(frames)}"
        )
        assertEquals(calls.get(), 0, "handler must not run for an oversized declared body")
        assertEquals(observed.get(), 0)
        assert(!done.await(200, TimeUnit.MILLISECONDS), "handler must not run for a rejected declared body")
      }
    }
  }
}
