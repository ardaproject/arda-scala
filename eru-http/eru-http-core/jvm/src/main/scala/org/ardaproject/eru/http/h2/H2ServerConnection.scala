package org.ardaproject.eru.http.h2

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}
import scala.concurrent.duration.*

import org.ardaproject.eru.*
import org.ardaproject.eru.http.{
  Body,
  Bytes,
  ChunkStream,
  HttpError,
  InboundTrailers,
  SSLSocketChannel,
  TrailerLimits,
  Trailers
}

import H2ServerConnection.*

/** HTTP/2 server connection handler.
  *
  * Manages a single HTTP/2 connection from the server side including:
  *   - Connection preface exchange (receive client preface, send server SETTINGS)
  *   - Frame reading/writing
  *   - Request reception and response sending
  *   - HPACK encoding/decoding
  *   - Flow control
  *
  * Uses Eru's effect-based Ref for all state management, ensuring thread-safe and fiber-safe
  * concurrent access without mutable variables.
  *
  * @param channel
  *   the underlying channel (raw or TLS-wrapped)
  * @param connection
  *   the H2Connection state manager
  * @param maxRequestSize
  *   maximum accumulated request-body size in bytes; a stream crossing this limit is reset with
  *   `ENHANCE_YOUR_CALM`
  * @see
  *   [[https://www.rfc-editor.org/rfc/rfc9113#section-3.4 RFC 9113 Section 3.4]]
  */
final class H2ServerConnection private (
  channel: WritableByteChannel & ReadableByteChannel,
  val connection: H2Connection,
  private val runtime: EruRuntime,
  private val maxRequestSize: Long,
  private val writeLock: Semaphore,
  private val responseWriteTimeout: Option[FiniteDuration],
  private val inboundBodiesRef: Ref[Map[Int, H2ServerConnection.InboundBody]]
) {

  /** Read buffer for incoming frames (large enough for max frame + header). */
  private val readBuffer = ByteBuffer.allocate(H2Frame.DefaultMaxFrameSize + H2Frame.HeaderSize)

  private val resetBudget = new RingBudget(H2ServerConnection.ResetBudget, H2ServerConnection.ResetWindowNanos)
  private val settingsBudget = new RingBudget(H2ServerConnection.SettingsBudget, H2ServerConnection.SettingsWindowNanos)
  private val pingBudget = new RingBudget(H2ServerConnection.PingBudget, H2ServerConnection.PingWindowNanos)

  private[h2] def inboundBodyCount: Eru[Nothing, Int] = inboundBodiesRef.get.map(_.size)

  /** Per-frame-type rolling-window rate budget used as an anti-flood guard.
    *
    * Several HTTP/2 frame types are cheap for the sender but cause the receiver to do real work
    * (allocate state, write an ACK, spawn a handler fiber). Without a rate cap an attacker can
    * flood these frames and exhaust the server's write path or state memory.
    *
    * Each guarded frame type has its own `RingBudget`: a fixed-size ring buffer of recent
    * timestamps. `recordAndCheck` stores the current timestamp and returns true iff all `capacity`
    * slots in the ring fit within the configured time window — i.e. the peer exceeded N-per-window.
    * On trip, the caller sends GOAWAY(ENHANCE_YOUR_CALM) and fails.
    *
    * Only peer-initiated frames count. Our own frames (e.g. sending RST_STREAM to reject a bad
    * client frame) must not trip our own budget. All observations happen on the single frame-read
    * fiber, so plain arrays plus vars are safe — no atomics needed.
    */
  private final class RingBudget(capacity: Int, windowNanos: Long) {
    private val timestamps = new Array[Long](capacity)
    private var nextIdx = 0
    private var filled = false

    /** Record an event at System.nanoTime() and return true iff the budget is now exhausted (all
      * `capacity` slots hold timestamps within the last `windowNanos`).
      */
    def recordAndCheck(): Boolean = {
      val now = System.nanoTime()
      timestamps(nextIdx) = now
      nextIdx = (nextIdx + 1) % capacity
      if nextIdx == 0 then filled = true

      if !filled then false
      else {
        val oldest = timestamps(nextIdx)
        (now - oldest) < windowNanos
      }
    }
  }

  /** Apply a peer SETTINGS update and ACK, guarded by `settingsBudget` (CVE-2019-9515).
    *
    * Called from every post-preface SETTINGS-frame code path. Only non-ACK SETTINGS count toward
    * the budget — ACK frames are our peer acknowledging OUR SETTINGS updates and cannot be
    * flood-driven (we only send SETTINGS at preface, once).
    */
  private def guardAndApplyPeerSettings(entries: List[SettingsEntry]): Eru[H2Error, Unit] =
    if settingsBudget.recordAndCheck() then
      sendGoawayAndFail(
        H2ErrorCode.EnhanceYourCalm,
        s"HTTP/2 SETTINGS flood budget exceeded: more than ${H2ServerConnection.SettingsBudget} " +
          s"peer SETTINGS frames within ${H2ServerConnection.SettingsWindowNanos / 1_000_000}ms " +
          "(CVE-2019-9515 mitigation)"
      ).map(_ => ())
    else
      connection
        .applyPeerSettings(entries)
        .flatMap(_ => sendSettingsAck())
        .recoverWith { case e: H2Error.FlowControlViolation =>
          sendGoawayAndFail(
            H2ErrorCode.FlowControlError,
            s"Connection flow control window overflow after SETTINGS: ${e.message}"
          )
        }

  /** Reply to a peer keepalive PING with a PONG, guarded by `pingBudget` (CVE-2019-9512).
    *
    * Only non-ACK PINGs count toward the budget — an ACK from peer is them responding to our own
    * PING (we don't send any today, so this is defensive).
    */
  private def guardAndAckPing(pingData: Array[Byte]): Eru[H2Error, Unit] =
    if pingBudget.recordAndCheck() then
      sendGoawayAndFail(
        H2ErrorCode.EnhanceYourCalm,
        s"HTTP/2 PING flood budget exceeded: more than ${H2ServerConnection.PingBudget} " +
          s"peer PINGs within ${H2ServerConnection.PingWindowNanos / 1_000_000}ms " +
          "(CVE-2019-9512 mitigation)"
      ).map(_ => ())
    else writeFrame(H2FrameCodec.pingFrame(pingData, ack = true)).map(_ => ())

  /** Receive the client connection preface.
    *
    * Per RFC 9113 Section 3.4, server must receive:
    *   1. Connection preface magic string (24 bytes)
    *   2. SETTINGS frame from client
    *
    * @return
    *   Eru effect that succeeds if preface was received and validated
    */
  def receiveConnectionPreface(): Eru[H2Error, Unit] = {
    Eru.effect {
      val prefaceBuffer = ByteBuffer.allocate(H2Frame.ConnectionPreface.length)
      while prefaceBuffer.hasRemaining do {
        val bytesRead = channel.read(prefaceBuffer)
        if bytesRead < 0 then {
          throw new java.io.EOFException("Connection closed while reading preface")
        }
      }
      prefaceBuffer.flip()

      val received = new Array[Byte](H2Frame.ConnectionPreface.length)
      prefaceBuffer.get(received)
      if !java.util.Arrays.equals(received, H2Frame.ConnectionPreface) then {
        throw new IllegalStateException("Invalid HTTP/2 connection preface magic")
      }
    }.mapError(e => H2Error.InvalidPreface(s"Failed to receive connection preface: ${e.getMessage}")).flatMap { _ =>
      applyClientPrefaceSettings()
    }
  }

  /** Receive a connection preface whose 24 magic bytes were already validated by the caller (the
    * plaintext h2c preface detector). Validates the magic again, then reads and applies the client
    * SETTINGS frame exactly like [[receiveConnectionPreface]].
    */
  private[http] def receiveConnectionPreface(preReadPreface: Array[Byte]): Eru[H2Error, Unit] =
    if !java.util.Arrays.equals(preReadPreface, H2Frame.ConnectionPreface) then
      Eru.fail(H2Error.InvalidPreface("Failed to receive connection preface: Invalid HTTP/2 connection preface magic"))
    else applyClientPrefaceSettings()

  /** Apply the first client SETTINGS frame after the connection preface magic and acknowledge it.
    */
  private def applyClientPrefaceSettings(): Eru[H2Error, Unit] =
    readFrame().flatMap {
      case settings: SettingsFrame if !settings.isAck =>
        connection.applyPeerSettings(settings.settings).flatMap { _ =>
          sendSettingsAck()
        }
      case other =>
        Eru.fail(
          H2Error.InvalidPreface(s"Expected SETTINGS frame after preface, got ${other.getClass.getSimpleName}")
        )
    }

  /** Send the server connection preface (SETTINGS frame).
    *
    * Per RFC 9113 Section 3.4, server sends only SETTINGS (no magic).
    *
    * @return
    *   Eru effect that succeeds if SETTINGS was sent
    */
  def sendConnectionPreface(): Eru[H2Error, Unit] = {
    val settingsEntries = connection.localSettings.toEntries()
    val settingsFrame = H2FrameCodec.settingsFrame(settingsEntries)
    writeFrameWithContext(settingsFrame, "Failed to send connection preface")
  }

  /** Send SETTINGS ACK frame. */
  private def sendSettingsAck(): Eru[H2Error, Unit] = {
    writeFrameWithContext(H2FrameCodec.settingsAckFrame(), "Failed to send SETTINGS ACK")
  }

  /** Reject non-GOAWAY writes after a connection-error GOAWAY. Reads the connection error-close Ref
    * without taking the write lock or a body lock.
    */
  private def rejectWriteAfterErrorClose(): Eru[H2Error, Unit] =
    connection.isConnectionErrorClose.flatMap { closed =>
      if closed then
        Eru.fail(H2Error.ConnectionError(H2ErrorCode.ProtocolError, Some("connection closed after error GOAWAY")))
      else Eru.unit
    }

  /** Acquire the connection write lock and check the error-close gate before running the write. The
    * check runs under the lock, so a writer that passed an earlier higher-level check cannot write
    * after acquiring the lock post-GOAWAY. `errorGoaway` exempts only the error GOAWAY frame being
    * sent by the error path.
    */
  private def withWriteLockGated(errorGoaway: Boolean)(effect: => Eru[H2Error, Unit]): Eru[H2Error, Unit] =
    withWriteLock((if errorGoaway then Eru.unit else rejectWriteAfterErrorClose()).flatMap(_ => effect))

  /** Write an encoded frame while holding the connection write lock. Never call this while waiting
    * for flow-control credit, pulling chunks, or sleeping.
    */
  private def writeFrameWithContext(frame: H2ParsedFrame, context: String): Eru[H2Error, Unit] =
    withWriteLockGated(errorGoaway = false)(writeBufferWithDeadline(H2FrameCodec.encode(frame), context))

  /** Write the connection-error GOAWAY frame while holding the connection write lock. Only the
    * error-GOAWAY paths call this; all other writes run through the error-close gate.
    */
  private def writeErrorGoawayFrame(frame: GoAwayFrame, context: String): Eru[H2Error, Unit] =
    withWriteLockGated(errorGoaway = true)(writeBufferWithDeadline(H2FrameCodec.encode(frame), context))

  /** Write all remaining bytes from `buffer`. With a configured response write timeout, each
    * blocking write call is bounded; a write that consumes bytes resets the deadline for the next
    * attempt. On expiry the socket is closed immediately (the write path is stuck, so no GOAWAY is
    * attempted) and the connection is marked going away so other parked writers wake.
    */
  private def writeBufferWithDeadline(buffer: ByteBuffer, context: String): Eru[H2Error, Unit] =
    responseWriteTimeout match {
      case None =>
        Eru.effect {
          while buffer.hasRemaining do channel.write(buffer): Unit
        }.mapError(e => H2Error.NetworkError(s"$context: ${e.getMessage}", Some(e)))
      case Some(timeout) =>
        val jTimeout = java.time.Duration.ofNanos(timeout.toNanos)
        def loop(): Eru[H2Error, Unit] =
          if !buffer.hasRemaining then Eru.unit
          else {
            val writeOnce: Eru[Throwable, Int] = Eru.effect { channel.write(buffer) }
            runtime.timeout(jTimeout)(writeOnce).attempt.flatMap {
              case Result.Success(written) =>
                if written > 0 then loop()
                else Eru.effect { Thread.`yield`() }.attempt.flatMap(_ => loop())
              case Result.Failure(_: java.util.concurrent.TimeoutException) =>
                abortConnectionOnWriteTimeout(context, timeout)
              case Result.Failure(error) =>
                Eru.fail(H2Error.NetworkError(s"$context: ${error.getMessage}", Some(error)))
            }
          }
        loop()
    }

  private def writeTimeoutError(context: String, timeout: FiniteDuration): H2Error =
    H2Error.NetworkError(
      s"$context: response write timed out after $timeout",
      Some(new java.util.concurrent.TimeoutException(s"response write timed out after $timeout"))
    )

  /** Close the underlying channel immediately. TLS bypasses close_notify, which could block on the
    * same stalled socket.
    */
  private def forceCloseChannel(): Unit = {
    try {
      channel match {
        case ssl: SSLSocketChannel => ssl.forceClose()
        case other => other.close()
      }
    } catch {
      case _: Exception => ()
    }
  }

  private def abortConnectionOnWriteTimeout(context: String, timeout: FiniteDuration): Eru[H2Error, Nothing] =
    connection.initiateGoaway().attempt.flatMap { _ =>
      Eru.effect { forceCloseChannel() }.attempt.flatMap { _ =>
        Eru.fail(writeTimeoutError(context, timeout))
      }
    }

  /** Best-effort GOAWAY(NoError) with a short bound when no write lock is held by this fiber, then
    * close the channel unconditionally. Never waits for the write lock or a stuck peer.
    */
  private def bestEffortGoawayAndClose(timeout: FiniteDuration): Eru[Nothing, Unit] = {
    val capNanos = 200L * 1_000_000L
    val budget = java.time.Duration.ofNanos(math.max(1L, math.min(timeout.toNanos, capNanos)))
    connection.initiateGoaway().attempt.flatMap { lastStream =>
      writeLock.tryAcquire.eru.flatMap { acquired =>
        if !acquired then {
          Eru.effect { forceCloseChannel() }.attempt.map(_ => ())
        } else {
          val writeGoaway: Eru[Nothing, Unit] = lastStream match {
            case Result.Success(lastStreamId) =>
              val encoded = H2FrameCodec.encode(
                H2FrameCodec.goAwayFrame(lastStreamId, H2ErrorCode.NoError, Array.emptyByteArray)
              )
              runtime
                .timeout(budget)(Eru.effect { while encoded.hasRemaining do channel.write(encoded): Unit })
                .attempt
                .map(_ => ())
            case Result.Failure(_) => Eru.unit
          }
          writeGoaway
            .ensure(writeLock.release.eru)
            .attempt
            .flatMap(_ => Eru.effect { forceCloseChannel() }.attempt.map(_ => ()))
        }
      }
    }
  }

  /** Acquire the connection write lock, run the write effect in a child fiber whose finalizer
    * releases the permit when that child completes, and await its exit. The finalizer drains at
    * child-fiber completion, so interruption and defects release the permit without accumulating
    * one deferred finalizer per frame on the writer fiber.
    */
  private def withWriteLock[A](effect: => Eru[H2Error, A]): Eru[H2Error, A] =
    writeLock.acquire.eru.flatMap { _ =>
      runtime.fork(effect.ensure(writeLock.release.eru)).flatMap { child =>
        child.await.flatMap {
          case Exit.Success(value) => Eru.succeed(value)
          case Exit.Failure(error) => Eru.fail(error)
          case Exit.Die(throwable) => Eru.defect(throwable)
          case Exit.Interrupt(_, cause) =>
            Eru.interruptibleBlocking {
              throw new InterruptedException(cause.toString)
            }
        }
      }
    }

  /** Run a response-writing operation on `streamId`. On success, complete the stream: when the
    * request side has not ended, send one RST_STREAM(NO_ERROR), reset and remove the stream,
    * discard any buffered request bytes with connection-level credit return, and fail/close the
    * request body stream. On failure or interruption, remove the stream and close any inbound
    * request body with connection-level credit return and `ensure` coverage.
    */
  private def withStreamCompletion[A](streamId: Int)(effect: => Eru[H2Error, A]): Eru[H2Error, A] = {
    val fallbackError = H2Error.StreamError(streamId, H2ErrorCode.Cancel, Some("response terminated"))
    val cleanup: Eru[Nothing, Unit] =
      connection
        .removeStream(streamId)
        .flatMap(_ => removeInboundBodyFailure(streamId, fallbackError, releaseConnectionCredit = true))
        .attempt
        .map(_ => ())
    effect.attempt.flatMap {
      case Result.Success(value) =>
        finishCompletedResponse(streamId).flatMap(_ => Eru.succeed(value))
      case Result.Failure(error) =>
        connection
          .removeStream(streamId)
          .flatMap(_ => removeInboundBodyFailure(streamId, error, releaseConnectionCredit = true))
          .flatMap(_ => Eru.fail(error))
    }.ensure(cleanup)
  }

  /** Read a single frame from the connection.
    *
    * @return
    *   Eru effect with the parsed frame
    */
  def readFrame(): Eru[H2Error, H2ParsedFrame] = {
    connection.peerSettings.flatMap { peerSettings =>
      readFrameBytes(peerSettings.maxFrameSize).flatMap { buffer =>
        H2FrameCodec.parseFrame(buffer, peerSettings.maxFrameSize)
      }
    }.recoverWith {
      case err @ H2Error.ProtocolViolation(_, errorCode) =>
        sendGoaway(errorCode).flatMap(_ => Eru.fail(err))
      case err =>
        Eru.fail(err)
    }
  }

  /** Send GOAWAY frame without failing (for error recovery).
    *
    * After sending GOAWAY, tries to gracefully shutdown the output stream to ensure the client
    * receives the frame before the connection closes.
    */
  private def sendGoaway(errorCode: H2ErrorCode): Eru[H2Error, Unit] = {
    val initiate =
      if errorCode == H2ErrorCode.NoError then connection.initiateGoaway()
      else connection.initiateErrorGoaway()
    initiate.flatMap { lastStreamId =>
      val goawayFrame = H2FrameCodec.goAwayFrame(lastStreamId, errorCode, Array.emptyByteArray)
      val writeGoaway =
        if errorCode == H2ErrorCode.NoError then writeFrameWithContext(goawayFrame, "Failed to send GOAWAY")
        else writeErrorGoawayFrame(goawayFrame, "Failed to send GOAWAY")
      writeGoaway.flatMap { _ =>
        Eru.effect {
          channel match {
            case socketChannel: java.nio.channels.SocketChannel =>
              try {
                socketChannel.socket().shutdownOutput()
              } catch {
                case _: Exception => ()
              }
            case _ => ()
          }
        }.mapError(e => H2Error.NetworkError(s"Failed to send GOAWAY: ${e.getMessage}", Some(e)))
      }
        .flatMap(_ => runtime.sleep(java.time.Duration.ofMillis(50)))
        .recoverWith(_ => Eru.unit)
    }
  }

  /** Read frame bytes from the channel.
    *
    * @return
    *   Eru effect with a ByteBuffer containing the complete frame
    */
  private def readFrameBytes(maxFrameSize: Int): Eru[H2Error, ByteBuffer] = {
    Eru.effect {
      readBuffer.clear()
      readBuffer.limit(H2Frame.HeaderSize)
      readExactly(H2Frame.HeaderSize)

      val length = ((readBuffer.get(0) & 0xff) << 16) |
        ((readBuffer.get(1) & 0xff) << 8) |
        (readBuffer.get(2) & 0xff)
      val frameType = readBuffer.get(3) & 0xff
      (length, frameType)
    }.mapError { e =>
      H2Error.NetworkError(s"Failed to read frame: ${e.getMessage}", Some(e))
    }.flatMap { case (length, frameType) =>
      if length > maxFrameSize then {
        Eru.effect { drainOversizedFrame(length) }.mapError { e =>
          H2Error.NetworkError(s"Failed to drain oversized frame: ${e.getMessage}", Some(e))
        }.flatMap { _ =>
          Eru.fail(
            H2Error.ProtocolViolation(
              s"Frame size $length exceeds maximum $maxFrameSize (frame type: $frameType)",
              H2ErrorCode.FrameSizeError
            )
          )
        }
      } else {
        Eru.effect {
          if length > 0 then {
            readBuffer.limit(H2Frame.HeaderSize + length)
            readExactly(H2Frame.HeaderSize + length)
          }
          readBuffer.flip()
          readBuffer
        }.mapError { e =>
          H2Error.NetworkError(s"Failed to read frame: ${e.getMessage}", Some(e))
        }
      }
    }
  }

  /** Drain an oversized frame's payload from the channel. */
  private def drainOversizedFrame(length: Int): Unit = {
    val drainBuffer = ByteBuffer.allocate(math.min(length, 8192))
    var remaining = length
    var eof = false
    while remaining > 0 && !eof do {
      drainBuffer.clear()
      drainBuffer.limit(math.min(remaining, drainBuffer.capacity))
      val bytesRead = channel.read(drainBuffer)
      if bytesRead < 0 then {
        eof = true
      } else {
        remaining -= bytesRead
      }
    }
  }

  /** Read exactly n bytes from the channel. */
  private def readExactly(n: Int): Unit = {
    while readBuffer.position < n do {
      val bytesRead = channel.read(readBuffer)
      if bytesRead < 0 then {
        throw new java.io.EOFException("Connection closed while reading frame")
      }
    }
  }

  /** Write a frame to the connection.
    *
    * @param frame
    *   the frame to write
    * @return
    *   Eru effect that succeeds if the frame was written
    */
  def writeFrame(frame: H2ParsedFrame): Eru[H2Error, Unit] =
    writeFrameWithContext(frame, "Failed to write frame")

  /** Write a frame sequence while holding the connection write lock for the whole block so another
    * fiber cannot interleave frames between HEADERS and its CONTINUATION frames (RFC 9113 Section
    * 6.10).
    */
  private def writeFrames(frames: List[H2ParsedFrame]): Eru[H2Error, Unit] =
    withWriteLockGated(errorGoaway = false)(
      Eru
        .foreach(frames)(frame => writeBufferWithDeadline(H2FrameCodec.encode(frame), "Failed to write frames"))
        .map(_ => ())
    )

  /** Create per-stream inbound body state backed by a bounded Eru queue, a per-stream mutation
    * semaphore, and a Ref of progress. Queue capacity accommodates the largest number of non-empty
    * DATA frames that can fit inside the connection receive window (worst case one byte per frame)
    * plus room for terminal markers.
    */
  private def createInboundBody(streamId: Int, declaredContentLength: Option[Long]): Eru[Nothing, InboundBody] = {
    val windowCapacity = connection.localSettings.initialWindowSize.toLong
    val capacity = math.max(4L, math.min(windowCapacity + 4L, Int.MaxValue.toLong)).toInt
    for {
      events <- Queue.bounded[InboundEvent](capacity)(using runtime)
      lock <- Semaphore.make(1)(using runtime)
      progress <- Ref.make(InboundProgress())
      trailers <- InboundTrailers.pending
    } yield new InboundBody(streamId, declaredContentLength, events, lock, progress, trailers)
  }

  /** Serialize per-stream request-body mutations on the stream body semaphore. A child fiber
    * carries the release finalizer so it drains when that child completes.
    */
  private def withBodyLock[A](body: InboundBody)(effect: => Eru[H2Error, A]): Eru[H2Error, A] =
    body.lock.acquire.eru.flatMap { _ =>
      runtime.fork(effect.ensure(body.lock.release.eru)).flatMap { child =>
        child.await.flatMap {
          case Exit.Success(value) => Eru.succeed(value)
          case Exit.Failure(error) => Eru.fail(error)
          case Exit.Die(throwable) => Eru.defect(throwable)
          case Exit.Interrupt(_, cause) =>
            Eru.interruptibleBlocking {
              throw new InterruptedException(cause.toString)
            }
        }
      }
    }

  /** Map an internal HTTP/2 body error to the shared [[HttpError]] surface of `ChunkStream`. */
  private def inboundBodyError(error: H2Error): HttpError = error match {
    case H2Error.BodyTooLarge(_, size, limit) =>
      val maxSize = if limit > Int.MaxValue.toLong then Int.MaxValue else limit.toInt
      HttpError.PayloadTooLarge(size, maxSize)
    case H2Error.StreamError(streamId, code, msg) =>
      HttpError.ProtocolError(s"HTTP/2 stream $streamId error ($code): ${msg.getOrElse("")}", "RFC 9113")
    case H2Error.ConnectionError(code, msg) =>
      HttpError.ProtocolError(s"HTTP/2 connection error ($code): ${msg.getOrElse("")}", "RFC 9113")
    case H2Error.FlowControlViolation(streamId, msg) =>
      HttpError.ProtocolError(s"HTTP/2 flow control violation on stream $streamId: $msg", "RFC 9113 Section 5.2")
    case H2Error.StreamStateViolation(streamId, msg) =>
      HttpError.ProtocolError(s"HTTP/2 stream $streamId state error: $msg", "RFC 9113 Section 5.1")
    case H2Error.ProtocolViolation(msg, _) =>
      HttpError.ProtocolError(s"HTTP/2 protocol violation: $msg", "RFC 9113")
    case H2Error.InvalidFrame(msg, rfc) =>
      HttpError.ProtocolError(s"HTTP/2 invalid frame: $msg", rfc)
    case H2Error.InvalidPreface(msg) =>
      HttpError.ProtocolError(s"HTTP/2 invalid preface: $msg", "RFC 9113 Section 3.4")
    case H2Error.CompressionError(msg) =>
      HttpError.ProtocolError(s"HTTP/2 compression error: $msg", "RFC 7541")
    case H2Error.SettingsError(msg) =>
      HttpError.ProtocolError(s"HTTP/2 settings error: $msg", "RFC 9113 Section 6.5")
    case H2Error.NetworkError(msg, cause) =>
      HttpError.NetworkError(s"HTTP/2 network error: $msg", cause)
  }

  /** Return connection-level receive-window credit for bytes the handler consumed or that were
    * discarded when a stream was abandoned. Never sends a stream-level WINDOW_UPDATE.
    */
  private def releaseConnectionReceiveCredit(bytes: Int): Eru[H2Error, Unit] =
    if bytes <= 0 then Eru.unit
    else
      writeFrame(H2FrameCodec.windowUpdateFrame(0, bytes)).flatMap { _ =>
        connection.replenishConnectionReceiveWindow(bytes).map(_ => ())
      }

  /** Return credit for one chunk taken by the handler. Connection credit is always returned; stream
    * credit is returned only while the request side is still open and the stream is alive. The
    * per-stream lock serializes the stream WINDOW_UPDATE with stream reset/removal so a closed
    * stream never receives a stream-level WINDOW_UPDATE.
    */
  private def releaseConsumedChunk(body: InboundBody, bytes: Int): Eru[H2Error, Unit] =
    if bytes <= 0 then Eru.unit
    else
      releaseConnectionReceiveCredit(bytes).flatMap { _ =>
        withBodyLock(body) {
          for {
            st <- body.progress.get
            _ <-
              if st.closed || st.failure.isDefined || st.requestEnded || st.completed then Eru.unit
              else
                connection.getStream(body.streamId).flatMap {
                  case Some(stream) =>
                    stream.state.flatMap { state =>
                      if state == H2StreamState.Closed then Eru.unit
                      else
                        writeFrame(H2FrameCodec.windowUpdateFrame(body.streamId, bytes)).flatMap { _ =>
                          stream.replenishReceiveWindow(bytes).map(_ => ())
                        }
                    }
                  case None => Eru.unit
                }
          } yield ()
        }
      }

  /** Pull the next inbound request body chunk. Terminal failures are cached on the body state and
    * returned on every later pull. A chunk that raced with a stream failure/cleanup is discarded
    * with connection credit returned, then the cached failure is returned.
    */
  private def pullInboundChunk(body: InboundBody): Eru[H2Error, Option[Array[Byte]]] =
    body.progress.get.flatMap { st =>
      if st.completed then Eru.succeed(None)
      else
        st.failure match {
          case Some(error) => Eru.fail(error)
          case None =>
            body.events.take.eru.flatMap {
              case InboundFail(error) =>
                body.progress
                  .update(s => if s.failure.isEmpty then s.copy(failure = Some(error)) else s)
                  .flatMap(_ => Eru.fail(error))
              case InboundEnd =>
                body.progress.modify { st =>
                  val next = st.copy(completed = true, requestEnded = true)
                  (next, st.validatedTrailers.getOrElse(Nil))
                }.flatMap { fields =>
                  body.trailers.complete(InboundTrailers.State.Available(fields)).flatMap { _ =>
                    inboundBodiesRef.update(_ - body.streamId).map(_ => None)
                  }
                }
              case InboundChunk(bytes) =>
                body.progress.get.flatMap { latest =>
                  if latest.closed || latest.failure.isDefined then {
                    val error = latest.failure.getOrElse(
                      H2Error.StreamError(body.streamId, H2ErrorCode.Cancel, Some("stream closed"))
                    )
                    releaseConnectionReceiveCredit(bytes.length).attempt.map(_ => ()).flatMap(_ => Eru.fail(error))
                  } else {
                    releaseConsumedChunk(body, bytes.length).map(_ => Some(bytes))
                  }
                }
            }
        }
    }

  private def nextChunk(body: InboundBody): Eru[Nothing, ChunkStream] =
    pullInboundChunk(body).attempt.flatMap {
      case Result.Success(None) => Eru.succeed(ChunkStream.Empty)
      case Result.Success(Some(bytes)) =>
        Eru.succeed(ChunkStream.fromBytes(Bytes.fromArray(bytes)) ++ ChunkStream.eval(nextChunk(body)))
      case Result.Failure(error) =>
        val httpError = inboundBodyError(error)
        body.trailers.complete(InboundTrailers.State.Failed(httpError)).map(_ => ChunkStream.Fail(httpError))
    }

  /** Mark the inbound body closed/failed while holding `body.lock`. Drains queued chunks and emits
    * one terminal failure event so a blocked pull wakes; returns the byte count drained for
    * connection-level credit return. Idempotent.
    */
  private def closeInboundBodyLocked(body: InboundBody, error: H2Error): Eru[Nothing, Int] =
    body.progress.modify { st =>
      if st.closed then (st, None)
      else if st.completed then (st.copy(closed = true), Some(false))
      else {
        val terminal = st.failure.getOrElse(error)
        val next = st.copy(closed = true, failure = Some(terminal), terminalEnqueued = true)
        (next, Some(true))
      }
    }.flatMap {
      case None => Eru.succeed(0)
      case Some(false) => Eru.succeed(0)
      case Some(true) =>
        def drain(sum: Int): Eru[Nothing, Int] =
          body.events.tryTake.eru.flatMap {
            case Some(InboundChunk(bytes)) => drain(sum + bytes.length)
            case Some(_) => drain(sum)
            case None => Eru.succeed(sum)
          }
        body.progress.get.flatMap { st =>
          val terminal = st.failure.getOrElse(error)
          drain(0).flatMap { drained =>
            body.events.tryPut(InboundFail(terminal)).eru.map(_ => drained)
          }
        }
    }

  /** Close/remove an inbound body on a non-response terminal path and return connection window
    * credit for any buffered chunks. Acquires the body lock so a concurrent pull cannot emit a
    * stream WINDOW_UPDATE after stream reset.
    */
  private def removeInboundBodyFailure(
    streamId: Int,
    error: H2Error,
    releaseConnectionCredit: Boolean
  ): Eru[H2Error, Unit] =
    inboundBodiesRef.get.map(_.get(streamId)).flatMap {
      case None => Eru.unit
      case Some(body) =>
        withBodyLock(body)(closeInboundBodyLocked(body, error)).flatMap { drained =>
          inboundBodiesRef.update(_ - streamId).flatMap { _ =>
            if releaseConnectionCredit && drained > 0 then releaseConnectionReceiveCredit(drained).attempt.map(_ => ())
            else Eru.unit
          }
        }
    }

  /** Send optional RST_STREAM, reset/remove the stream, close any inbound request body with
    * `bodyError`, discard queued bytes with connection-level credit return, and remove body state.
    * Acquires the body lock (when a body exists) for the whole sequence.
    */
  private def sendRstAndCloseStream(
    streamId: Int,
    errorCode: H2ErrorCode,
    bodyError: H2Error,
    sendRst: Boolean,
    releaseConnectionCredit: Boolean
  ): Eru[H2Error, Unit] =
    inboundBodiesRef.get.map(_.get(streamId)).flatMap {
      case Some(body) =>
        withBodyLock(body) {
          for {
            rstResult <-
              if sendRst then writeFrame(H2FrameCodec.rstStreamFrame(streamId, errorCode)).attempt
              else Eru.succeed(Result.Success(()))
            _ <- connection.getStream(streamId).flatMap {
              case Some(stream) => stream.reset().attempt.map(_ => ())
              case None => Eru.unit
            }
            _ <- connection.removeStream(streamId)
            drained <- closeInboundBodyLocked(body, bodyError)
          } yield (rstResult, drained)
        }.flatMap { case (rstResult, drained) =>
          inboundBodiesRef.update(_ - streamId).flatMap { _ =>
            val credit =
              if releaseConnectionCredit && drained > 0 then
                releaseConnectionReceiveCredit(drained).attempt.map(_ => ())
              else Eru.unit
            credit.flatMap { _ =>
              rstResult match {
                case Result.Success(_) => Eru.unit
                case Result.Failure(error) => Eru.fail(error)
              }
            }
          }
        }
      case None =>
        val rstEffect =
          if sendRst then writeFrame(H2FrameCodec.rstStreamFrame(streamId, errorCode)).attempt
          else Eru.succeed(Result.Success(()))
        rstEffect.flatMap { result =>
          resetAndRemoveStream(streamId).flatMap { _ =>
            result match {
              case Result.Success(_) => Eru.unit
              case Result.Failure(error) => Eru.fail(error)
            }
          }
        }
    }

  /** Complete a response that wrote END_STREAM: when the request side is still open
    * (HalfClosedLocal or Open) and the connection is not going away, send exactly one
    * RST_STREAM(NO_ERROR), reset and remove the stream, discard any buffered request data with
    * connection credit return, fail/close the request body stream, and remove body state. If the
    * request side already ended (Closed), send no RST but still discard queued unconsumed bytes
    * with connection credit return.
    */
  private def finishCompletedResponse(streamId: Int): Eru[H2Error, Unit] =
    inboundBodiesRef.get.map(_.get(streamId)).flatMap {
      case Some(body) =>
        withBodyLock(body) {
          for {
            streamOpt <- connection.getStream(streamId)
            stateOpt <- streamOpt match {
              case Some(stream) => stream.state.map(Some(_))
              case None => Eru.succeed(None)
            }
            goingAway <- connection.isGoingAway
            completedResponse = stateOpt
              .exists(state => state == H2StreamState.HalfClosedLocal || state == H2StreamState.Open)
            sendRst = completedResponse && !goingAway
            rstResult <-
              if sendRst then writeFrame(H2FrameCodec.rstStreamFrame(streamId, H2ErrorCode.NoError)).attempt
              else Eru.succeed(Result.Success(()))
            _ <- streamOpt match {
              case Some(stream) => stream.reset().attempt.map(_ => ())
              case None => Eru.unit
            }
            _ <- connection.removeStream(streamId)
            drained <- closeInboundBodyLocked(
              body,
              H2Error.StreamError(streamId, H2ErrorCode.Cancel, Some("response completed before request body ended"))
            )
          } yield (rstResult, drained)
        }.flatMap { case (rstResult, drained) =>
          inboundBodiesRef.update(_ - streamId).flatMap { _ =>
            val credit =
              if drained > 0 then releaseConnectionReceiveCredit(drained).attempt.map(_ => ())
              else Eru.unit
            credit.flatMap { _ =>
              rstResult match {
                case Result.Success(_) => Eru.unit
                case Result.Failure(error) => Eru.fail(error)
              }
            }
          }
        }
      case None =>
        connection
          .getStream(streamId)
          .flatMap {
            case None => Eru.unit
            case Some(stream) =>
              stream.state.flatMap { state =>
                val needsRst = state == H2StreamState.HalfClosedLocal || state == H2StreamState.Open
                if !needsRst then Eru.unit
                else
                  connection.isGoingAway.flatMap { goingAway =>
                    if goingAway then Eru.unit
                    else
                      writeFrame(H2FrameCodec.rstStreamFrame(streamId, H2ErrorCode.NoError)).flatMap { _ =>
                        stream.reset().attempt.map(_ => ())
                      }
                  }
              }
          }
          .flatMap(_ => connection.removeStream(streamId))
    }

  /** Fail all active request body streams, waking blocked pulls with a typed failure and running
    * their cleanup, then clear the body map. Used on connection close/GOAWAY/reset-budget trip.
    */
  private def failAllInboundBodies(error: H2Error, releaseConnectionCredit: Boolean): Eru[Nothing, Unit] =
    inboundBodiesRef.get.flatMap { bodies =>
      inboundBodiesRef.set(Map.empty).flatMap { _ =>
        Eru
          .foreach(bodies.values.toList) { body =>
            withBodyLock(body)(closeInboundBodyLocked(body, error)).flatMap { drained =>
              if releaseConnectionCredit && drained > 0 then
                releaseConnectionReceiveCredit(drained).attempt.map(_ => ())
              else Eru.unit
            }.attempt.map(_ => ())
          }
          .map(_ => ())
      }
    }

  /** Push a terminal event into the inbound queue exactly once. Assumes caller holds body.lock.
    * Validated trailing fields are recorded in the same locked transition that marks the request
    * side ended, so a second trailing HEADERS block can never replace them.
    */
  private def enqueueInboundEndLocked(
    body: InboundBody,
    validatedTrailers: Option[List[(String, String)]] = None
  ): Eru[H2Error, Unit] =
    body.progress.modify { st =>
      if st.closed || st.requestEnded || st.terminalEnqueued then (st, false)
      else
        (
          st.copy(
            requestEnded = true,
            terminalEnqueued = true,
            validatedTrailers = validatedTrailers
          ),
          true
        )
    }.flatMap {
      case false => Eru.unit
      case true =>
        body.events.tryPut(InboundEnd).eru.flatMap { enqueued =>
          if enqueued then Eru.unit
          else Eru.fail(H2Error.FlowControlViolation(body.streamId, "Inbound request body queue full"))
        }
    }

  /** Process a DATA frame for an active inbound request body. The per-stream lock serializes
    * enqueue/credit/end transitions with response cleanup and stream reset.
    */
  private def handleInboundData(body: InboundBody, data: DataFrame): Eru[H2Error, Unit] = {
    val streamId = body.streamId
    val length = data.data.length
    withBodyLock(body) {
      body.progress.get.flatMap { st =>
        if st.closed || st.failure.isDefined then Eru.succeed(DataOutcome.Ignore)
        else if st.requestEnded || st.terminalEnqueued then Eru.succeed(DataOutcome.DataAfterEnd)
        else if length > 0 && st.acceptedBytes + length > maxRequestSize then
          Eru.succeed(DataOutcome.TooLarge(st.acceptedBytes + length))
        else if length == 0 then {
          if data.isEndStream then {
            body.declaredContentLength.filter(_ != st.acceptedBytes) match {
              case Some(expected) =>
                Eru.succeed(DataOutcome.ContentLengthMismatch(expected, st.acceptedBytes))
              case None =>
                connection.getStream(streamId).flatMap {
                  case Some(stream) =>
                    stream.receiveData(true).attempt.flatMap { _ =>
                      enqueueInboundEndLocked(body).map(_ => DataOutcome.EndQueued)
                    }
                  case None => enqueueInboundEndLocked(body).map(_ => DataOutcome.EndQueued)
                }
            }
          } else Eru.succeed(DataOutcome.Ignore)
        } else {
          connection.consumeConnectionReceiveWindow(length).attempt.flatMap {
            case Result.Failure(error) => Eru.fail(error)
            case Result.Success(_) =>
              connection.getStream(streamId).flatMap {
                case None =>
                  connection.replenishConnectionReceiveWindow(length).attempt.flatMap { _ =>
                    Eru.succeed(DataOutcome.StreamClosed)
                  }
                case Some(stream) =>
                  stream.consumeReceiveWindow(length).attempt.flatMap {
                    case Result.Failure(error: H2Error.FlowControlViolation) =>
                      connection.replenishConnectionReceiveWindow(length).attempt.flatMap { _ =>
                        Eru.succeed(DataOutcome.StreamFlowControlViolation(error.message))
                      }
                    case Result.Failure(error) =>
                      connection.replenishConnectionReceiveWindow(length).attempt.flatMap(_ => Eru.fail(error))
                    case Result.Success(_) =>
                      val nextTotal = st.acceptedBytes + length
                      body.events.tryPut(InboundChunk(data.data)).eru.flatMap { enqueued =>
                        if !enqueued then
                          Eru.fail(H2Error.FlowControlViolation(streamId, "Inbound request body queue full"))
                        else if data.isEndStream then {
                          body.declaredContentLength.filter(_ != nextTotal) match {
                            case Some(expected) =>
                              body.progress
                                .update(_.copy(acceptedBytes = nextTotal))
                                .map(_ => DataOutcome.ContentLengthMismatch(expected, nextTotal))
                            case None =>
                              stream.receiveData(true).attempt.flatMap { _ =>
                                body.progress.modify { current =>
                                  val next = current.copy(acceptedBytes = nextTotal)
                                  if current.terminalEnqueued then (next, false)
                                  else (next.copy(requestEnded = true, terminalEnqueued = true), true)
                                }.flatMap { enqueueEnd =>
                                  if enqueueEnd then
                                    body.events.tryPut(InboundEnd).eru.flatMap { ok =>
                                      if ok then Eru.succeed(DataOutcome.EndQueued)
                                      else
                                        Eru.fail(
                                          H2Error.FlowControlViolation(streamId, "Inbound request body queue full")
                                        )
                                    }
                                  else Eru.succeed(DataOutcome.EndQueued)
                                }
                              }
                          }
                        } else {
                          body.progress.update(_.copy(acceptedBytes = nextTotal)).map(_ => DataOutcome.Accepted)
                        }
                      }
                  }
              }
          }
        }
      }
    }.flatMap { accepted =>
      accepted match {
        case DataOutcome.Ignore | DataOutcome.Accepted | DataOutcome.EndQueued => Eru.unit
        case DataOutcome.StreamClosed =>
          sendRstAndCloseStream(
            streamId,
            H2ErrorCode.StreamClosed,
            H2Error.StreamError(streamId, H2ErrorCode.StreamClosed, Some("stream closed")),
            sendRst = true,
            releaseConnectionCredit = true
          ).attempt.map(_ => ())
        case DataOutcome.TooLarge(total) =>
          sendRstAndCloseStream(
            streamId,
            H2ErrorCode.EnhanceYourCalm,
            H2Error.BodyTooLarge(streamId, total, maxRequestSize),
            sendRst = true,
            releaseConnectionCredit = true
          ).attempt.map(_ => ())
        case DataOutcome.ContentLengthMismatch(expected, received) =>
          sendRstAndCloseStream(
            streamId,
            H2ErrorCode.ProtocolError,
            H2Error.StreamError(
              streamId,
              H2ErrorCode.ProtocolError,
              Some(s"Content-Length mismatch: expected $expected, received $received")
            ),
            sendRst = true,
            releaseConnectionCredit = true
          ).attempt.map(_ => ())
        case DataOutcome.StreamFlowControlViolation(message) =>
          sendRstAndCloseStream(
            streamId,
            H2ErrorCode.FlowControlError,
            H2Error.FlowControlViolation(streamId, message),
            sendRst = true,
            releaseConnectionCredit = true
          ).attempt.map(_ => ())
        case DataOutcome.DataAfterEnd =>
          sendRstAndCloseStream(
            streamId,
            H2ErrorCode.StreamClosed,
            H2Error.StreamError(streamId, H2ErrorCode.StreamClosed, Some("DATA on closed stream")),
            sendRst = true,
            releaseConnectionCredit = true
          ).attempt.map(_ => ())
      }
    }
  }

  /** Complete a request body on valid trailing HEADERS with END_STREAM, transitioning the stream
    * and enqueueing the clean end marker and validated fields under the per-stream lock.
    */
  private def completeInboundBodyWithTrailers(
    body: InboundBody,
    fields: List[(String, String)]
  ): Eru[H2Error, Unit] = {
    val streamId = body.streamId
    val outcome: Eru[H2Error, TrailerCompletionOutcome] =
      withBodyLock(body) {
        body.progress.get.flatMap { st =>
          if st.closed || st.failure.isDefined then Eru.succeed(TrailerCompletionOutcome.Ignored)
          else if st.requestEnded || st.terminalEnqueued || st.completed then
            Eru.succeed(TrailerCompletionOutcome.SecondHeaders)
          else
            body.declaredContentLength.filter(_ != st.acceptedBytes) match {
              case Some(expected) =>
                Eru.succeed(TrailerCompletionOutcome.ContentLengthMismatch(expected, st.acceptedBytes))
              case None =>
                connection.getStream(streamId).flatMap {
                  case Some(stream) =>
                    stream.receiveData(true).attempt.flatMap { _ =>
                      enqueueInboundEndLocked(body, Some(fields)).map(_ => TrailerCompletionOutcome.Ended)
                    }
                  case None => enqueueInboundEndLocked(body, Some(fields)).map(_ => TrailerCompletionOutcome.Ended)
                }
            }
        }
      }
    outcome.flatMap {
      case TrailerCompletionOutcome.Ignored | TrailerCompletionOutcome.Ended => Eru.unit
      case TrailerCompletionOutcome.SecondHeaders =>
        sendRstAndCloseStream(
          streamId,
          H2ErrorCode.StreamClosed,
          H2Error.StreamError(streamId, H2ErrorCode.StreamClosed, Some("Second HEADERS")),
          sendRst = true,
          releaseConnectionCredit = true
        ).map(_ => ())
      case TrailerCompletionOutcome.ContentLengthMismatch(expected, received) =>
        sendRstAndCloseStream(
          streamId,
          H2ErrorCode.ProtocolError,
          H2Error.StreamError(
            streamId,
            H2ErrorCode.ProtocolError,
            Some(s"Content-Length mismatch: expected $expected, received $received")
          ),
          sendRst = true,
          releaseConnectionCredit = true
        ).map(_ => ())
    }
  }

  private sealed trait TrailerCompletionOutcome
  private object TrailerCompletionOutcome {
    case object Ended extends TrailerCompletionOutcome
    case object Ignored extends TrailerCompletionOutcome
    case object SecondHeaders extends TrailerCompletionOutcome
    final case class ContentLengthMismatch(expected: Long, received: Long) extends TrailerCompletionOutcome
  }

  private sealed trait DataOutcome
  private object DataOutcome {
    case object Ignore extends DataOutcome
    case object Accepted extends DataOutcome
    case object EndQueued extends DataOutcome
    case object StreamClosed extends DataOutcome
    case object DataAfterEnd extends DataOutcome
    final case class StreamFlowControlViolation(message: String) extends DataOutcome
    final case class TooLarge(total: Long) extends DataOutcome
    final case class ContentLengthMismatch(expected: Long, received: Long) extends DataOutcome
  }

  private final case class IncomingRequest(
    streamId: Int,
    headers: List[(String, String)],
    body: Body,
    trailers: InboundTrailers,
    inbound: Option[InboundBody]
  )

  /** Validate trailing request HEADERS (including split CONTINUATION), reject pseudo-headers,
    * missing END_STREAM, forbidden/oversized fields, duplicate trailing HEADERS after the request
    * side already ended, and Content-Length mismatch with the existing stream errors, or enqueue a
    * clean end marker with the validated fields recorded in the same locked transition.
    */
  private def handleTrailerHeaders(headers: HeadersFrame, body: InboundBody): Eru[H2Error, Unit] = {
    val streamId = headers.streamId
    def reject(code: H2ErrorCode, message: String): Eru[H2Error, Unit] =
      sendRstAndCloseStream(
        streamId,
        code,
        H2Error.StreamError(streamId, code, Some(message)),
        sendRst = true,
        releaseConnectionCredit = true
      )
    def rejectSecondHeaders(): Eru[H2Error, Unit] = {
      val discard = if headers.isEndHeaders then Eru.unit else ignoreClosedStreamHeaders(headers)
      discard.flatMap(_ => reject(H2ErrorCode.StreamClosed, "Second HEADERS"))
    }

    body.progress.get.flatMap { st =>
      if st.closed || st.failure.isDefined then
        if headers.isEndHeaders then Eru.unit else ignoreClosedStreamHeaders(headers)
      else if st.requestEnded || st.terminalEnqueued || st.completed then rejectSecondHeaders()
      else if !headers.isEndStream then reject(H2ErrorCode.ProtocolError, "Second HEADERS without END_STREAM")
      else {
        val completeBlock: Eru[H2Error, Array[Byte]] =
          if headers.isEndHeaders then Eru.succeed(headers.headerBlock)
          else readContinuationFrames(streamId, headers.headerBlock)
        completeBlock.flatMap { trailerBlock =>
          val buffer = ByteBuffer.wrap(trailerBlock)
          connection.decodeHeaders(buffer).mapError(_.toH2Error).flatMap { decoded =>
            val trailerFields = decoded.map { case (name, value, _) => (name, value) }
            if trailerFields.exists { case (name, _) => name.startsWith(":") } then
              reject(H2ErrorCode.ProtocolError, "Pseudo-header in trailers")
            else
              Trailers.validate(trailerFields, TrailerLimits.default) match {
                case Left(violation) =>
                  reject(H2ErrorCode.ProtocolError, violation.message)
                case Right(fields) =>
                  completeInboundBodyWithTrailers(body, fields)
              }
          }
        }
      }
    }
  }

  /** Handle new request HEADERS: register stream, assemble CONTINUATION, decode and validate
    * request headers, enforce declared Content-Length cap / END_STREAM mismatch, and return an
    * [[IncomingRequest]] carrying `Body.Empty` or a pull-driven `Body.Stream`.
    */
  private def handleNewRequestHeaders(headers: HeadersFrame): Eru[H2Error, Option[IncomingRequest]] = {
    val streamId = headers.streamId
    connection
      .registerPeerStream(streamId)
      .flatMap { stream =>
        val completeBlock: Eru[H2Error, Array[Byte]] =
          if headers.isEndHeaders then Eru.succeed(headers.headerBlock)
          else readContinuationFrames(streamId, headers.headerBlock)
        completeBlock.flatMap { headerBlock =>
          val buffer = ByteBuffer.wrap(headerBlock)
          connection.decodeHeaders(buffer).mapError(_.toH2Error).flatMap { decoded =>
            val headerList = decoded.map { case (name, value, _) => (name, value) }
            findHeaderError(headerList) match {
              case Some(_) =>
                sendRstAndCloseStream(
                  streamId,
                  H2ErrorCode.ProtocolError,
                  H2Error.StreamError(streamId, H2ErrorCode.ProtocolError, Some("Invalid request headers")),
                  sendRst = true,
                  releaseConnectionCredit = false
                ).map(_ => None)
              case None =>
                stream.receiveHeaders(headers.isEndStream).flatMap { _ =>
                  val contentLength =
                    headerList.find { case (name, _) => name.equalsIgnoreCase("content-length") }.flatMap {
                      case (_, value) => value.toLongOption
                    }
                  contentLength match {
                    case Some(size) if size > maxRequestSize =>
                      sendRstAndCloseStream(
                        streamId,
                        H2ErrorCode.EnhanceYourCalm,
                        H2Error.BodyTooLarge(streamId, size, maxRequestSize),
                        sendRst = true,
                        releaseConnectionCredit = false
                      ).map(_ => None)
                    case Some(expected) if headers.isEndStream && expected != 0L =>
                      sendRstAndCloseStream(
                        streamId,
                        H2ErrorCode.ProtocolError,
                        H2Error.StreamError(
                          streamId,
                          H2ErrorCode.ProtocolError,
                          Some(s"Content-Length mismatch: expected $expected, received 0")
                        ),
                        sendRst = true,
                        releaseConnectionCredit = false
                      ).map(_ => None)
                    case _ if headers.isEndStream =>
                      Eru.succeed(
                        Some(IncomingRequest(streamId, headerList, Body.Empty, InboundTrailers.empty, None))
                      )
                    case _ =>
                      createInboundBody(streamId, contentLength).flatMap { body =>
                        inboundBodiesRef.update(_ + (streamId -> body)).map { _ =>
                          val chunks = ChunkStream.eval(nextChunk(body))
                          Some(
                            IncomingRequest(
                              streamId,
                              headerList,
                              Body.Stream(Eru.succeed(chunks), contentLength, None),
                              body.trailers,
                              Some(body)
                            )
                          )
                        }
                      }
                  }
                }
            }
          }
        }
      }
      .recoverWith { case H2Error.StreamError(sid, code, _) =>
        sendRstAndCloseStream(
          sid,
          code,
          H2Error.StreamError(sid, code, Some("stream rejected")),
          sendRst = true,
          releaseConnectionCredit = false
        ).map(_ => None)
      }
  }

  /** Consume a split header block for a closed peer stream without decoding or dispatching. */
  private def ignoreClosedStreamHeaders(headers: HeadersFrame): Eru[H2Error, Unit] =
    if headers.isEndHeaders then Eru.unit
    else readContinuationFrames(headers.streamId, headers.headerBlock).map(_ => ())

  /** Route one connection frame, returning a new request descriptor when HEADERS opened a request.
    * DATA, trailing HEADERS/CONTINUATION, RST_STREAM, GOAWAY, WINDOW_UPDATE, SETTINGS, and PING are
    * handled with the existing validation and rate-budget rules.
    */
  private def routeFrame(
    frame: H2ParsedFrame
  ): Eru[H2Error | PeerGoaway.type, Option[IncomingRequest]] =
    frame match {
      case headers: HeadersFrame =>
        val streamId = headers.streamId
        headers.streamDependency match {
          case Some(dep) if dep == streamId =>
            sendRstAndCloseStream(
              streamId,
              H2ErrorCode.ProtocolError,
              H2Error.StreamError(streamId, H2ErrorCode.ProtocolError, Some("Self stream dependency")),
              sendRst = true,
              releaseConnectionCredit = false
            ).map(_ => None)
          case _ =>
            inboundBodiesRef.get.flatMap { bodies =>
              bodies.get(streamId) match {
                case Some(body) =>
                  handleTrailerHeaders(headers, body).map(_ => None)
                case None =>
                  connection.getStream(streamId).flatMap {
                    case Some(_) =>
                      sendRstAndCloseStream(
                        streamId,
                        H2ErrorCode.StreamClosed,
                        H2Error.StreamError(streamId, H2ErrorCode.StreamClosed, Some("Second HEADERS")),
                        sendRst = true,
                        releaseConnectionCredit = true
                      ).map(_ => None)
                    case None =>
                      isClosedPeerStream(streamId).flatMap { closed =>
                        if closed then ignoreClosedStreamHeaders(headers).map(_ => None)
                        else handleNewRequestHeaders(headers)
                      }
                  }
              }
            }
        }

      case settings: SettingsFrame if settings.isAck =>
        connection.acknowledgeSettings().map(_ => None)

      case settings: SettingsFrame =>
        guardAndApplyPeerSettings(settings.settings).map(_ => None)

      case ping: PingFrame if !ping.isAck =>
        guardAndAckPing(ping.data).map(_ => None)

      case windowUpdate: WindowUpdateFrame =>
        handleWindowUpdate(windowUpdate).map(_ => None)

      case goaway: GoAwayFrame =>
        val errorCode = H2ErrorCode.fromValueOrNoError(goaway.errorCode)
        h2log(
          s"GOAWAY received: lastStreamId=${goaway.lastStreamId}, code=${goaway.errorCode}, " +
            s"debug=${new String(goaway.debugData, "UTF-8")}"
        )
        connection.receiveGoaway(goaway.lastStreamId, errorCode).flatMap { _ =>
          failAllInboundBodies(
            H2Error.ConnectionError(errorCode, Some("connection going away")),
            releaseConnectionCredit = false
          ).flatMap(_ => Eru.fail(PeerGoaway))
        }

      case rst: RstStreamFrame =>
        if rst.streamId == 0 then sendGoawayAndFail(H2ErrorCode.ProtocolError, "RST_STREAM on stream 0")
        else {
          connection.getStream(rst.streamId).flatMap {
            case Some(_) =>
              handlePeerReset(rst.streamId).map(_ => None)
            case None =>
              isClosedPeerStream(rst.streamId).flatMap { closed =>
                if closed then {
                  removeInboundBodyFailure(
                    rst.streamId,
                    H2Error.StreamError(rst.streamId, H2ErrorCode.Cancel, Some("stream reset by peer")),
                    releaseConnectionCredit = true
                  ).map(_ => None)
                } else sendGoawayAndFail(H2ErrorCode.ProtocolError, s"RST_STREAM on idle stream ${rst.streamId}")
              }
          }
        }

      case priority: PriorityFrame =>
        if priority.streamId == priority.streamDependency then
          sendRstAndCloseStream(
            priority.streamId,
            H2ErrorCode.ProtocolError,
            H2Error.StreamError(priority.streamId, H2ErrorCode.ProtocolError, Some("Self stream dependency")),
            sendRst = true,
            releaseConnectionCredit = true
          ).map(_ => None)
        else Eru.succeed(None)

      case data: DataFrame =>
        connection.getStream(data.streamId).flatMap {
          case None =>
            isClosedPeerStream(data.streamId).flatMap { closed =>
              if closed then Eru.succeed(None)
              else sendGoawayAndFail(H2ErrorCode.ProtocolError, s"DATA frame on idle stream ${data.streamId}")
            }
          case Some(_) =>
            inboundBodiesRef.get.map(_.get(data.streamId)).flatMap {
              case Some(body) => handleInboundData(body, data).map(_ => None)
              case None =>
                connection.getStream(data.streamId).flatMap {
                  case Some(_) =>
                    sendRstAndCloseStream(
                      data.streamId,
                      H2ErrorCode.StreamClosed,
                      H2Error.StreamError(data.streamId, H2ErrorCode.StreamClosed, Some("DATA on closed stream")),
                      sendRst = true,
                      releaseConnectionCredit = false
                    ).map(_ => None)
                  case None =>
                    isClosedPeerStream(data.streamId).flatMap { closed =>
                      if closed then Eru.succeed(None)
                      else sendGoawayAndFail(H2ErrorCode.ProtocolError, s"DATA frame on idle stream ${data.streamId}")
                    }
                }
            }
        }

      case cont: ContinuationFrame =>
        sendGoawayAndFail(H2ErrorCode.ProtocolError, s"Unexpected CONTINUATION frame on stream ${cont.streamId}")

      case _: PushPromiseFrame =>
        sendGoawayAndFail(H2ErrorCode.ProtocolError, "PUSH_PROMISE received from client")

      case _ =>
        Eru.succeed(None)
    }

  /** Record a peer RST_STREAM against the rapid-reset budget, then reset/remove the stream and fail
    * its inbound request body with a typed CANCEL stream error and connection credit return. No
    * RST_STREAM reply is sent.
    */
  private def handlePeerReset(streamId: Int): Eru[H2Error, Unit] =
    if resetBudget.recordAndCheck() then
      sendGoawayAndFail(
        H2ErrorCode.EnhanceYourCalm,
        s"HTTP/2 rapid-reset budget exceeded: more than ${H2ServerConnection.ResetBudget} " +
          s"peer RST_STREAMs within ${H2ServerConnection.ResetWindowNanos / 1_000_000}ms " +
          "(CVE-2023-44487 mitigation)"
      ).map(_ => ())
    else
      sendRstAndCloseStream(
        streamId,
        H2ErrorCode.Cancel,
        H2Error.StreamError(streamId, H2ErrorCode.Cancel, Some("stream reset by peer")),
        sendRst = false,
        releaseConnectionCredit = true
      )

  /** Serve requests continuously on the connection: the frame loop keeps reading frames for all
    * active streams while each new request is dispatched immediately to `onRequest` with a
    * pull-driven body. On connection failure, GOAWAY, close, or interruption all active request
    * body streams are failed and cleaned up.
    */
  private[http] def serveRequests(
    onRequest: (Int, List[(String, String)], Body) => Eru[Nothing, Unit]
  ): Eru[H2Error | PeerGoaway.type, Unit] =
    serveRequestsWithTrailers((streamId, headers, body, _) => onRequest(streamId, headers, body))

  private[http] def serveRequestsWithTrailers(
    onRequest: (Int, List[(String, String)], Body, InboundTrailers) => Eru[Nothing, Unit]
  ): Eru[H2Error | PeerGoaway.type, Unit] = {
    def loop(): Eru[H2Error | PeerGoaway.type, Unit] =
      readFrame().flatMap(routeFrame).flatMap {
        case Some(request) =>
          onRequest(request.streamId, request.headers, request.body, request.trailers).flatMap(_ => loop())
        case None => loop()
      }

    val closedError = H2Error.NetworkError("HTTP/2 connection closed", None)

    loop().attempt.flatMap {
      case Result.Success(_) =>
        failAllInboundBodies(closedError, false).attempt.map(_ => ())
      case Result.Failure(PeerGoaway) =>
        failAllInboundBodies(
          H2Error.ConnectionError(H2ErrorCode.NoError, Some("connection going away")),
          false
        ).attempt.flatMap(_ => Eru.fail(PeerGoaway))
      case Result.Failure(error: H2Error) =>
        val signal = error match {
          case H2Error.FlowControlViolation(_, _) =>
            connection.isGoingAway.flatMap { goingAway =>
              if goingAway then Eru.unit
              else sendGoawayAndFail(H2ErrorCode.FlowControlError, error.errorMessage).attempt.map(_ => ())
            }
          case _ => Eru.unit
        }
        signal.flatMap(_ => failAllInboundBodies(error, false).attempt).flatMap(_ => Eru.fail(error))
    }.ensure(failAllInboundBodies(closedError, false).attempt.map(_ => ()))
  }

  /** Legacy single-request receive API for direct callers: reads and validates one request
    * descriptor, then drives the frame router and collects the streaming request body to a byte
    * array (or fails with the stream's typed terminal error). The production server path uses
    * [[serveRequests]] with pull-driven bodies.
    */
  private[http] def receiveRequest()
    : Eru[H2Error | PeerGoaway.type, (Int, List[(String, String)], Option[Array[Byte]])] = {
    def nextIncoming(): Eru[H2Error | PeerGoaway.type, IncomingRequest] =
      readFrame().flatMap(routeFrame).flatMap {
        case Some(request) => Eru.succeed(request)
        case None => nextIncoming()
      }

    def drainLegacyBody(body: InboundBody): Eru[H2Error | PeerGoaway.type, Array[Byte]] = {
      val out = new java.io.ByteArrayOutputStream()
      def drainQueued(): Eru[H2Error | PeerGoaway.type, Option[Array[Byte]]] =
        body.events.tryTake.eru.flatMap {
          case Some(InboundChunk(bytes)) =>
            out.write(bytes)
            releaseConsumedChunk(body, bytes.length).attempt.flatMap(_ => drainQueued())
          case Some(InboundEnd) =>
            body.progress
              .update(_.copy(completed = true, requestEnded = true))
              .flatMap(_ => inboundBodiesRef.update(_ - body.streamId))
              .map(_ => Some(out.toByteArray))
          case Some(InboundFail(error)) =>
            body.progress
              .update(s => if s.failure.isEmpty then s.copy(failure = Some(error)) else s)
              .flatMap(_ => Eru.fail(error))
          case None =>
            body.progress.get.flatMap { st =>
              if st.completed then Eru.succeed(Some(out.toByteArray))
              else
                st.failure match {
                  case Some(error) => Eru.fail(error)
                  case None => Eru.succeed(None)
                }
            }
        }
      def loop(): Eru[H2Error | PeerGoaway.type, Array[Byte]] =
        drainQueued().flatMap {
          case Some(bytes) => Eru.succeed(bytes)
          case None =>
            readFrame().flatMap(routeFrame).flatMap {
              case Some(_) =>
                sendGoawayAndFail(H2ErrorCode.ProtocolError, "Interleaved request during legacy receiveRequest")
              case None => loop()
            }
        }
      loop()
    }

    nextIncoming().flatMap { request =>
      request.inbound match {
        case None => Eru.succeed((request.streamId, request.headers, None))
        case Some(body) => drainLegacyBody(body).map(bytes => (request.streamId, request.headers, Some(bytes)))
      }
    }
  }

  /** Handle WINDOW_UPDATE frame. */
  private def handleWindowUpdate(windowUpdate: WindowUpdateFrame): Eru[H2Error, Unit] = {
    if windowUpdate.streamId == 0 then {
      if windowUpdate.windowSizeIncrement == 0 then {
        sendGoawayAndFail(H2ErrorCode.ProtocolError, "WINDOW_UPDATE with zero increment")
      } else {
        connection
          .replenishConnectionSendWindow(windowUpdate.windowSizeIncrement)
          .map(_ => ())
          .recoverWith { case _: H2Error.FlowControlViolation =>
            sendGoawayAndFail(H2ErrorCode.FlowControlError, "Connection flow control window overflow")
          }
      }
    } else {
      connection.getStream(windowUpdate.streamId).flatMap {
        case Some(stream) =>
          if windowUpdate.windowSizeIncrement == 0 then {
            sendRstStreamOnly(windowUpdate.streamId, H2ErrorCode.ProtocolError)
          } else {
            stream.state.flatMap { streamState =>
              if streamState.isClosed then {
                Eru.unit
              } else {
                stream
                  .replenishSendWindow(windowUpdate.windowSizeIncrement)
                  .map(_ => ())
                  .recoverWith { case _: H2Error.FlowControlViolation =>
                    sendRstStreamOnly(windowUpdate.streamId, H2ErrorCode.FlowControlError)
                  }
              }
            }
          }
        case None =>
          isClosedPeerStream(windowUpdate.streamId).flatMap { closed =>
            if closed then {
              Eru.unit
            } else if windowUpdate.windowSizeIncrement == 0 then {
              sendRstStreamOnly(windowUpdate.streamId, H2ErrorCode.ProtocolError)
            } else {
              sendGoawayAndFail(H2ErrorCode.ProtocolError, s"WINDOW_UPDATE on idle stream ${windowUpdate.streamId}")
            }
          }
      }
    }
  }

  /** True when a missing stream is a peer-initiated (odd on the server) stream that was already
    * registered and is therefore closed (RFC 9113 Section 5.1: ignore late WINDOW_UPDATE and
    * RST_STREAM for closed streams).
    */
  private def isClosedPeerStream(streamId: Int): Eru[Nothing, Boolean] =
    connection.lastPeerStreamId.map { lastPeerId =>
      streamId > 0 && (streamId % 2 == 1) && streamId <= lastPeerId
    }

  /** Find validation error in headers, if any. */
  private def findHeaderError(headers: List[(String, String)]): Option[String] = {
    case class State(methodCount: Int, schemeCount: Int, pathCount: Int, authorityCount: Int, seenRegular: Boolean)

    def validate(remaining: List[(String, String)], state: State): Either[String, State] = {
      remaining match {
        case Nil =>
          if state.methodCount == 0 then Left("Missing :method pseudo-header")
          else if state.schemeCount == 0 then Left("Missing :scheme pseudo-header")
          else if state.pathCount == 0 then Left("Missing :path pseudo-header")
          else Right(state)

        case (name, value) :: rest =>
          if name.exists(c => c >= 'A' && c <= 'Z') then {
            Left(s"Uppercase header name: $name")
          } else if name.startsWith(":") then {
            if state.seenRegular then {
              Left(s"Pseudo-header $name after regular header")
            } else {
              name match {
                case ":method" =>
                  if state.methodCount > 0 then Left("Duplicate :method pseudo-header")
                  else validate(rest, state.copy(methodCount = state.methodCount + 1))
                case ":scheme" =>
                  if state.schemeCount > 0 then Left("Duplicate :scheme pseudo-header")
                  else validate(rest, state.copy(schemeCount = state.schemeCount + 1))
                case ":path" =>
                  if state.pathCount > 0 then Left("Duplicate :path pseudo-header")
                  else if value.isEmpty then Left("Empty :path pseudo-header")
                  else validate(rest, state.copy(pathCount = state.pathCount + 1))
                case ":authority" =>
                  if state.authorityCount > 0 then Left("Duplicate :authority pseudo-header")
                  else validate(rest, state.copy(authorityCount = state.authorityCount + 1))
                case ":status" =>
                  Left("Response pseudo-header :status in request")
                case unknown =>
                  Left(s"Unknown pseudo-header: $unknown")
              }
            }
          } else {
            val nameLower = name.toLowerCase(java.util.Locale.ROOT)
            if nameLower == "connection" || nameLower == "proxy-connection" ||
              nameLower == "keep-alive" || nameLower == "transfer-encoding" ||
              nameLower == "upgrade"
            then {
              Left(s"Connection-specific header in HTTP/2: $name")
            } else if nameLower == "te" && value.toLowerCase(java.util.Locale.ROOT) != "trailers" then {
              Left(s"TE header must be 'trailers', got: $value")
            } else {
              validate(rest, state.copy(seenRegular = true))
            }
          }
      }
    }

    validate(headers, State(0, 0, 0, 0, false)).left.toOption
  }

  /** Reset a stream if present and remove it from connection state. */
  private def resetAndRemoveStream(streamId: Int): Eru[Nothing, Unit] = {
    connection
      .getStream(streamId)
      .flatMap {
        case Some(stream) => stream.reset().attempt.map(_ => ())
        case None => Eru.unit
      }
      .flatMap(_ => connection.removeStream(streamId))
  }

  /** Send RST_STREAM without failing (for recoverable stream errors). Closes any inbound request
    * body for the stream with connection-level credit return.
    */
  private def sendRstStreamOnly(streamId: Int, errorCode: H2ErrorCode): Eru[H2Error, Unit] =
    sendRstAndCloseStream(
      streamId,
      errorCode,
      H2Error.StreamError(streamId, errorCode, Some("stream reset by server")),
      sendRst = true,
      releaseConnectionCredit = true
    )

  /** Read CONTINUATION frames until END_HEADERS is set.
    *
    * Enforces maxHeaderListSize to prevent CONTINUATION flood attacks (CVE-2024-27316). An attacker
    * can send an unbounded stream of tiny CONTINUATION frames without END_HEADERS, causing OOM.
    */
  private def readContinuationFrames(streamId: Int, initialBlock: Array[Byte]): Eru[H2Error, Array[Byte]] = {
    val maxSize = connection.localSettings.maxHeaderListSize
    val chunks = scala.collection.mutable.ArrayBuffer[Array[Byte]](initialBlock)
    var totalSize = initialBlock.length

    def loop(): Eru[H2Error, Array[Byte]] = {
      readFrame().flatMap {
        case cont: ContinuationFrame if cont.streamId == streamId =>
          totalSize += cont.headerBlock.length
          if totalSize > maxSize then {
            sendGoawayAndFail(
              H2ErrorCode.CompressionError,
              s"Header list size $totalSize exceeds limit $maxSize (RFC 9113 Section 6.5.2)"
            )
          } else {
            chunks += cont.headerBlock
            if cont.isEndHeaders then {
              val result = new Array[Byte](totalSize)
              var offset = 0
              chunks.foreach { chunk =>
                System.arraycopy(chunk, 0, result, offset, chunk.length)
                offset += chunk.length
              }
              Eru.succeed(result)
            } else {
              loop()
            }
          }

        case cont: ContinuationFrame =>
          sendGoawayAndFail(
            H2ErrorCode.ProtocolError,
            s"CONTINUATION for stream ${cont.streamId} while expecting stream $streamId"
          )

        case _ =>
          sendGoawayAndFail(H2ErrorCode.ProtocolError, s"Expected CONTINUATION frame for stream $streamId")
      }
    }

    loop()
  }

  /** Send GOAWAY and return a connection error. */
  private def sendGoawayAndFail(errorCode: H2ErrorCode, message: String): Eru[H2Error, Nothing] = {
    connection.initiateErrorGoaway().flatMap { lastStreamId =>
      val goawayFrame = H2FrameCodec.goAwayFrame(lastStreamId, errorCode, message.getBytes("UTF-8"))
      writeErrorGoawayFrame(goawayFrame, "Failed to send GOAWAY").flatMap { _ =>
        Eru.fail(H2Error.ConnectionError(errorCode, Some(message)))
      }
    }
  }

  /** Filter connection-specific response headers per RFC 9113 Section 8.2.2.
    *
    * Filtering is silent and happens before HPACK encoding, so a handler response or middleware
    * that carries connection-specific fields still produces a valid HTTP/2 response. Field-name
    * matching is case-insensitive with `Locale.ROOT`. The fields removed are:
    *   - `connection`, `keep-alive`, `proxy-connection`, `transfer-encoding`, and `upgrade`
    *   - every field whose lowercased name matches a comma-separated token of any incoming
    *     `Connection` header; tokens are trimmed, lowercased, and empty tokens are ignored
    *   - every `te` field whose trimmed value is not `trailers` case-insensitively; only the exact
    *     single token `trailers` is preserved, while multi-token values such as `trailers, deflate`
    *     are removed
    *
    * All other headers are preserved in their original order. The caller's header list is not
    * mutated.
    */
  private def filterResponseHeaders(headers: List[(String, String)]): List[(String, String)] = {
    val lower = (value: String) => value.toLowerCase(java.util.Locale.ROOT)
    val nominatedTokens = headers.iterator.filter { case (name, _) => lower(name) == "connection" }.flatMap {
      case (_, value) => value.split(",", -1).iterator
    }
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(lower)
      .toSet
    val removed = H2ServerConnection.ForbiddenResponseHeaders ++ nominatedTokens

    headers.filter { case (name, value) =>
      val nameLower = lower(name)
      if removed.contains(nameLower) then false
      else if nameLower == "te" then lower(value.trim) == "trailers"
      else true
    }
  }

  /** Send a response on a stream.
    *
    * The `:status` pseudo-header is prepended first, and the caller-provided headers pass through
    * [[filterResponseHeaders]] before HPACK encoding. Connection-specific fields (`connection`,
    * `keep-alive`, `proxy-connection`, `transfer-encoding`, `upgrade`), fields nominated by any
    * incoming `Connection` token, and any `te` header whose trimmed value is not exactly `trailers`
    * (case-insensitive) are dropped silently; all other fields keep their order. Status, body
    * framing, flow control, and error mapping are unchanged.
    *
    * Pending control frames are not processed here because the main loop handles all frame reading;
    * sendChunks' yield-and-recheck picks up window changes from SETTINGS processed by the main
    * loop.
    */
  /** Build the HEADERS/CONTINUATION frames for a response using `:status` first and filtered caller
    * headers.
    */
  private def buildResponseHeaderFrames(
    streamId: Int,
    status: Int,
    headers: List[(String, String)],
    endStream: Boolean
  ): Eru[H2Error, List[H2ParsedFrame]] = {
    val allHeaders = List((":status", status.toString)) ++ filterResponseHeaders(headers)
    connection.peerSettings.flatMap { peerSettings =>
      val headerBuffer = ByteBuffer.allocate(H2Frame.DefaultSettings.MaxHeaderListSize)
      connection.encodeHeaders(allHeaders, headerBuffer).mapError(_.toH2Error).map { _ =>
        headerBuffer.flip()
        val headerBlock = new Array[Byte](headerBuffer.remaining)
        headerBuffer.get(headerBlock)
        H2FrameCodec.headersFrames(streamId, headerBlock, peerSettings.maxFrameSize, endStream)
      }
    }
  }

  def sendResponse(
    streamId: Int,
    status: Int,
    headers: List[(String, String)] = Nil,
    body: Option[Array[Byte]] = None
  ): Eru[H2Error, Unit] = {
    h2log(s"sendResponse: streamId=$streamId, status=$status, bodyLen=${body.map(_.length)}")
    connection.getStream(streamId).flatMap {
      case None =>
        Eru.fail(H2Error.StreamError(streamId, H2ErrorCode.ProtocolError, Some(s"Unknown stream $streamId")))
      case Some(stream) =>
        stream.state.flatMap { streamState =>
          if streamState.isClosed then {
            connection
              .removeStream(streamId)
              .flatMap(_ =>
                removeInboundBodyFailure(
                  streamId,
                  H2Error.StreamError(streamId, H2ErrorCode.Cancel, Some("stream closed")),
                  releaseConnectionCredit = true
                )
              )
          } else {
            val endStream = body.isEmpty || body.exists(_.isEmpty)
            withStreamCompletion(streamId) {
              buildResponseHeaderFrames(streamId, status, headers, endStream).flatMap { headerFrames =>
                writeFrames(headerFrames).flatMap { _ =>
                  stream.sendHeaders(endStream).flatMap { _ =>
                    body match {
                      case Some(data) if data.nonEmpty =>
                        sendData(stream, data, endStream = true)
                      case _ =>
                        Eru.unit
                    }
                  }
                }
              }
            }
          }
        }
    }
  }

  /** Streaming response on one stream: HEADERS without END_STREAM followed by pull-driven DATA.
    *
    * `contentLength = Some(len)` enforces that the stream supplies exactly `len` DATA octets; a
    * crossing chunk or a clean end before `len` sends RST_STREAM(PROTOCOL_ERROR) and fails with a
    * counts-only StreamError. `contentLength = None` sends each non-empty chunk immediately and
    * terminates with an empty DATA frame carrying END_STREAM. A chunk-stream pull failure after
    * HEADERS maps to one RST_STREAM(INTERNAL_ERROR) and a StreamError with no message; exception
    * text is not placed in frames, errors, or logs.
    *
    * When `trailers` is defined together with a declared `contentLength` or an explicit
    * `Content-Length` header, the call fails before writing any frame with
    * `StreamError(PROTOCOL_ERROR)`, removes the stream and any inbound request-body state, and
    * returns buffered request-body credit at the connection level.
    *
    * The stream is removed from connection state on every terminal path through `ensure`.
    */
  def sendStreamingResponse(
    streamId: Int,
    status: Int,
    headers: List[(String, String)],
    chunks: ChunkStream,
    contentLength: Option[Long] = None,
    trailers: Option[Eru[H2Error, List[(String, String)]]] = None
  ): Eru[H2Error, Unit] = {
    val hasDeclaredContentLength = contentLength.isDefined ||
      headers.exists { case (name, _) => name.equalsIgnoreCase("content-length") }
    if trailers.isDefined && hasDeclaredContentLength then {
      val error = H2Error.StreamError(
        streamId,
        H2ErrorCode.ProtocolError,
        Some("Response trailers require contentLength = None")
      )
      connection
        .removeStream(streamId)
        .flatMap(_ => removeInboundBodyFailure(streamId, error, releaseConnectionCredit = true))
        .attempt
        .flatMap(_ => Eru.fail(error))
    } else {
      connection.getStream(streamId).flatMap {
        case None =>
          Eru.fail(H2Error.StreamError(streamId, H2ErrorCode.ProtocolError, Some(s"Unknown stream $streamId")))
        case Some(stream) =>
          stream.state.flatMap { streamState =>
            if streamState.isClosed then {
              connection
                .removeStream(streamId)
                .flatMap(_ =>
                  removeInboundBodyFailure(
                    streamId,
                    H2Error.StreamError(streamId, H2ErrorCode.Cancel, Some("stream closed")),
                    releaseConnectionCredit = true
                  )
                )
            } else {
              withStreamCompletion(streamId) {
                sendStreamingResponseOnStream(stream, status, headers, chunks, contentLength, trailers)
              }
            }
          }
      }
    }
  }

  private def sendStreamingResponseOnStream(
    stream: H2Stream,
    status: Int,
    headers: List[(String, String)],
    chunks: ChunkStream,
    contentLength: Option[Long],
    trailers: Option[Eru[H2Error, List[(String, String)]]]
  ): Eru[H2Error, Unit] = {
    val streamId = stream.streamId
    buildResponseHeaderFrames(streamId, status, headers, endStream = false).flatMap { headerFrames =>
      writeFrames(headerFrames).flatMap { _ =>
        stream.sendHeaders(endStream = false).flatMap { _ =>
          def bodyLoop(current: ChunkStream, totalSent: Long): Eru[H2Error, Unit] = {
            checkStreamActive(stream).flatMap { _ =>
              current.pull.attempt.flatMap {
                case Result.Failure(_) =>
                  checkStreamActive(stream).flatMap { _ =>
                    sendStreamingRstAndFail(
                      streamId,
                      H2ErrorCode.InternalError,
                      H2Error.StreamError(streamId, H2ErrorCode.InternalError, None)
                    )
                  }

                case Result.Success(None) =>
                  checkStreamActive(stream).flatMap { _ =>
                    trailers match {
                      case Some(trailerEffect) => sendTrailerHeaders(stream, trailerEffect)
                      case None =>
                        contentLength match {
                          case Some(expected) if totalSent == expected =>
                            sendStreamingData(stream, Array.emptyByteArray, endStream = true)
                          case Some(expected) =>
                            failContentLength(streamId, expected, totalSent)
                          case None =>
                            sendStreamingData(stream, Array.emptyByteArray, endStream = true)
                        }
                    }
                  }

                case Result.Success(Some((chunk, rest))) =>
                  checkStreamActive(stream).flatMap { _ =>
                    val bytes = chunk.bytes.unsafeArray
                    if bytes.isEmpty then {
                      bodyLoop(rest, totalSent)
                    } else {
                      contentLength match {
                        case Some(expected) =>
                          val attempted = totalSent + bytes.length.toLong
                          if attempted > expected then {
                            failContentLength(streamId, expected, attempted)
                          } else {
                            val reachesEnd = attempted == expected
                            sendStreamingData(stream, bytes, endStream = reachesEnd).flatMap { _ =>
                              if reachesEnd then Eru.unit else bodyLoop(rest, attempted)
                            }
                          }
                        case None =>
                          sendStreamingData(stream, bytes, endStream = false).flatMap { _ =>
                            bodyLoop(rest, totalSent + bytes.length.toLong)
                          }
                      }
                    }
                  }
              }
            }
          }

          bodyLoop(chunks, 0L)
        }
      }
    }
  }

  /** Evaluate, validate, and write the trailer HEADERS block after a clean chunk-stream end.
    *
    * Validation runs before any frame is built or written, so a malformed generated section emits
    * no partial trailer block. A trailer producer failure sends `RST_STREAM(INTERNAL_ERROR)` with a
    * message-free `StreamError`; an invalid or oversized section sends `RST_STREAM(PROTOCOL_ERROR)`
    * carrying the shared violation reason. Peer reset and GOAWAY checks precede evaluation and
    * writing, preserving the rule that a peer reset receives no RST reply.
    */
  private def sendTrailerHeaders(
    stream: H2Stream,
    trailerEffect: Eru[H2Error, List[(String, String)]]
  ): Eru[H2Error, Unit] = {
    val streamId = stream.streamId
    trailerEffect.attempt.flatMap {
      case Result.Failure(_) =>
        checkStreamActive(stream).flatMap { _ =>
          sendStreamingRstAndFail(
            streamId,
            H2ErrorCode.InternalError,
            H2Error.StreamError(streamId, H2ErrorCode.InternalError, None)
          )
        }
      case Result.Success(fields) =>
        checkStreamActive(stream).flatMap { _ =>
          Trailers.validate(fields, TrailerLimits.default) match {
            case Left(violation) =>
              checkStreamActive(stream).flatMap { _ =>
                sendStreamingRstAndFail(
                  streamId,
                  H2ErrorCode.ProtocolError,
                  H2Error.StreamError(
                    streamId,
                    H2ErrorCode.ProtocolError,
                    Some(violation.message)
                  )
                )
              }
            case Right(validatedFields) =>
              buildTrailerHeaderFrames(streamId, validatedFields).flatMap { trailerFrames =>
                checkStreamActive(stream).flatMap { _ =>
                  writeFrames(trailerFrames).flatMap { _ =>
                    stream.sendHeaders(endStream = true).map(_ => ())
                  }
                }
              }
          }
        }
    }
  }

  /** Encode validated trailer fields and split the trailer block with END_STREAM on HEADERS and
    * END_HEADERS on the final frame.
    */
  private def buildTrailerHeaderFrames(
    streamId: Int,
    trailerFields: List[(String, String)]
  ): Eru[H2Error, List[H2ParsedFrame]] =
    connection.peerSettings.flatMap { peerSettings =>
      val headerBuffer = ByteBuffer.allocate(H2Frame.DefaultSettings.MaxHeaderListSize)
      connection.encodeHeaders(trailerFields, headerBuffer).mapError(_.toH2Error).map { _ =>
        headerBuffer.flip()
        val trailerBlock = new Array[Byte](headerBuffer.remaining)
        headerBuffer.get(trailerBlock)
        H2FrameCodec.headersFrames(streamId, trailerBlock, peerSettings.maxFrameSize, endStream = true)
      }
    }

  /** Send one DATA payload, splitting at min(peer maxFrameSize, LocalDataFrameCap) and at available
    * flow-control credit while reserving both windows before each frame write.
    */
  private def sendStreamingData(stream: H2Stream, data: Array[Byte], endStream: Boolean): Eru[H2Error, Unit] = {
    if data.isEmpty then {
      if endStream then {
        checkStreamActive(stream).flatMap { _ =>
          writeFrame(H2FrameCodec.dataFrame(stream.streamId, Array.emptyByteArray, endStream = true)).flatMap { _ =>
            stream.sendData(endStream = true).map(_ => ())
          }
        }
      } else {
        Eru.unit
      }
    } else {
      connection.peerSettings.flatMap { peerSettings =>
        val frameLimit = dataFrameLimit(peerSettings)

        def sendChunks(offset: Int): Eru[H2Error, Unit] = {
          if offset >= data.length then {
            Eru.unit
          } else {
            for {
              _ <- checkStreamActive(stream)
              streamWindow <- stream.sendWindow
              connWindow <- connection.connectionSendWindow
              result <-
                if streamWindow <= 0 || connWindow <= 0 then {
                  waitForWriterProgress(stream).flatMap(_ => sendChunks(offset))
                } else {
                  val remaining = data.length - offset
                  val sliceSize = math.min(math.min(remaining, frameLimit), math.min(streamWindow, connWindow))
                  reserveSendWindows(stream, sliceSize).flatMap { reserved =>
                    if !reserved then sendChunks(offset)
                    else {
                      checkStreamActive(stream).attempt.flatMap {
                        case Result.Failure(error) =>
                          refundSendWindows(stream, sliceSize).flatMap(_ => Eru.fail(error))
                        case Result.Success(_) =>
                          val isLast = offset + sliceSize >= data.length
                          val isEnd = isLast && endStream
                          val slice =
                            if sliceSize == data.length then data
                            else java.util.Arrays.copyOfRange(data, offset, offset + sliceSize)
                          writeFrame(H2FrameCodec.dataFrame(stream.streamId, slice, endStream = isEnd)).flatMap { _ =>
                            stream.sendData(isEnd).flatMap { _ =>
                              sendChunks(offset + sliceSize)
                            }
                          }
                      }
                    }
                  }
                }
            } yield result
          }
        }

        sendChunks(0)
      }
    }
  }

  /** Check that the stream still exists and is not Closed, then that the connection is not going
    * away. Peer reset wins over GOAWAY when both are observed.
    */
  private def checkStreamActive(stream: H2Stream): Eru[H2Error, Unit] = {
    val streamId = stream.streamId
    connection.getStream(streamId).flatMap {
      case None =>
        Eru.fail(H2Error.StreamError(streamId, H2ErrorCode.Cancel, Some("stream reset by peer")))
      case Some(current) =>
        current.state.flatMap { state =>
          if state == H2StreamState.Closed then {
            Eru.fail(H2Error.StreamError(streamId, H2ErrorCode.Cancel, Some("stream reset by peer")))
          } else {
            connection.isGoingAway.flatMap { goingAway =>
              if goingAway then {
                connection.goawayErrorCode.flatMap { code =>
                  Eru.fail(H2Error.ConnectionError(code, Some("connection going away")))
                }
              } else {
                Eru.unit
              }
            }
          }
        }
    }
  }

  /** Wait until a stream or connection window is positive, the stream resets/closes, or GOAWAY is
    * set. Registers one promise on both waiter lists and re-checks after registration.
    */
  private def waitForWriterProgress(stream: H2Stream): Eru[H2Error, Unit] = {
    Promise.make[Nothing, Unit](using runtime).flatMap { promise =>
      val cleanup =
        stream.removeWindowWaiter(promise).flatMap(_ => connection.removeConnectionWindowWaiter(promise))
      val waitEffect = (for {
        _ <- stream.addWindowWaiter(promise)
        _ <- connection.addConnectionWindowWaiter(promise)
        state <- stream.state
        streamWindow <- stream.sendWindow
        connWindow <- connection.connectionSendWindow
        goingAway <- connection.isGoingAway
        result <-
          if state == H2StreamState.Closed || goingAway || (streamWindow > 0 && connWindow > 0) then {
            promise.succeed(()).eru.map(_ => ())
          } else {
            awaitWriterProgress(promise)
          }
      } yield result).ensure(cleanup)
      H2Connection.runWithWaiterCleanupH2(runtime)(waitEffect)
    }
  }

  /** Wait for the registered window promise under the configured response write timeout, or
    * unbounded when direct callers did not configure one. On expiry attempt a bounded GOAWAY and
    * close the socket. Cleanup of both waiter lists is guaranteed by the caller's `ensure`.
    */
  private def awaitWriterProgress(promise: Promise[Nothing, Unit]): Eru[H2Error, Unit] =
    responseWriteTimeout match {
      case None => promise.await.eru
      case Some(timeout) =>
        val jTimeout = java.time.Duration.ofNanos(timeout.toNanos)
        runtime.timeout(jTimeout)(promise.await.eru).attempt.flatMap {
          case Result.Success(_) => Eru.unit
          case Result.Failure(_: java.util.concurrent.TimeoutException) =>
            bestEffortGoawayAndClose(timeout).flatMap { _ =>
              Eru.fail(
                H2Error.NetworkError(
                  s"HTTP/2 response send-window wait timed out after $timeout",
                  Some(new java.util.concurrent.TimeoutException(s"response send-window wait timed out after $timeout"))
                )
              )
            }
          case Result.Failure(error) =>
            Eru.fail(
              H2Error.NetworkError(s"HTTP/2 response send-window wait failed: ${error.getMessage}", Some(error))
            )
        }
    }

  private def sendStreamingRstAndFail(
    streamId: Int,
    errorCode: H2ErrorCode,
    error: H2Error
  ): Eru[H2Error, Nothing] =
    sendRstAndCloseStream(
      streamId,
      errorCode,
      error,
      sendRst = true,
      releaseConnectionCredit = true
    ).flatMap(_ => Eru.fail(error))

  private def failContentLength(streamId: Int, expected: Long, actual: Long): Eru[H2Error, Nothing] = {
    val error = H2Error.StreamError(
      streamId,
      H2ErrorCode.ProtocolError,
      Some(s"Content-Length mismatch: expected $expected, got $actual")
    )
    sendStreamingRstAndFail(streamId, H2ErrorCode.ProtocolError, error)
  }

  private def dataFrameLimit(peerSettings: H2Settings): Int =
    math.min(peerSettings.maxFrameSize, H2ServerConnection.LocalDataFrameCap)

  /** Reserve connection then stream send window. If the stream reservation fails, refund the
    * connection reservation and return false so the caller retries.
    */
  private def reserveSendWindows(stream: H2Stream, size: Int): Eru[H2Error, Boolean] =
    connection
      .consumeConnectionSendWindow(size)
      .flatMap { _ =>
        stream.consumeSendWindow(size).attempt.flatMap {
          case Result.Success(_) => Eru.succeed(true)
          case Result.Failure(_) =>
            connection.replenishConnectionSendWindow(size).map(_ => false)
        }
      }
      .recoverWith { case _: H2Error.FlowControlViolation =>
        Eru.succeed(false)
      }

  private def refundSendWindows(stream: H2Stream, size: Int): Eru[Nothing, Unit] =
    connection.replenishConnectionSendWindow(size).attempt.flatMap { _ =>
      stream.state.flatMap { state =>
        if state == H2StreamState.Closed then Eru.unit
        else stream.replenishSendWindow(size).attempt.map(_ => ())
      }
    }

  /** Debug logging, enabled with `-Dh2.debug=true`. */
  private val h2Debug = java.lang.Boolean.getBoolean("h2.debug")
  private def h2log(msg: String): Unit = if h2Debug then println(s"[H2Server] $msg")

  /** Process any pending control frames from the socket.
    *
    * This is called before making flow control decisions to ensure SETTINGS changes are applied
    * before we compute window sizes. Per RFC 9113 Section 6.9.2, changes to
    * SETTINGS_INITIAL_WINDOW_SIZE must be reflected in all stream windows.
    *
    * Checks for already-decrypted data in the SSL application buffer — a lightweight non-blocking
    * check that catches SETTINGS frames which arrived in the same TCP segment as the HEADERS frame.
    * For non-SSL channels this optimization is skipped.
    */
  private def processPendingControlFrames(): Eru[H2Error | PeerGoaway.type, Unit] = {
    h2log("processPendingControlFrames: checking for buffered data")
    Eru.effect {
      channel match {
        case ssl: SSLSocketChannel =>
          val has = ssl.hasBufferedData
          h2log(s"processPendingControlFrames: hasBufferedData=$has")
          has
        case _ =>
          h2log("processPendingControlFrames: non-SSL channel, skipping")
          false
      }
    }.mapError(e => H2Error.NetworkError(s"Failed to check for pending data: ${e.getMessage}", Some(e))).flatMap {
      hasPendingData =>
        if hasPendingData then {
          h2log("processPendingControlFrames: has pending data, reading frame")
          readPendingControlFrame()
        } else {
          h2log("processPendingControlFrames: no pending data, returning")
          Eru.unit
        }
    }
  }

  /** Read one pending frame and process if it's a control frame.
    *
    * Returns immediately after processing control frames, re-checking for more. Non-control frames
    * are unexpected here and cause an error (shouldn't happen in normal operation since we only
    * call this between request/response).
    */
  private def readPendingControlFrame(): Eru[H2Error | PeerGoaway.type, Unit] = {
    readFrame().flatMap { frame =>
      frame match {
        case settings: SettingsFrame if settings.isAck =>
          h2log("readPendingControlFrame: SETTINGS ACK")
          connection.acknowledgeSettings().flatMap(_ => processPendingControlFrames())

        case settings: SettingsFrame =>
          h2log(s"readPendingControlFrame: SETTINGS ${settings.settings}")
          guardAndApplyPeerSettings(settings.settings).flatMap(_ => processPendingControlFrames())

        case ping: PingFrame if !ping.isAck =>
          h2log("readPendingControlFrame: PING")
          guardAndAckPing(ping.data).flatMap(_ => processPendingControlFrames())

        case windowUpdate: WindowUpdateFrame =>
          h2log("readPendingControlFrame: WINDOW_UPDATE")
          handleWindowUpdate(windowUpdate).flatMap(_ => processPendingControlFrames())

        case goaway: GoAwayFrame =>
          val errorCode = H2ErrorCode.fromValueOrNoError(goaway.errorCode)
          h2log(s"readPendingControlFrame: GOAWAY $errorCode")
          connection.receiveGoaway(goaway.lastStreamId, errorCode).flatMap(_ => Eru.fail(PeerGoaway))

        case _: PingFrame =>
          h2log("readPendingControlFrame: PING ACK")
          processPendingControlFrames()

        case other =>
          h2log(s"readPendingControlFrame: unexpected ${other.getClass.getSimpleName}")
          Eru.unit
      }
    }
  }

  /** Send DATA frames for response body.
    *
    * When the window is exhausted, waits for the appropriate semaphore signal, released by
    * replenishSendWindow() or replenishConnectionSendWindow() when the window transitions from <=0
    * to >0 (from a SETTINGS change or WINDOW_UPDATE).
    */
  private def sendData(stream: H2Stream, data: Array[Byte], endStream: Boolean): Eru[H2Error, Unit] = {
    connection.peerSettings.flatMap { peerSettings =>
      val maxDataSize = dataFrameLimit(peerSettings)
      h2log(s"sendData: streamId=${stream.streamId}, dataLen=${data.length}, maxDataSize=$maxDataSize")

      def sendChunks(offset: Int): Eru[H2Error, Unit] = {
        if offset >= data.length then {
          h2log("sendChunks: done (offset >= data.length)")
          Eru.unit
        } else {
          checkStreamActive(stream).flatMap { _ =>
            for {
              streamWindow <- stream.sendWindow
              connWindow <- connection.connectionSendWindow
              remaining = data.length - offset
              allowedByFlow = math.min(math.max(0, streamWindow), math.max(0, connWindow))
              chunkSize = math.min(math.min(remaining, maxDataSize), allowedByFlow)
              _ = h2log(
                s"sendChunks: offset=$offset, streamWindow=$streamWindow, connWindow=$connWindow, chunkSize=$chunkSize"
              )
              result <-
                if chunkSize <= 0 then {
                  h2log("sendChunks: window exhausted, waiting for window signal")
                  waitForWriterProgress(stream).flatMap { _ =>
                    h2log("sendChunks: window signal received, retrying")
                    sendChunks(offset)
                  }
                } else {
                  val isLast = offset + chunkSize >= data.length
                  val chunk = java.util.Arrays.copyOfRange(data, offset, offset + chunkSize)
                  h2log(s"sendChunks: sending $chunkSize bytes, isLast=$isLast")

                  reserveSendWindows(stream, chunkSize).flatMap { reserved =>
                    if !reserved then sendChunks(offset)
                    else {
                      val dataFrame = H2FrameCodec.dataFrame(stream.streamId, chunk, endStream = isLast && endStream)
                      writeFrame(dataFrame).flatMap { _ =>
                        h2log("sendChunks: DATA frame sent")
                        stream.sendData(isLast && endStream).flatMap { _ =>
                          sendChunks(offset + chunkSize)
                        }
                      }
                    }
                  }
                }
            } yield result
          }
        }
      }

      sendChunks(0)
    }
  }

  /** Send GOAWAY and close the connection. */
  def shutdown(errorCode: H2ErrorCode = H2ErrorCode.NoError, debugData: String = ""): Eru[H2Error, Unit] = {
    val initiate =
      if errorCode == H2ErrorCode.NoError then connection.initiateGoaway()
      else connection.initiateErrorGoaway()
    initiate.flatMap { lastStreamId =>
      val goawayFrame = H2FrameCodec.goAwayFrame(lastStreamId, errorCode, debugData.getBytes("UTF-8"))
      if errorCode == H2ErrorCode.NoError then writeFrame(goawayFrame)
      else writeErrorGoawayFrame(goawayFrame, "Failed to send GOAWAY")
    }
  }
}

object H2ServerConnection {

  /** Internal event queued for a pull-driven HTTP/2 request body. */
  private[h2] sealed trait InboundEvent
  private[h2] final case class InboundChunk(bytes: Array[Byte]) extends InboundEvent
  private[h2] case object InboundEnd extends InboundEvent
  private[h2] final case class InboundFail(error: H2Error) extends InboundEvent

  /** Mutable per-stream inbound progress, stored in an Eru Ref. */
  private[h2] final case class InboundProgress(
    acceptedBytes: Long = 0L,
    requestEnded: Boolean = false,
    terminalEnqueued: Boolean = false,
    closed: Boolean = false,
    completed: Boolean = false,
    failure: Option[H2Error] = None,
    validatedTrailers: Option[List[(String, String)]] = None
  )

  /** Per-stream inbound request body state: bounded chunk event queue, mutation semaphore, and
    * progress Ref. No Java locks or hand-rolled wait queues are used.
    */
  private[h2] final class InboundBody(
    val streamId: Int,
    val declaredContentLength: Option[Long],
    val events: Queue[InboundEvent],
    val lock: Semaphore,
    val progress: Ref[InboundProgress],
    val trailers: InboundTrailers
  )

  /** The peer sent GOAWAY. This is a clean shutdown signal, not an [[H2Error]].
    *
    * The peer's error code and last stream ID are recorded in the connection state. The server
    * answers with GOAWAY(NoError) and closes gracefully.
    */
  private[http] case object PeerGoaway

  /** HTTP/2 rapid-reset mitigation (CVE-2023-44487).
    *
    * A peer is allowed at most `ResetBudget` peer-initiated RST_STREAM frames within any rolling
    * `ResetWindowNanos` period. Exceeding this triggers GOAWAY(ENHANCE_YOUR_CALM) and closes the
    * connection. The budget sits well above what bursty legitimate clients need (request
    * cancellation on tab close, client timeouts, etc.).
    */
  val ResetBudget: Int = 100
  val ResetWindowNanos: Long = 10L * 1_000_000_000L

  /** HTTP/2 SETTINGS flood mitigation (CVE-2019-9515).
    *
    * A peer is allowed at most `SettingsBudget` non-ACK SETTINGS frames within any rolling
    * `SettingsWindowNanos` period. RFC 9113 §6.5 requires us to ACK every SETTINGS, which writes a
    * 9-byte frame to the socket — an attacker pumping SETTINGS saturates our write path with O(1)
    * cost to itself. Legitimate clients update SETTINGS rarely (mostly once at startup); 50/10s
    * leaves headroom for a reasonable update rate.
    */
  val SettingsBudget: Int = 50
  val SettingsWindowNanos: Long = 10L * 1_000_000_000L

  /** HTTP/2 PING flood mitigation (CVE-2019-9512).
    *
    * A peer is allowed at most `PingBudget` non-ACK PING frames within any rolling
    * `PingWindowNanos` period. RFC 9113 §6.7 requires an auto-PONG, and the attacker's O(1) cost
    * forces an O(1) write on our side. Legitimate keepalive is once every few seconds; 20/10s is
    * very generous.
    */
  val PingBudget: Int = 20
  val PingWindowNanos: Long = 10L * 1_000_000_000L

  /** Cap for a single outgoing DATA frame payload, independent of the peer's maxFrameSize. */
  val LocalDataFrameCap: Int = 16 * 1024

  /** Default request-body cap for callers that use the public `apply`/`accept` entry points. */
  private[http] val DefaultMaxRequestSize: Long = 10L * 1024 * 1024

  /** Response fields forbidden on HTTP/2 regardless of `Connection` token nomination. */
  private val ForbiddenResponseHeaders: Set[String] =
    Set("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade")

  private def create(
    channel: WritableByteChannel & ReadableByteChannel,
    localSettings: H2Settings,
    maxRequestSize: Long,
    responseWriteTimeout: Option[FiniteDuration]
  )(using runtime: EruRuntime): Eru[Nothing, H2ServerConnection] = {
    for {
      connection <- H2Connection.server(localSettings)
      writeLock <- Semaphore.make(1)
      inboundBodies <- Ref.make(Map.empty[Int, H2ServerConnection.InboundBody])
    } yield new H2ServerConnection(
      channel,
      connection,
      runtime,
      maxRequestSize,
      writeLock,
      responseWriteTimeout,
      inboundBodies
    )
  }

  /** Create a new HTTP/2 server connection.
    *
    * @param channel
    *   the underlying channel (should be TLS-wrapped for h2, raw for h2c)
    * @param localSettings
    *   settings to send to client
    * @return
    *   Eru effect with a new H2ServerConnection
    */
  def apply(
    channel: WritableByteChannel & ReadableByteChannel,
    localSettings: H2Settings = H2Settings.default
  )(using runtime: EruRuntime): Eru[Nothing, H2ServerConnection] =
    create(channel, localSettings, DefaultMaxRequestSize, None)

  /** Create a new HTTP/2 server connection with an explicit request-body cap.
    *
    * @param channel
    *   the underlying channel (should be TLS-wrapped for h2, raw for h2c)
    * @param localSettings
    *   settings to send to client
    * @param maxRequestSize
    *   maximum accumulated request-body size in bytes
    * @return
    *   Eru effect with a new H2ServerConnection
    */
  private[http] def apply(
    channel: WritableByteChannel & ReadableByteChannel,
    localSettings: H2Settings,
    maxRequestSize: Long
  )(using runtime: EruRuntime): Eru[Nothing, H2ServerConnection] =
    create(channel, localSettings, maxRequestSize, None)

  /** Create a new HTTP/2 server connection with an explicit response write timeout.
    *
    * @param channel
    *   the underlying channel (should be TLS-wrapped for h2, raw for h2c)
    * @param localSettings
    *   settings to send to client
    * @param maxRequestSize
    *   maximum accumulated request-body size in bytes
    * @param responseWriteTimeout
    *   per-write and send-window-wait deadline; `None` leaves the direct-caller default unbounded
    * @return
    *   Eru effect with a new H2ServerConnection
    */
  private[http] def apply(
    channel: WritableByteChannel & ReadableByteChannel,
    localSettings: H2Settings,
    maxRequestSize: Long,
    responseWriteTimeout: Option[FiniteDuration]
  )(using runtime: EruRuntime): Eru[Nothing, H2ServerConnection] =
    create(channel, localSettings, maxRequestSize, responseWriteTimeout)

  /** Create and initialize an HTTP/2 server connection.
    *
    * Receives client preface and sends server SETTINGS.
    *
    * @param channel
    *   the underlying channel
    * @param localSettings
    *   settings to send to client
    * @return
    *   Eru effect with the initialized connection
    */
  def accept(
    channel: WritableByteChannel & ReadableByteChannel,
    localSettings: H2Settings = H2Settings.default
  )(using EruRuntime): Eru[H2Error, H2ServerConnection] = {
    apply(channel, localSettings).flatMap { conn =>
      conn.sendConnectionPreface().flatMap { _ =>
        conn.receiveConnectionPreface().map(_ => conn)
      }
    }
  }

  /** Create and initialize an HTTP/2 server connection with an explicit request-body cap.
    *
    * @param channel
    *   the underlying channel
    * @param localSettings
    *   settings to send to client
    * @param maxRequestSize
    *   maximum accumulated request-body size in bytes
    * @return
    *   Eru effect with the initialized connection
    */
  private[http] def accept(
    channel: WritableByteChannel & ReadableByteChannel,
    localSettings: H2Settings,
    maxRequestSize: Long
  )(using runtime: EruRuntime): Eru[H2Error, H2ServerConnection] =
    accept(channel, localSettings, maxRequestSize, None)

  /** Create and initialize an HTTP/2 server connection with an explicit response write timeout.
    *
    * @param channel
    *   the underlying channel
    * @param localSettings
    *   settings to send to client
    * @param maxRequestSize
    *   maximum accumulated request-body size in bytes
    * @param responseWriteTimeout
    *   per-write and send-window-wait deadline; `None` leaves the direct-caller default unbounded
    * @return
    *   Eru effect with the initialized connection
    */
  private[http] def accept(
    channel: WritableByteChannel & ReadableByteChannel,
    localSettings: H2Settings,
    maxRequestSize: Long,
    responseWriteTimeout: Option[FiniteDuration]
  )(using runtime: EruRuntime): Eru[H2Error, H2ServerConnection] = {
    apply(channel, localSettings, maxRequestSize, responseWriteTimeout).flatMap { conn =>
      conn.sendConnectionPreface().flatMap { _ =>
        conn.receiveConnectionPreface().map(_ => conn)
      }
    }
  }

  /** Create and initialize an HTTP/2 server connection whose client preface magic was already read
    * by the plaintext h2c detector. Sends server SETTINGS, validates the pre-read magic, then reads
    * and applies the client SETTINGS frame from `channel`.
    */
  private[http] def accept(
    channel: WritableByteChannel & ReadableByteChannel,
    localSettings: H2Settings,
    maxRequestSize: Long,
    responseWriteTimeout: Option[FiniteDuration],
    preReadPreface: Array[Byte]
  )(using runtime: EruRuntime): Eru[H2Error, H2ServerConnection] = {
    apply(channel, localSettings, maxRequestSize, responseWriteTimeout).flatMap { conn =>
      conn.sendConnectionPreface().flatMap { _ =>
        conn.receiveConnectionPreface(preReadPreface).map(_ => conn)
      }
    }
  }
}
