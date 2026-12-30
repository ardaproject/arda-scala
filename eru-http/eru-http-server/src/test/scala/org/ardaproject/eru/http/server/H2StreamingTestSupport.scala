package org.ardaproject.eru.http.server

import java.io.{DataInputStream, EOFException, OutputStream}
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.{SSLContext, SSLSocket, SSLSocketFactory}
import scala.util.Try

import org.ardaproject.eru.*
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.h2.{H2ClientConnection, HpackDecoder}
import org.ardaproject.eru.http.server.TestHelpers.*

/** Shared raw HTTP/2 frame and TLS server helpers for the HTTP/2 streaming server specs. */
object H2StreamingTestSupport {

  val FrameData = 0x0
  val FrameHeaders = 0x1
  val FrameRstStream = 0x3
  val FrameSettings = 0x4
  val FramePing = 0x6
  val FrameGoAway = 0x7
  val FrameWindowUpdate = 0x8
  val FlagEndStream = 0x1
  val FlagAck = 0x1
  val FlagEndHeaders = 0x4

  val ClientPreface: Array[Byte] = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes("US-ASCII")

  final case class RawFrame(frameType: Int, flags: Int, streamId: Int, payload: Array[Byte]) {
    def isEndStream: Boolean = (flags & FlagEndStream) != 0
    def isEndHeaders: Boolean = (flags & FlagEndHeaders) != 0
    def rstErrorCode: Option[Int] =
      if frameType == FrameRstStream && payload.length >= 4 then Some(ByteBuffer.wrap(payload, 0, 4).getInt)
      else None
    def goAwayErrorCode: Option[Int] =
      if frameType == FrameGoAway && payload.length >= 8 then Some(ByteBuffer.wrap(payload, 4, 4).getInt)
      else None
  }

  def describe(frames: List[RawFrame]): String =
    frames
      .map(f =>
        s"type=0x${f.frameType.toHexString} sid=${f.streamId} flags=0x${f.flags.toHexString} len=${f.payload.length}"
      )
      .mkString("[", ", ", "]")

  def trustAllContext: SSLContext = {
    val trustAll = new javax.net.ssl.X509TrustManager {
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
    }
    val ctx = SSLContext.getInstance("TLS")
    // scalafix:off DisableSyntax.null
    ctx.init(null, Array(trustAll), new SecureRandom())
    // scalafix:on DisableSyntax.null
    ctx
  }

  def trustAllSocketFactory: SSLSocketFactory = trustAllContext.getSocketFactory

  def writeFrame(out: OutputStream, frameType: Int, flags: Int, streamId: Int, payload: Array[Byte]): Unit = {
    val header = new Array[Byte](9)
    header(0) = ((payload.length >>> 16) & 0xff).toByte
    header(1) = ((payload.length >>> 8) & 0xff).toByte
    header(2) = (payload.length & 0xff).toByte
    header(3) = frameType.toByte
    header(4) = flags.toByte
    header(5) = ((streamId >>> 24) & 0x7f).toByte
    header(6) = ((streamId >>> 16) & 0xff).toByte
    header(7) = ((streamId >>> 8) & 0xff).toByte
    header(8) = (streamId & 0xff).toByte
    out.write(header)
    out.write(payload)
  }

  def settingsPayload(entries: List[(Int, Int)]): Array[Byte] = {
    val buffer = ByteBuffer.allocate(entries.length * 6)
    entries.foreach { case (id, value) =>
      buffer.putShort(id.toShort)
      buffer.putInt(value)
    }
    buffer.array()
  }

  def readFrame(in: DataInputStream): RawFrame = {
    val header = new Array[Byte](9)
    in.readFully(header)
    val length = ((header(0) & 0xff) << 16) | ((header(1) & 0xff) << 8) | (header(2) & 0xff)
    val frameType = header(3) & 0xff
    val flags = header(4) & 0xff
    val streamId =
      ((header(5) & 0x7f) << 24) | ((header(6) & 0xff) << 16) | ((header(7) & 0xff) << 8) | (header(8) & 0xff)
    val payload = new Array[Byte](length)
    if length > 0 then in.readFully(payload)
    RawFrame(frameType, flags, streamId, payload)
  }

  /** Read frames until `stop` returns true, EOF is reached, or `maxFrames` frames are read. */
  def readFramesUntil(in: DataInputStream, maxFrames: Int = 256)(stop: RawFrame => Boolean): List[RawFrame] = {
    val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
    var done = false
    while !done && frames.length < maxFrames do {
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

  /** Read frames until all `streamIds` are terminal (END_STREAM or RST_STREAM) or GOAWAY/EOF. */
  def readFramesForStreams(
    in: DataInputStream,
    out: OutputStream,
    streamIds: Set[Int],
    maxFrames: Int = 512,
    replenishWindows: Boolean = false
  ): List[RawFrame] = {
    val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
    val doneStreams = scala.collection.mutable.Set.empty[Int]
    var done = false
    while !done && frames.length < maxFrames do {
      try {
        val frame = readFrame(in)
        frames += frame
        if replenishWindows && frame.frameType == FrameData && frame.streamId != 0 && frame.payload.nonEmpty then {
          val increment = ByteBuffer.allocate(4).putInt(frame.payload.length).array()
          writeFrame(out, FrameWindowUpdate, 0, 0, increment)
          writeFrame(out, FrameWindowUpdate, 0, frame.streamId, increment)
          out.flush()
        }
        if streamIds.contains(frame.streamId) then {
          if frame.frameType == FrameRstStream ||
            ((frame.frameType == FrameHeaders || frame.frameType == FrameData) && frame.isEndStream)
          then doneStreams += frame.streamId
        }
        if frame.frameType == FrameGoAway || doneStreams.size == streamIds.size then done = true
      } catch {
        case _: EOFException => done = true
      }
    }
    frames.toList
  }

  /** HPACK literal header field without indexing, new name, no Huffman. */
  def literalHeader(name: String, value: String): Array[Byte] = {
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

  def requestHeaderBlock(
    address: ServerAddress,
    method: String = "GET",
    path: String = "/",
    extra: List[(String, String)] = Nil
  ): Array[Byte] = {
    val headers = List(
      (":method", method),
      (":scheme", "https"),
      (":path", path),
      (":authority", s"${address.host}:${address.port}")
    ) ++ extra
    headers.map { case (name, value) => literalHeader(name, value) }.reduce(_ ++ _)
  }

  def sendRequest(
    out: OutputStream,
    streamId: Int,
    address: ServerAddress,
    method: String = "GET",
    path: String = "/",
    endStream: Boolean = true,
    extra: List[(String, String)] = Nil
  ): Unit = {
    val flags = FlagEndHeaders | (if endStream then FlagEndStream else 0)
    writeFrame(out, FrameHeaders, flags, streamId, requestHeaderBlock(address, method, path, extra))
  }

  def decodeHeaders(frame: RawFrame): List[(String, String)] =
    new HpackDecoder()
      .decode(ByteBuffer.wrap(frame.payload))
      .assertSuccess
      .map { case (name, value, _) => name -> value }

  def headersFramesForStream(frames: List[RawFrame], streamId: Int): List[RawFrame] =
    frames.filter(f => f.streamId == streamId && f.frameType == FrameHeaders)

  def trailerHeadersFrame(frames: List[RawFrame], streamId: Int): Option[RawFrame] =
    headersFramesForStream(frames, streamId).lift(1)

  def trailerFields(frames: List[RawFrame], streamId: Int): List[(String, String)] =
    trailerHeadersFrame(frames, streamId).map(decodeHeaders).getOrElse(Nil)

  def dataBytes(frames: List[RawFrame], streamId: Int): Array[Byte] =
    frames
      .filter(f => f.streamId == streamId && f.frameType == FrameData)
      .foldLeft(Array.emptyByteArray)((acc, f) => acc ++ f.payload)

  def dataText(frames: List[RawFrame], streamId: Int): String =
    new String(dataBytes(frames, streamId), UTF_8)

  def tlsConfig(keystorePath: Path, password: String): TlsConfig =
    TlsConfig.default.copy(
      keyStorePath = Some(keystorePath.toString),
      keyStorePassword = Some(password)
    )

  def baseServerConfig(keystorePath: Path, password: String): HttpServerConfig =
    HttpServerConfig.localhost
      .withPort(0)
      .withTls(tlsConfig(keystorePath, password))
      .withHttp2(true)
      .copy(acceptorThreads = 1)

  def withTlsH2Server[A](
    handler: RequestHandler,
    configure: HttpServerConfig => HttpServerConfig = identity
  )(body: ServerAddress => A)(using runtime: EruRuntime): A = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val cfg = configure(baseServerConfig(keystorePath, password))
    try
      HttpServer
        .scoped(cfg)(handler) { server =>
          server.start.flatMap { address =>
            Eru.effect(body(address)).mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
          }
        }
        .assertSuccess
    finally Files.deleteIfExists(keystorePath): Unit
  }

  final case class TlsServerHandle(server: HttpServer, address: ServerAddress, keystorePath: Path) {
    def shutdown(): Unit = {
      Try(server.shutdown.assertSuccess): Unit
      Try(Files.deleteIfExists(keystorePath)): Unit
    }
  }

  def startTlsH2Server(
    handler: RequestHandler,
    configure: HttpServerConfig => HttpServerConfig = identity
  )(using runtime: EruRuntime): TlsServerHandle = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val cfg = configure(baseServerConfig(keystorePath, password))
    val server = HttpServer.create(cfg, handler).assertSuccess
    val address = server.start.assertSuccess
    TlsServerHandle(server, address, keystorePath)
  }

  def openRawH2(
    address: ServerAddress,
    clientSettings: List[(Int, Int)] = Nil
  ): (SSLSocket, OutputStream, DataInputStream) = {
    val raw = new Socket(address.host, address.port)
    try {
      trustAllSocketFactory.createSocket(raw, address.host, address.port, true) match {
        case tls: SSLSocket =>
          val params = tls.getSSLParameters
          params.setApplicationProtocols(Array("h2"))
          tls.setSSLParameters(params)
          tls.setSoTimeout(5000)
          tls.startHandshake()

          val out = tls.getOutputStream
          out.write(ClientPreface)
          writeFrame(out, FrameSettings, 0, 0, settingsPayload(clientSettings))
          out.flush()
          (tls, out, new DataInputStream(tls.getInputStream))
        case other =>
          throw new IllegalStateException(s"expected an SSLSocket, got: ${other.getClass.getName}")
      }
    } catch {
      case e: Throwable =>
        Try(raw.close()): Unit
        throw e
    }
  }

  def withRawH2[A](
    address: ServerAddress,
    clientSettings: List[(Int, Int)] = Nil
  )(script: (SSLSocket, OutputStream, DataInputStream) => A): A = {
    val (tls, out, in) = openRawH2(address, clientSettings)
    try script(tls, out, in)
    finally Try(tls.close()): Unit
  }

  def baseH2cServerConfig: HttpServerConfig =
    HttpServerConfig.localhost
      .withPort(0)
      .withHttp2(true)
      .copy(acceptorThreads = 1)

  final case class H2cServerHandle(server: HttpServer, address: ServerAddress) {
    def shutdown(): Unit = {
      Try(server.shutdown.assertSuccess): Unit
    }
  }

  def withH2cServer[A](
    handler: RequestHandler,
    configure: HttpServerConfig => HttpServerConfig = identity
  )(body: ServerAddress => A)(using runtime: EruRuntime): A = {
    val cfg = configure(baseH2cServerConfig)
    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect(body(address)).mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  def startH2cServer(
    handler: RequestHandler,
    configure: HttpServerConfig => HttpServerConfig = identity
  )(using runtime: EruRuntime): H2cServerHandle = {
    val cfg = configure(baseH2cServerConfig)
    val server = HttpServer.create(cfg, handler).assertSuccess
    val address = server.start.assertSuccess
    H2cServerHandle(server, address)
  }

  def openRawH2c(
    address: ServerAddress,
    clientSettings: List[(Int, Int)] = Nil
  ): (Socket, OutputStream, DataInputStream) = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(5000)
      val out = socket.getOutputStream
      out.write(ClientPreface)
      writeFrame(out, FrameSettings, 0, 0, settingsPayload(clientSettings))
      out.flush()
      (socket, out, new DataInputStream(socket.getInputStream))
    } catch {
      case e: Throwable =>
        Try(socket.close()): Unit
        throw e
    }
  }

  def withRawH2c[A](
    address: ServerAddress,
    clientSettings: List[(Int, Int)] = Nil
  )(script: (Socket, OutputStream, DataInputStream) => A): A = {
    val (socket, out, in) = openRawH2c(address, clientSettings)
    try script(socket, out, in)
    finally Try(socket.close()): Unit
  }

  def connectH2Client(address: ServerAddress)(using runtime: EruRuntime): (SSLSocketChannel, H2ClientConnection) = {
    val socket = java.nio.channels.SocketChannel.open(new java.net.InetSocketAddress(address.host, address.port))
    val channel = SSLSocketChannel.client(
      socket,
      trustAllContext,
      address.host,
      address.port,
      verifyHostname = false,
      alpnProtocols = SSLSocketChannel.Http2Protocols
    )
    channel.doHandshake()
    (channel, H2ClientConnection.connect(channel).assertSuccess)
  }
}
