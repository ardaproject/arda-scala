package org.ardaproject.melian.server

import java.io.{ByteArrayOutputStream, DataInputStream, EOFException, InputStream, OutputStream}
import java.net.{InetSocketAddress, Socket, SocketTimeoutException}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.{SSLContext, SSLSocket, SSLSocketFactory, TrustManager, X509TrustManager}
import scala.collection.mutable.ListBuffer
import scala.util.Try

import org.ardaproject.eru.http.h2.{H2Frame, HpackDecoder}
import org.ardaproject.eru.http.server.ServerAddress

/** Test-local raw HTTP/1.1, HTTP/2, TLS ALPN, and keystore helpers for the live protocol matrix.
  *
  * Mirrors the minimal frame/HPACK pattern from eru-http's test support without importing upstream
  * test sources: literal HPACK headers use no Huffman or dynamic table, response headers decode
  * through main `HpackDecoder`, and all socket reads use bounded timeouts.
  */
object ProtocolTestSupport {

  val FrameData: Int = H2Frame.FrameType.Data.toInt & 0xff
  val FrameHeaders: Int = H2Frame.FrameType.Headers.toInt & 0xff
  val FrameRstStream: Int = H2Frame.FrameType.RstStream.toInt & 0xff
  val FrameSettings: Int = H2Frame.FrameType.Settings.toInt & 0xff
  val FramePing: Int = H2Frame.FrameType.Ping.toInt & 0xff
  val FrameGoAway: Int = H2Frame.FrameType.GoAway.toInt & 0xff
  val FrameWindowUpdate: Int = H2Frame.FrameType.WindowUpdate.toInt & 0xff
  val FlagEndStream: Int = H2Frame.Flags.EndStream.toInt & 0xff
  val FlagAck: Int = H2Frame.Flags.Ack.toInt & 0xff
  val FlagEndHeaders: Int = H2Frame.Flags.EndHeaders.toInt & 0xff
  val ClientPreface: Array[Byte] = H2Frame.ConnectionPreface

  final case class RawFrame(frameType: Int, flags: Int, streamId: Int, payload: Array[Byte]) {
    def isEndStream: Boolean = (flags & FlagEndStream) != 0
    def isEndHeaders: Boolean = (flags & FlagEndHeaders) != 0
    def isAck: Boolean = (flags & FlagAck) != 0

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

  def writeFrame(
    out: OutputStream,
    frameType: Int,
    flags: Int,
    streamId: Int,
    payload: Array[Byte]
  ): Unit = {
    val header = new Array[Byte](H2Frame.HeaderSize)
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
    val header = new Array[Byte](H2Frame.HeaderSize)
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

  /** HPACK literal header field without indexing, new name, no Huffman. Short ASCII names and
    * values only; test headers are all under 127 bytes.
    */
  def literalHeader(name: String, value: String): Array[Byte] = {
    def stringBytes(value: String): Array[Byte] = {
      val bytes = value.getBytes(StandardCharsets.US_ASCII)
      if bytes.length >= 127 then sys.error(s"test literal header too long: ${bytes.length}")
      val out = new Array[Byte](1 + bytes.length)
      out(0) = bytes.length.toByte
      System.arraycopy(bytes, 0, out, 1, bytes.length)
      out
    }
    val prefix = Array[Byte](0x00.toByte)
    prefix ++ stringBytes(name) ++ stringBytes(value)
  }

  def requestHeaderBlock(
    scheme: String,
    method: String,
    path: String,
    authority: String,
    extra: List[(String, String)] = Nil
  ): Array[Byte] = {
    val headers = List(
      (":method", method),
      (":scheme", scheme),
      (":path", path),
      (":authority", authority)
    ) ++ extra
    headers.map { case (name, value) => literalHeader(name, value) }.reduce(_ ++ _)
  }

  def dataBytes(frames: List[RawFrame], streamId: Int): Array[Byte] =
    frames
      .filter(f => f.streamId == streamId && f.frameType == FrameData)
      .foldLeft(Array.emptyByteArray)((acc, f) => acc ++ f.payload)

  def dataText(frames: List[RawFrame], streamId: Int): String =
    new String(dataBytes(frames, streamId), StandardCharsets.UTF_8)

  def authority(address: ServerAddress): String = s"${address.host}:${address.port}"

  final class RawH2Client private (
    val socket: Socket,
    out: OutputStream,
    in: DataInputStream,
    decoder: HpackDecoder
  ) {

    def sendRequest(
      streamId: Int,
      scheme: String,
      authority: String,
      method: String = "GET",
      path: String = "/",
      endStream: Boolean = true,
      extra: List[(String, String)] = Nil
    ): Unit = {
      val block = requestHeaderBlock(scheme, method, path, authority, extra)
      val flags = FlagEndHeaders | (if endStream then FlagEndStream else 0)
      writeFrame(out, FrameHeaders, flags, streamId, block)
    }

    def sendHeaders(streamId: Int, headers: List[(String, String)], endStream: Boolean): Unit = {
      val block = if headers.isEmpty then Array.emptyByteArray
      else headers.map { case (name, value) => literalHeader(name, value) }.reduce(_ ++ _)
      val flags = FlagEndHeaders | (if endStream then FlagEndStream else 0)
      writeFrame(out, FrameHeaders, flags, streamId, block)
    }

    def sendData(streamId: Int, data: Array[Byte], endStream: Boolean = false): Unit = {
      writeFrame(out, FrameData, if endStream then FlagEndStream else 0, streamId, data)
    }

    def flush(): Unit = out.flush()

    def readNextFrame(): RawFrame = readFrame(in)

    def readFramesUntil(maxFrames: Int = 256)(stop: RawFrame => Boolean): List[RawFrame] = {
      val frames = ListBuffer.empty[RawFrame]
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

    def readFramesForStream(streamId: Int, maxFrames: Int = 512): List[RawFrame] = {
      val frames = ListBuffer.empty[RawFrame]
      var done = false
      while !done && frames.length < maxFrames do {
        try {
          val frame = readFrame(in)
          frames += frame
          if frame.frameType == FrameGoAway then done = true
          else if frame.streamId == streamId then {
            val terminal =
              frame.frameType == FrameRstStream ||
                ((frame.frameType == FrameHeaders || frame.frameType == FrameData) && frame.isEndStream)
            if terminal then done = true
          }
        } catch {
          case _: EOFException => done = true
        }
      }
      frames.toList
    }

    def decodeHeaders(frame: RawFrame): List[(String, String)] =
      decoder
        .decode(ByteBuffer.wrap(frame.payload))
        .unsafeRunSync()
        .map { case (name, value, _) => name -> value }

    def close(): Unit = Try(socket.close()): Unit
  }

  object RawH2Client {

    def startOn(socket: Socket, clientSettings: List[(Int, Int)] = Nil): RawH2Client =
      try {
        val out = socket.getOutputStream
        out.write(ClientPreface)
        writeFrame(out, FrameSettings, 0, 0, settingsPayload(clientSettings))
        out.flush()
        new RawH2Client(socket, out, new DataInputStream(socket.getInputStream), new HpackDecoder())
      } catch {
        case error: Throwable =>
          Try(socket.close()): Unit
          throw error
      }
  }

  private def trustAllContext: SSLContext = {
    val trustAll = new X509TrustManager {
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
    }
    val ctx = SSLContext.getInstance("TLS")
    // scalafix:off DisableSyntax.null
    ctx.init(null, Array[TrustManager](trustAll), new SecureRandom())
    // scalafix:on DisableSyntax.null
    ctx
  }

  private val trustAllSocketFactory: SSLSocketFactory = trustAllContext.getSocketFactory

  def openPlainSocket(address: ServerAddress, timeoutMillis: Int = 5000): Socket = {
    val socket = new Socket()
    try {
      socket.setSoTimeout(timeoutMillis)
      socket.connect(new InetSocketAddress(address.host, address.port), timeoutMillis)
      socket
    } catch {
      case error: Throwable =>
        Try(socket.close()): Unit
        throw error
    }
  }

  def openTlsSocket(
    address: ServerAddress,
    alpnProtocols: Array[String],
    timeoutMillis: Int = 5000
  ): SSLSocket = {
    val raw = openPlainSocket(address, timeoutMillis)
    try {
      trustAllSocketFactory.createSocket(raw, address.host, address.port, true) match {
        case tls: SSLSocket =>
          val params = tls.getSSLParameters
          params.setApplicationProtocols(alpnProtocols)
          tls.setSSLParameters(params)
          tls.setSoTimeout(timeoutMillis)
          tls.startHandshake()
          tls
        case other => sys.error(s"expected an SSLSocket, got ${other.getClass.getName}")
      }
    } catch {
      case error: Throwable =>
        Try(raw.close()): Unit
        throw error
    }
  }

  def openH2Tls(
    address: ServerAddress,
    clientSettings: List[(Int, Int)] = Nil,
    timeoutMillis: Int = 5000
  ): RawH2Client = {
    val tls = openTlsSocket(address, Array("h2"), timeoutMillis)
    RawH2Client.startOn(tls, clientSettings)
  }

  def openH2c(
    address: ServerAddress,
    clientSettings: List[(Int, Int)] = Nil,
    timeoutMillis: Int = 5000
  ): RawH2Client = {
    val socket = openPlainSocket(address, timeoutMillis)
    RawH2Client.startOn(socket, clientSettings)
  }

  def requestBytes(
    address: ServerAddress,
    scheme: String,
    streamId: Int = 1,
    method: String = "GET",
    path: String = "/",
    extra: List[(String, String)] = Nil
  ): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    out.write(ClientPreface)
    writeFrame(out, FrameSettings, 0, 0, settingsPayload(Nil))
    val block = requestHeaderBlock(scheme, method, path, authority(address), extra)
    writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, streamId, block)
    out.toByteArray
  }

  final case class RawHttp1Response(
    statusLine: String,
    headers: List[(String, String)],
    body: String,
    trailers: List[(String, String)],
    chunked: Boolean,
    terminalChunkSeen: Boolean
  ) {
    def status: Int = statusLine.split(" ", 3)(1).toInt

    def header(name: String): Option[String] =
      headers.collectFirst { case (field, value) if field.equalsIgnoreCase(name) => value }

    def headerValues(name: String): List[String] =
      headers.collect { case (field, value) if field.equalsIgnoreCase(name) => value }
  }

  private def readHeaderLine(in: InputStream): String = {
    val out = new ByteArrayOutputStream()
    var line: Option[String] = None
    while line.isEmpty do {
      val b = in.read()
      if b < 0 then throw new EOFException("EOF while reading HTTP line")
      if b == '\n' then {
        val bytes = out.toByteArray
        val len = if bytes.nonEmpty && bytes.last == '\r' then bytes.length - 1 else bytes.length
        line = Some(new String(bytes, 0, len, StandardCharsets.ISO_8859_1))
      } else out.write(b)
    }
    line.get
  }

  private def readExact(in: InputStream, length: Int): Array[Byte] = {
    val data = new Array[Byte](length)
    var read = 0
    while read < length do {
      val n = in.read(data, read, length - read)
      if n < 0 then throw new EOFException(s"EOF at $read of $length body bytes")
      read += n
    }
    data
  }

  def readHttp1Response(in: InputStream): RawHttp1Response = {
    val statusLine = readHeaderLine(in)
    val headers = ListBuffer.empty[(String, String)]
    var line = readHeaderLine(in)
    while line.nonEmpty do {
      val colon = line.indexOf(':')
      if colon > 0 then headers += (line.substring(0, colon).trim -> line.substring(colon + 1).trim)
      line = readHeaderLine(in)
    }

    val bodyOut = new ByteArrayOutputStream()
    val trailers = ListBuffer.empty[(String, String)]
    val chunked = headers.exists { case (name, value) =>
      name.equalsIgnoreCase("Transfer-Encoding") &&
      value.toLowerCase(java.util.Locale.ROOT).contains("chunked")
    }
    var terminalChunkSeen = false
    if chunked then {
      var done = false
      while !done do {
        val sizeLine = readHeaderLine(in)
        val size = Integer.parseInt(sizeLine.takeWhile(_ != ';').trim, 16)
        if size == 0 then {
          var trailerLine = readHeaderLine(in)
          while trailerLine.nonEmpty do {
            val colon = trailerLine.indexOf(':')
            if colon > 0 then
              trailers += (trailerLine.substring(0, colon).trim -> trailerLine.substring(colon + 1).trim)
            trailerLine = readHeaderLine(in)
          }
          terminalChunkSeen = true
          done = true
        } else {
          bodyOut.write(readExact(in, size))
          val crlf = readHeaderLine(in)
          if crlf.nonEmpty then sys.error(s"Expected blank line after chunk data, got: $crlf")
        }
      }
    } else {
      val contentLength = headers.collectFirst {
        case (name, value) if name.equalsIgnoreCase("Content-Length") => value.toInt
      }.getOrElse(0)
      if contentLength > 0 then bodyOut.write(readExact(in, contentLength))
    }

    RawHttp1Response(
      statusLine,
      headers.toList,
      new String(bodyOut.toByteArray, StandardCharsets.UTF_8),
      trailers.toList,
      chunked,
      terminalChunkSeen
    )
  }

  def sendHttp1OnSocket(socket: Socket, request: String): RawHttp1Response = {
    val out = socket.getOutputStream
    out.write(request.getBytes(StandardCharsets.US_ASCII))
    out.flush()
    readHttp1Response(socket.getInputStream)
  }

  def sendHttp1(
    address: ServerAddress,
    request: String,
    timeoutMillis: Int = 3000
  ): RawHttp1Response = {
    val socket = openPlainSocket(address, timeoutMillis)
    try sendHttp1OnSocket(socket, request)
    finally Try(socket.close()): Unit
  }

  def readAllUntilEof(socket: Socket): Array[Byte] = {
    val collected = new ByteArrayOutputStream()
    val buffer = new Array[Byte](8192)
    val in = socket.getInputStream
    var done = false
    while !done do {
      val n =
        try in.read(buffer)
        catch {
          case error: SocketTimeoutException => throw error
          case _: java.io.IOException => -1
        }
      if n < 0 then done = true
      else collected.write(buffer, 0, n)
    }
    collected.toByteArray
  }

  def chunkedPost(
    path: String,
    chunks: List[String],
    trailers: List[(String, String)] = Nil,
    connection: String = "close"
  ): String = {
    val chunkData = chunks.map { chunk =>
      val length = chunk.getBytes(StandardCharsets.UTF_8).length
      s"${Integer.toHexString(length)}\r\n$chunk\r\n"
    }.mkString
    val trailerData = trailers.map { case (name, value) => s"$name: $value\r\n" }.mkString
    s"POST $path HTTP/1.1\r\n" +
      "Host: x\r\n" +
      "Transfer-Encoding: chunked\r\n" +
      s"Connection: $connection\r\n" +
      "\r\n" +
      chunkData +
      "0\r\n" +
      trailerData +
      "\r\n"
  }

  private def keytoolExecutable: String = {
    val jdkBin: Path = Paths.get(Option(System.getProperty("java.home")).getOrElse(""), "bin")
    val candidates: Seq[Path] = Seq(jdkBin.resolve("keytool"), jdkBin.resolve("keytool.exe"))
    candidates.find(Files.isExecutable).map(_.toString).getOrElse("keytool")
  }

  def generateSelfSignedKeystore(): (Path, String) = {
    val password = "melian-protocol-test-password"
    val tempDir = Files.createTempDirectory("melian-protocol-tls-")
    val tempFile = tempDir.resolve("keystore.p12")
    val command = Seq(
      keytoolExecutable,
      "-genkeypair",
      "-alias",
      "server",
      "-keyalg",
      "RSA",
      "-keysize",
      "2048",
      "-validity",
      "365",
      "-keystore",
      tempFile.toString,
      "-storepass",
      password,
      "-keypass",
      password,
      "-dname",
      "CN=localhost,O=MelianTest,L=Test,C=US",
      "-storetype",
      "PKCS12"
    )
    val process = new ProcessBuilder(command*).redirectErrorStream(true).start()
    val output = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    val finished = process.waitFor(60, TimeUnit.SECONDS)
    if !finished then {
      process.destroyForcibly(): Unit
      sys.error("keytool genkeypair did not finish within 60s")
    }
    if process.exitValue() != 0 then sys.error(s"keytool genkeypair failed:\n$output")
    (tempFile, password)
  }

  def deleteKeystore(keystore: (Path, String)): Unit = {
    val path = keystore._1
    val _ = Try(Files.deleteIfExists(path))
    Option(path.getParent).foreach(parent => Try(Files.deleteIfExists(parent)): Unit)
  }
}
