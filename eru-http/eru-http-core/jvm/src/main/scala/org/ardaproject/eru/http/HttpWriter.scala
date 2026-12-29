package org.ardaproject.eru.http

import java.nio.ByteBuffer
import java.nio.channels.WritableByteChannel
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

import org.ardaproject.eru.*

/** HTTP/1.1 Writer for requests and responses.
  *
  * Implements RFC 9112 (HTTP/1.1) serialization using blocking NIO. Designed to work efficiently
  * with Eru's Virtual Threads.
  *
  * Accepts any WritableByteChannel, allowing both plain SocketChannel and SSL-wrapped channels.
  */
object HttpWriter {

  private val CRLF = "\r\n"
  private val SP = " "
  private val COLON = ": "

  /** Write an HTTP request to a channel.
    *
    * Format (RFC 9112 Section 3): request-line = method SP request-target SP HTTP-version CRLF *(
    * header-field CRLF ) CRLF [ message-body ]
    *
    * @param channel
    *   The channel to write to (SocketChannel, SSLSocketChannel, etc.)
    * @param request
    *   The request to write
    */
  def writeRequest(channel: WritableByteChannel, request: Request[Body]): Eru[HttpError, Unit] =
    Eru.effect {
      val requestTarget = buildRequestTarget(request.uri)
      val requestLine = s"${request.method.value}$SP$requestTarget$SP${formatVersion(request.version)}$CRLF"

      val headersStr = buildHeaders(request.headers)

      // Encode through writeString (bytes up to U+00FF direct, above that UTF-8) so this path and
      // writeRequestWithBuffer produce identical bytes.
      val headerText = requestLine + headersStr + CRLF
      val buffer = ByteBuffer.allocate(headerText.length * 3 + 16)
      writeString(buffer, headerText)
      buffer.flip()
      writeAll(channel, buffer)
    }.flatMap { _ =>
      writeBody(channel, request.body, None)
    }.mapError {
      case e: HttpError => e
      case e: Exception => HttpError.NetworkError(s"Error writing request: ${e.getMessage}", Some(e))
      case e: Throwable => HttpError.NetworkError(s"Error writing request: ${e.getMessage}", Some(e))
    }

  /** Write an HTTP request to a channel using a pooled ByteBuffer.
    *
    * This version reuses a provided ByteBuffer to avoid allocations.
    *
    * @param channel
    *   The channel to write to (SocketChannel, SSLSocketChannel, etc.)
    * @param request
    *   The request to write
    * @param buffer
    *   A reusable ByteBuffer (will be cleared before use)
    */
  def writeRequestWithBuffer(
    channel: WritableByteChannel,
    request: Request[Body],
    buffer: ByteBuffer
  ): Eru[HttpError, Unit] =
    Eru.effect {
      buffer.clear()

      val requestTarget = buildRequestTarget(request.uri)
      writeString(buffer, request.method.value)
      buffer.put(' '.toByte)
      writeString(buffer, requestTarget)
      buffer.put(' '.toByte)
      writeString(buffer, formatVersion(request.version))
      buffer.put('\r'.toByte)
      buffer.put('\n'.toByte)

      request.headers.foreach { (name, value) =>
        writeString(buffer, name)
        buffer.put(':'.toByte)
        buffer.put(' '.toByte)
        writeString(buffer, value)
        buffer.put('\r'.toByte)
        buffer.put('\n'.toByte): Unit
      }

      buffer.put('\r'.toByte)
      buffer.put('\n'.toByte)

      buffer.flip()
      writeAll(channel, buffer)
    }.flatMap { _ =>
      writeBody(channel, request.body, None)
    }.mapError {
      case e: HttpError => e
      case e: Exception => HttpError.NetworkError(s"Error writing request: ${e.getMessage}", Some(e))
      case e: Throwable => HttpError.NetworkError(s"Error writing request: ${e.getMessage}", Some(e))
    }

  /** Write an HTTP response to a channel.
    *
    * Format (RFC 9112 Section 4): status-line = HTTP-version SP status-code SP [ reason-phrase ]
    * CRLF *( header-field CRLF ) CRLF [ message-body ]
    *
    * @param channel
    *   The channel to write to (SocketChannel, SSLSocketChannel, etc.)
    * @param response
    *   The response to write
    */
  def writeResponse(channel: WritableByteChannel, response: Response[Body]): Eru[HttpError, Unit] =
    Eru.effect {
      val statusLine =
        s"${formatVersion(response.version)}$SP${response.status.value}$SP${response.status.reasonPhrase}$CRLF"

      val headersStr = buildHeaders(response.headers)

      // Encode through writeString (bytes up to U+00FF direct, above that UTF-8) so this path and
      // writeResponseWithBuffer produce identical bytes.
      val headerText = statusLine + headersStr + CRLF
      val buffer = ByteBuffer.allocate(headerText.length * 3 + 16)
      writeString(buffer, headerText)
      buffer.flip()
      writeAll(channel, buffer)
    }.flatMap { _ =>
      writeBody(channel, response.body, None)
    }.mapError {
      case e: HttpError => e
      case e: Exception => HttpError.NetworkError(s"Error writing response: ${e.getMessage}", Some(e))
      case e: Throwable => HttpError.NetworkError(s"Error writing response: ${e.getMessage}", Some(e))
    }

  /** Write an HTTP response to a channel using a reusable ByteBuffer.
    *
    * This version writes headers directly to the provided buffer, avoiding string concatenation and
    * getBytes() calls.
    *
    * @param channel
    *   The channel to write to (SocketChannel, SSLSocketChannel, etc.)
    * @param response
    *   The response to write
    * @param buffer
    *   A reusable ByteBuffer (will be cleared before use, must be large enough for headers)
    */
  def writeResponseWithBuffer(
    channel: WritableByteChannel,
    response: Response[Body],
    buffer: ByteBuffer
  ): Eru[HttpError, Unit] =
    Eru.effect {
      fillResponseHeaders(response, buffer)
      writeAll(channel, buffer)
    }.flatMap { _ =>
      writeBody(channel, response.body, None)
    }.mapError {
      case e: HttpError => e
      case e: Exception => HttpError.NetworkError(s"Error writing response: ${e.getMessage}", Some(e))
      case e: Throwable => HttpError.NetworkError(s"Error writing response: ${e.getMessage}", Some(e))
    }

  /** Write an HTTP response with a per-write stalled-progress deadline.
    *
    * The deadline bounds each pending socket write, reset after every write call that consumes
    * bytes. A response that keeps making progress is not bounded as a total duration, and idle gaps
    * between stream events start no timer because no write is pending. On expiry the connection
    * channel is closed immediately without writing an error response, and the effect fails with
    * `HttpError.TimeoutError`; the outer request loop then ends and runs cleanup.
    */
  def writeResponseWithBuffer(
    channel: WritableByteChannel,
    response: Response[Body],
    buffer: ByteBuffer,
    writeTimeout: Duration
  )(using runtime: EruRuntime): Eru[HttpError, Unit] =
    writeResponseWithBufferImpl(channel, response, buffer, writeTimeout, includeBody = true)

  /** Write only the status line and headers of an HTTP response under a per-write stalled-progress
    * deadline.
    *
    * Used for responses to HEAD requests (RFC 9110 Section 9.3.2): the same header bytes and
    * per-write deadline as `writeResponseWithBuffer`, with no body serialization, so a streaming
    * body is not pulled and a trailer producer is not evaluated. The body field of `response` is
    * not inspected by this method.
    */
  def writeResponseHeadersWithBuffer(
    channel: WritableByteChannel,
    response: Response[Body],
    buffer: ByteBuffer,
    writeTimeout: Duration
  )(using runtime: EruRuntime): Eru[HttpError, Unit] =
    writeResponseWithBufferImpl(channel, response, buffer, writeTimeout, includeBody = false)

  private def writeResponseWithBufferImpl(
    channel: WritableByteChannel,
    response: Response[Body],
    buffer: ByteBuffer,
    writeTimeout: Duration,
    includeBody: Boolean
  )(using runtime: EruRuntime): Eru[HttpError, Unit] = {
    val timeout = writeTimeout match {
      case f: FiniteDuration => f
      case other => FiniteDuration(other.toNanos, NANOSECONDS)
    }
    val deadline = Some(WriteDeadline(timeout, runtime))
    Eru.effect {
      fillResponseHeaders(response, buffer)
    }.mapError(e => HttpError.NetworkError(s"Error writing response: ${e.getMessage}", Some(e))).flatMap { _ =>
      writeBuffer(channel, buffer, deadline, "Error writing response")
        .flatMap(_ => if includeBody then writeBody(channel, response.body, deadline) else Eru.unit)
    }
  }

  private final case class WriteDeadline(timeout: FiniteDuration, runtime: EruRuntime)

  private def fillResponseHeaders(response: Response[Body], buffer: ByteBuffer): Unit = {
    buffer.clear()

    writeString(buffer, formatVersion(response.version))
    buffer.put(' '.toByte)
    writeInt(buffer, response.status.value)
    buffer.put(' '.toByte)
    writeString(buffer, response.status.reasonPhrase)
    buffer.put('\r'.toByte)
    buffer.put('\n'.toByte)

    response.headers.foreach { (name, value) =>
      writeString(buffer, name)
      buffer.put(':'.toByte)
      buffer.put(' '.toByte)
      writeString(buffer, value)
      buffer.put('\r'.toByte)
      buffer.put('\n'.toByte): Unit
    }

    buffer.put('\r'.toByte)
    buffer.put('\n'.toByte)

    buffer.flip(): Unit
  }

  /** Close the channel immediately on a write deadline expiry. For TLS the raw socket is closed
    * without attempting a close_notify write, which could itself block on the stalled socket.
    */
  private def forceClose(channel: WritableByteChannel): Unit = {
    try {
      channel match {
        case ssl: SSLSocketChannel => ssl.forceClose()
        case other => other.close()
      }
    } catch {
      case _: Exception => ()
    }
  }

  /** Write all bytes from `buffer` under the optional per-write deadline. Each successful write
    * call that consumes bytes resets the deadline for the next attempt.
    */
  private def writeBuffer(
    channel: WritableByteChannel,
    buffer: ByteBuffer,
    deadline: Option[WriteDeadline],
    context: String
  ): Eru[HttpError, Unit] =
    deadline match {
      case None =>
        Eru.effect {
          writeAll(channel, buffer)
        }.mapError(e => HttpError.NetworkError(s"$context: ${e.getMessage}", Some(e)))
      case Some(WriteDeadline(timeout, runtime)) =>
        val jTimeout = java.time.Duration.ofNanos(timeout.toNanos)
        def loop(): Eru[HttpError, Unit] =
          if !buffer.hasRemaining then Eru.unit
          else {
            val writeOnce: Eru[Throwable, Int] = Eru.effect { channel.write(buffer) }
            runtime.timeout(jTimeout)(writeOnce).attempt.flatMap {
              case Result.Success(written) =>
                if written > 0 then loop()
                else Eru.effect { Thread.`yield`() }.attempt.flatMap(_ => loop())
              case Result.Failure(_: java.util.concurrent.TimeoutException) =>
                forceClose(channel)
                Eru.fail(HttpError.TimeoutError(s"$context: response write timed out after $timeout"))
              case Result.Failure(error) =>
                Eru.fail(HttpError.NetworkError(s"$context: ${error.getMessage}", Some(error)))
            }
          }
        loop()
    }

  /** Write a string to a ByteBuffer.
    *
    * Bytes up to U+00FF are written as single bytes (ASCII text, and the Latin-1 range that RFC
    * 9110 calls obs-text when it appears in header values). Characters above U+00FF are encoded as
    * UTF-8, so both writer paths produce identical bytes for any input.
    */
  private def writeString(buffer: ByteBuffer, s: String): Unit = {
    var i = 0
    while i < s.length do {
      val c = s.charAt(i)
      if c < 0x100 then {
        buffer.put(c.toByte)
        i += 1
      } else {
        val codePoint = s.codePointAt(i)
        buffer.put(new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8))
        i += Character.charCount(codePoint)
      }
    }
  }

  /** Write an integer to ByteBuffer as ASCII digits.
    */
  private def writeInt(buffer: ByteBuffer, n: Int): Unit = {
    val s = n.toString
    writeString(buffer, s)
  }

  /** Build request target from URI
    *
    * Emits origin-form only: `absolute-path [ "?" query ]` per RFC 9112 Section 3.2.1. An empty
    * path is written as `/`; the query is written as stored. Absolute-form (RFC 9112 Section 3.2.2)
    * is not emitted because the client uses a direct connection with a separate `Host` header and
    * has no forward-proxy mode.
    */
  private def buildRequestTarget(uri: Uri): String = {
    val path = if uri.path.isEmpty then "/" else uri.path
    uri.query match {
      case Some(query) => s"$path?$query"
      case None => path
    }
  }

  /** Format HTTP version for wire protocol
    */
  private def formatVersion(version: HttpVersion): String = version match {
    case HttpVersion.HTTP_1_0 => "HTTP/1.0"
    case HttpVersion.HTTP_1_1 => "HTTP/1.1"
    case HttpVersion.HTTP_2_0 => "HTTP/2.0"
    case HttpVersion.HTTP_3_0 => "HTTP/3.0"
  }

  /** Build headers string
    *
    * RFC 9112 Section 5: header-field = field-name ":" OWS field-value OWS
    */
  private def buildHeaders(headers: Headers): String = {
    val builder = new StringBuilder
    headers.foreach { (name, value) =>
      builder.append(name)
      builder.append(COLON)
      builder.append(value)
      builder.append(CRLF)
    }
    builder.toString
  }

  /** Write message body to channel
    *
    * Text and binary bodies are written zero-copy via their underlying byte array.
    */
  private def writeBody(
    channel: WritableByteChannel,
    body: Body,
    deadline: Option[WriteDeadline]
  ): Eru[HttpError, Unit] = {
    body match {
      case Body.Empty =>
        Eru.unit

      case t: Body.Text =>
        writeBuffer(channel, ByteBuffer.wrap(t.bytes.unsafeArray), deadline, "Error writing text body")

      case Body.Binary(bytes, _) =>
        writeBuffer(channel, ByteBuffer.wrap(bytes.unsafeArray), deadline, "Error writing binary body")

      case Body.Stream(chunks, contentLength, _) =>
        contentLength match {
          case Some(length) =>
            writeStreamWithLength(channel, chunks, length, deadline)
          case None =>
            writeChunkedStream(channel, chunks, deadline = deadline)
        }

      case Body.StreamWithTrailers(chunks, contentLength, _, trailers) =>
        contentLength match {
          case Some(_) =>
            Eru.fail(
              HttpError.InvalidResponse(
                InvalidResponse(
                  "Response trailers require chunked transfer coding",
                  "RFC 9112 Section 7.1.2"
                )
              )
            )
          case None =>
            writeChunkedStream(channel, chunks, Some(trailers), deadline)
        }
    }
  }

  /** Write streaming body with chunked transfer encoding.
    *
    * Uses HTTP/1.1 chunked encoding: each chunk is prefixed with its size in hex, followed by CRLF,
    * then the chunk data, then CRLF. Final chunk is "0\r\n\r\n", or when trailers are present,
    * "0\r\n" followed by the validated trailer field lines and a terminating CRLF (RFC 9112 Section
    * 7.1.2). Trailer fields are produced and validated before the final zero chunk is written, so a
    * failed producer or invalid/oversized trailer section leaves no partial trailer bytes.
    */
  private def writeChunkedStream(
    channel: WritableByteChannel,
    chunks: Eru[Nothing, ChunkStream],
    trailers: Option[Eru[HttpError, List[(String, String)]]] = None,
    deadline: Option[WriteDeadline]
  ): Eru[HttpError, Unit] = {
    chunks.flatMap { stream =>
      def writeChunks(s: ChunkStream): Eru[HttpError, Unit] = {
        s.pull.flatMap {
          case Some((chunk, nextStream)) if chunk.nonEmpty =>
            val chunkSize = Integer.toHexString(chunk.size)
            for {
              _ <- writeBuffer(
                channel,
                ByteBuffer.wrap((chunkSize + CRLF).getBytes(StandardCharsets.UTF_8)),
                deadline,
                "Error writing chunk"
              )
              _ <- writeBuffer(channel, ByteBuffer.wrap(chunk.bytes.unsafeArray), deadline, "Error writing chunk")
              _ <- writeBuffer(
                channel,
                ByteBuffer.wrap(CRLF.getBytes(StandardCharsets.UTF_8)),
                deadline,
                "Error writing chunk"
              )
              _ <- writeChunks(nextStream)
            } yield ()

          case Some((_, nextStream)) =>
            writeChunks(nextStream)

          case None =>
            trailers match {
              case None =>
                writeBuffer(
                  channel,
                  ByteBuffer.wrap(s"0$CRLF$CRLF".getBytes(StandardCharsets.UTF_8)),
                  deadline,
                  "Error writing final chunk"
                )
              case Some(trailerEffect) =>
                writeTrailerSection(channel, trailerEffect, deadline)
            }
        }
      }
      writeChunks(stream)
    }
  }

  /** Evaluate, validate, and write the chunked trailer section after a clean chunk-stream end. */
  private def writeTrailerSection(
    channel: WritableByteChannel,
    trailerEffect: Eru[HttpError, List[(String, String)]],
    deadline: Option[WriteDeadline]
  ): Eru[HttpError, Unit] =
    trailerEffect.attempt.flatMap {
      case Result.Failure(error) => Eru.fail(error)
      case Result.Success(fields) =>
        Trailers.validate(fields, TrailerLimits.default) match {
          case Left(violation) =>
            Eru.fail(HttpError.InvalidResponse(InvalidResponse(violation.reason, violation.rfc)))
          case Right(valid) =>
            val builder = new StringBuilder
            builder.append("0").append(CRLF)
            valid.foreach { case (name, value) =>
              builder.append(name).append(COLON).append(value).append(CRLF)
            }
            builder.append(CRLF)
            val text = builder.toString
            val buffer = ByteBuffer.allocate(text.length * 3 + 16)
            writeString(buffer, text)
            buffer.flip()
            writeBuffer(channel, buffer, deadline, "Error writing trailer section")
        }
    }

  /** Write streaming body with fixed content length.
    *
    * Pulls chunks and writes them directly until the specified length is reached. Full chunks are
    * written zero-copy via their underlying byte array; only a final truncated chunk allocates a
    * fresh array.
    */
  private def writeStreamWithLength(
    channel: WritableByteChannel,
    chunks: Eru[Nothing, ChunkStream],
    length: Long,
    deadline: Option[WriteDeadline]
  ): Eru[HttpError, Unit] = {
    chunks.flatMap { stream =>
      def writeChunks(s: ChunkStream, bytesWritten: Long): Eru[HttpError, Unit] = {
        if bytesWritten >= length then Eru.unit
        else {
          s.pull.flatMap {
            case Some((chunk, nextStream)) if chunk.nonEmpty =>
              val remaining = length - bytesWritten
              val toWrite = math.min(chunk.size.toLong, remaining).toInt
              val data =
                if toWrite == chunk.size then chunk.bytes.unsafeArray
                else chunk.bytes.unsafeArray.take(toWrite)
              writeBuffer(channel, ByteBuffer.wrap(data), deadline, "Error writing chunk")
                .flatMap(_ => writeChunks(nextStream, bytesWritten + toWrite))

            case Some((_, nextStream)) =>
              writeChunks(nextStream, bytesWritten)

            case None =>
              if bytesWritten < length then
                Eru.fail(HttpError.NetworkError(s"Stream exhausted after $bytesWritten bytes, expected $length", None))
              else Eru.unit
          }
        }
      }
      writeChunks(stream, 0L)
    }
  }

  /** Write all bytes from buffer to channel (handles partial writes)
    *
    * In blocking mode, channel.write() may still write fewer bytes than requested. This method
    * ensures all bytes are written; a zero-byte write (which should not happen in blocking mode) is
    * handled defensively by yielding the thread.
    */
  private def writeAll(channel: WritableByteChannel, buffer: ByteBuffer): Unit = {
    while buffer.hasRemaining do {
      val written = channel.write(buffer)
      if written == 0 then {
        Thread.`yield`()
      }
    }
  }
}
