package org.ardaproject.eru.http.h2

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}
import scala.concurrent.duration.*

import org.ardaproject.eru.*
import org.ardaproject.eru.http.{ChunkStream, SSLSocketChannel, TrailerLimits, Trailers}

import H2ServerConnection.PeerGoaway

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
  private val responseWriteTimeout: Option[FiniteDuration]
) {

  /** Read buffer for incoming frames (large enough for max frame + header). */
  private val readBuffer = ByteBuffer.allocate(H2Frame.DefaultMaxFrameSize + H2Frame.HeaderSize)

  private val resetBudget = new RingBudget(H2ServerConnection.ResetBudget, H2ServerConnection.ResetWindowNanos)
  private val settingsBudget = new RingBudget(H2ServerConnection.SettingsBudget, H2ServerConnection.SettingsWindowNanos)
  private val pingBudget = new RingBudget(H2ServerConnection.PingBudget, H2ServerConnection.PingWindowNanos)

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

  /** Handle a peer-initiated RST_STREAM: check budget, close + remove the stream.
    *
    * Returns a failed effect (via `sendGoawayAndFail`) if the budget is exceeded; otherwise normal
    * handling — reset the stream and remove it from `streamsRef`. `stream.reset()` alone only
    * transitions state to Closed; without `removeStream`, an attacker would still grow memory 1:1
    * with attack size even within the rapid-reset budget.
    */
  private def applyPeerReset(streamId: Int): Eru[H2Error, Unit] =
    if resetBudget.recordAndCheck() then
      sendGoawayAndFail(
        H2ErrorCode.EnhanceYourCalm,
        s"HTTP/2 rapid-reset budget exceeded: more than ${H2ServerConnection.ResetBudget} " +
          s"peer RST_STREAMs within ${H2ServerConnection.ResetWindowNanos / 1_000_000}ms " +
          "(CVE-2023-44487 mitigation)"
      ).map(_ => ())
    else
      connection
        .getStream(streamId)
        .flatMap {
          case Some(stream) => stream.reset().map(_ => ())
          case None => Eru.unit
        }
        .flatMap(_ => connection.removeStream(streamId))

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
    }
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

  /** Write an encoded frame while holding the connection write lock. Never call this while waiting
    * for flow-control credit, pulling chunks, or sleeping.
    */
  private def writeFrameWithContext(frame: H2ParsedFrame, context: String): Eru[H2Error, Unit] =
    withWriteLock(writeBufferWithDeadline(H2FrameCodec.encode(frame), context))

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

  /** Run an operation on `streamId` and remove the stream immediately on typed success or failure,
    * with `ensure` covering interruption and defects.
    */
  private def withStreamRemoval[A](streamId: Int)(effect: => Eru[H2Error, A]): Eru[H2Error, A] =
    effect.attempt.flatMap {
      case Result.Success(value) => connection.removeStream(streamId).map(_ => value)
      case Result.Failure(error) => connection.removeStream(streamId).flatMap(_ => Eru.fail(error))
    }
      .ensure(connection.removeStream(streamId))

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
    connection.initiateGoaway().flatMap { lastStreamId =>
      val goawayFrame = H2FrameCodec.goAwayFrame(lastStreamId, errorCode, Array.emptyByteArray)
      writeFrameWithContext(goawayFrame, "Failed to send GOAWAY").flatMap { _ =>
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
    withWriteLock(
      Eru
        .foreach(frames)(frame => writeBufferWithDeadline(H2FrameCodec.encode(frame), "Failed to write frames"))
        .map(_ => ())
    )

  /** Receive a request from a client.
    *
    * Reads HEADERS frame and optional DATA frames for request body. The expected Content-Length is
    * extracted for body-size validation per RFC 9113 Section 8.1.2.6. A declared Content-Length
    * above `maxRequestSize` is rejected with `RST_STREAM(ENHANCE_YOUR_CALM)` before any DATA is
    * buffered.
    *
    * @return
    *   Eru effect with (streamId, headers, optional body)
    */
  private[http] def receiveRequest()
    : Eru[H2Error | PeerGoaway.type, (Int, List[(String, String)], Option[Array[Byte]])] = {
    receiveRequestHeaders().flatMap { case (streamId, headers, endStream) =>
      if endStream then {
        Eru.succeed((streamId, headers, None))
      } else {
        val contentLength = headers.find { case (name, _) => name.equalsIgnoreCase("content-length") }.flatMap {
          case (_, value) => value.toLongOption
        }
        contentLength match {
          case Some(size) if size > maxRequestSize =>
            sendRstStreamOnly(streamId, H2ErrorCode.EnhanceYourCalm).flatMap { _ =>
              Eru.fail(H2Error.BodyTooLarge(streamId, size, maxRequestSize))
            }
          case _ =>
            receiveData(streamId, contentLength).map { body =>
              (streamId, headers, Some(body))
            }
        }
      }
    }
  }

  /** Receive request headers from a client stream.
    *
    * Handles both single HEADERS frames and HEADERS + CONTINUATION sequences per RFC 9113. Per RFC
    * 9113 Section 7, unknown error codes in a received GOAWAY must not trigger special behavior.
    */
  private def receiveRequestHeaders(): Eru[H2Error | PeerGoaway.type, (Int, List[(String, String)], Boolean)] = {
    readFrameLoop { frame =>
      frame match {
        case headers: HeadersFrame =>
          val streamId = headers.streamId

          headers.streamDependency match {
            case Some(dep) if dep == streamId =>
              sendRstStreamOnly(streamId, H2ErrorCode.ProtocolError).map(_ => None)
            case _ =>
              connection
                .registerPeerStream(streamId)
                .flatMap { stream =>
                  if headers.isEndHeaders then {
                    decodeAndFinishHeaders(stream, streamId, headers.headerBlock, headers.isEndStream)
                  } else {
                    readContinuationFrames(streamId, headers.headerBlock).flatMap { completeHeaderBlock =>
                      decodeAndFinishHeaders(stream, streamId, completeHeaderBlock, headers.isEndStream)
                    }
                  }
                }
                .recoverWith { case H2Error.StreamError(sid, errorCode, _) =>
                  sendRstStreamOnly(sid, errorCode).map(_ => None)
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
          connection.receiveGoaway(goaway.lastStreamId, errorCode).flatMap(_ => Eru.fail(PeerGoaway))

        case rst: RstStreamFrame =>
          if rst.streamId == 0 then {
            sendGoawayAndFail(H2ErrorCode.ProtocolError, "RST_STREAM on stream 0")
          } else {
            connection.getStream(rst.streamId).flatMap {
              case Some(_) =>
                applyPeerReset(rst.streamId).map(_ => None)
              case None =>
                isClosedPeerStream(rst.streamId).flatMap { closed =>
                  if closed then Eru.succeed(None)
                  else sendGoawayAndFail(H2ErrorCode.ProtocolError, s"RST_STREAM on idle stream ${rst.streamId}")
                }
            }
          }

        case priority: PriorityFrame =>
          if priority.streamId == priority.streamDependency then {
            sendRstStreamOnly(priority.streamId, H2ErrorCode.ProtocolError).map(_ => None)
          } else {
            Eru.succeed(None)
          }

        case data: DataFrame =>
          connection.getStream(data.streamId).flatMap {
            case None =>
              sendGoawayAndFail(H2ErrorCode.ProtocolError, s"DATA frame on idle stream ${data.streamId}")
            case Some(stream) =>
              stream.state.flatMap {
                case H2StreamState.Open | H2StreamState.HalfClosedLocal =>
                  Eru.succeed(None)
                case H2StreamState.HalfClosedRemote =>
                  sendRstStreamOnly(data.streamId, H2ErrorCode.StreamClosed).map(_ => None)
                case H2StreamState.Closed =>
                  sendRstStreamOnly(data.streamId, H2ErrorCode.StreamClosed).map(_ => None)
                case _ =>
                  sendRstStreamOnly(data.streamId, H2ErrorCode.StreamClosed).map(_ => None)
              }
          }

        case cont: ContinuationFrame =>
          sendGoawayAndFail(H2ErrorCode.ProtocolError, s"Unexpected CONTINUATION frame on stream ${cont.streamId}")

        case _: PushPromiseFrame =>
          sendGoawayAndFail(H2ErrorCode.ProtocolError, "PUSH_PROMISE received from client")

        case _ =>
          Eru.succeed(None)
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

  /** Decode header block and finish header reception. */
  private def decodeAndFinishHeaders(
    stream: H2Stream,
    streamId: Int,
    headerBlock: Array[Byte],
    endStream: Boolean
  ): Eru[H2Error, Option[(Int, List[(String, String)], Boolean)]] = {
    val buffer = ByteBuffer.wrap(headerBlock)
    connection.decodeHeaders(buffer).mapError(_.toH2Error).flatMap { decoded =>
      val headerList = decoded.map { case (name, value, _) => (name, value) }

      validateRequestHeaders(streamId, headerList).flatMap { _ =>
        stream.receiveHeaders(endStream).map { _ =>
          Some((streamId, headerList, endStream))
        }
      }
    }
  }

  /** Validate request headers per RFC 9113 Section 8.3. */
  private def validateRequestHeaders(streamId: Int, headers: List[(String, String)]): Eru[H2Error, Unit] = {
    findHeaderError(headers) match {
      case Some(errorMsg) => sendRstStreamAndFail(streamId, H2ErrorCode.ProtocolError, errorMsg)
      case None => Eru.unit
    }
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

  /** Send RST_STREAM and return a stream error. */
  private def sendRstStreamAndFail(streamId: Int, errorCode: H2ErrorCode, message: String): Eru[H2Error, Nothing] = {
    val rstFrame = H2FrameCodec.rstStreamFrame(streamId, errorCode)
    writeFrame(rstFrame).flatMap { _ =>
      resetAndRemoveStream(streamId)
        .flatMap(_ => Eru.fail(H2Error.StreamError(streamId, errorCode, Some(message))))
    }
  }

  /** Send RST_STREAM without failing (for recoverable stream errors). */
  private def sendRstStreamOnly(streamId: Int, errorCode: H2ErrorCode): Eru[H2Error, Unit] = {
    val rstFrame = H2FrameCodec.rstStreamFrame(streamId, errorCode)
    writeFrame(rstFrame).flatMap(_ => resetAndRemoveStream(streamId))
  }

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
    connection.initiateGoaway().flatMap { lastStreamId =>
      val goawayFrame = H2FrameCodec.goAwayFrame(lastStreamId, errorCode, message.getBytes("UTF-8"))
      writeFrame(goawayFrame).flatMap { _ =>
        Eru.fail(H2Error.ConnectionError(errorCode, Some(message)))
      }
    }
  }

  /** Receive DATA frames for a stream.
    *
    * The accumulated body is capped at `maxRequestSize`. A DATA frame that would push the total
    * above the cap is rejected with `RST_STREAM(ENHANCE_YOUR_CALM)` before it is appended, and the
    * frame's window credit is not replenished. A peer reset of the stream being read finalizes
    * whatever bytes have been collected, after a rapid-reset budget check. A trailer HEADERS on
    * this stream must set END_STREAM per RFC 9113 Section 8.1, may be split across CONTINUATION
    * frames, and must not contain pseudo-headers.
    */
  private def receiveData(
    streamId: Int,
    expectedContentLength: Option[Long]
  ): Eru[H2Error | PeerGoaway.type, Array[Byte]] = {
    val chunks = scala.collection.mutable.ArrayBuffer[Array[Byte]]()
    var totalReceived: Long = 0

    def loop(): Eru[H2Error | PeerGoaway.type, Array[Byte]] = {
      readFrame().flatMap { frame =>
        frame match {
          case data: DataFrame if data.streamId == streamId =>
            val nextTotal = totalReceived + data.data.length
            if nextTotal > maxRequestSize then {
              sendRstStreamOnly(streamId, H2ErrorCode.EnhanceYourCalm).flatMap { _ =>
                Eru.fail(H2Error.BodyTooLarge(streamId, nextTotal, maxRequestSize))
              }
            } else {
              chunks += data.data
              totalReceived = nextTotal

              connection.consumeConnectionReceiveWindow(data.data.length).flatMap { _ =>
                connection
                  .getStream(streamId)
                  .flatMap {
                    case Some(stream) => stream.consumeReceiveWindow(data.data.length).map(_ => ())
                    case None => Eru.unit
                  }
                  .flatMap { _ =>
                    connection
                      .getStream(streamId)
                      .flatMap {
                        case Some(stream) => stream.receiveData(data.isEndStream).map(_ => ())
                        case None => Eru.unit
                      }
                      .flatMap { _ =>
                        if data.isEndStream then {
                          expectedContentLength match {
                            case Some(expected) if totalReceived != expected =>
                              sendRstStreamOnly(streamId, H2ErrorCode.ProtocolError).flatMap { _ =>
                                Eru.fail(
                                  H2Error.StreamError(
                                    streamId,
                                    H2ErrorCode.ProtocolError,
                                    Some(s"Content-Length mismatch: expected $expected, received $totalReceived")
                                  )
                                )
                              }
                            case _ =>
                              val totalSize = chunks.map(_.length).sum
                              val result = new Array[Byte](totalSize)
                              var offset = 0
                              chunks.foreach { chunk =>
                                System.arraycopy(chunk, 0, result, offset, chunk.length)
                                offset += chunk.length
                              }
                              Eru.succeed(result)
                          }
                        } else {
                          val increment = data.data.length
                          val connWindowUpdate = H2FrameCodec.windowUpdateFrame(0, increment)
                          val streamWindowUpdate = H2FrameCodec.windowUpdateFrame(streamId, increment)
                          writeFrame(connWindowUpdate).flatMap { _ =>
                            writeFrame(streamWindowUpdate).flatMap { _ =>
                              connection.replenishConnectionReceiveWindow(increment).flatMap { _ =>
                                connection
                                  .getStream(streamId)
                                  .flatMap {
                                    case Some(stream) => stream.replenishReceiveWindow(increment).map(_ => ())
                                    case None => Eru.unit
                                  }
                                  .flatMap(_ => loop())
                              }
                            }
                          }
                        }
                      }
                  }
              }
            }

          case settings: SettingsFrame if settings.isAck =>
            connection.acknowledgeSettings().flatMap(_ => loop())

          case settings: SettingsFrame =>
            guardAndApplyPeerSettings(settings.settings).flatMap(_ => loop())

          case ping: PingFrame if !ping.isAck =>
            guardAndAckPing(ping.data).flatMap(_ => loop())

          case windowUpdate: WindowUpdateFrame =>
            handleWindowUpdate(windowUpdate).flatMap(_ => loop())

          case goaway: GoAwayFrame =>
            val errorCode = H2ErrorCode.fromValueOrNoError(goaway.errorCode)
            h2log(s"GOAWAY received while reading DATA: lastStreamId=${goaway.lastStreamId}, code=${goaway.errorCode}")
            connection.receiveGoaway(goaway.lastStreamId, errorCode).flatMap(_ => Eru.fail(PeerGoaway))

          case rst: RstStreamFrame if rst.streamId == streamId =>
            applyPeerReset(streamId).flatMap { _ =>
              val totalSize = chunks.map(_.length).sum
              val result = new Array[Byte](totalSize)
              var offset = 0
              chunks.foreach { chunk =>
                System.arraycopy(chunk, 0, result, offset, chunk.length)
                offset += chunk.length
              }
              Eru.succeed(result)
            }

          case rst: RstStreamFrame =>
            applyPeerReset(rst.streamId).flatMap(_ => loop())

          case headers: HeadersFrame if headers.streamId == streamId =>
            if !headers.isEndStream then {
              sendRstStreamOnly(streamId, H2ErrorCode.ProtocolError).flatMap { _ =>
                Eru.fail(
                  H2Error.StreamError(streamId, H2ErrorCode.ProtocolError, Some("Second HEADERS without END_STREAM"))
                )
              }
            } else {
              val completeBlock: Eru[H2Error, Array[Byte]] =
                if headers.isEndHeaders then Eru.succeed(headers.headerBlock)
                else readContinuationFrames(streamId, headers.headerBlock)
              completeBlock.flatMap { trailerBlock =>
                val buffer = java.nio.ByteBuffer.wrap(trailerBlock)
                connection.decodeHeaders(buffer).mapError(_.toH2Error).flatMap { decoded =>
                  val trailerFields = decoded.map { case (name, value, _) => (name, value) }
                  val hasPseudoHeader = trailerFields.exists { case (name, _) => name.startsWith(":") }
                  if hasPseudoHeader then {
                    sendRstStreamOnly(streamId, H2ErrorCode.ProtocolError).flatMap { _ =>
                      Eru.fail(
                        H2Error.StreamError(streamId, H2ErrorCode.ProtocolError, Some("Pseudo-header in trailers"))
                      )
                    }
                  } else {
                    Trailers.validate(trailerFields, TrailerLimits.default) match {
                      case Left(violation) =>
                        sendRstStreamOnly(streamId, H2ErrorCode.ProtocolError).flatMap { _ =>
                          Eru.fail(
                            H2Error.StreamError(
                              streamId,
                              H2ErrorCode.ProtocolError,
                              Some(violation.message)
                            )
                          )
                        }
                      case Right(_) =>
                        connection
                          .getStream(streamId)
                          .flatMap {
                            case Some(stream) => stream.receiveData(true).map(_ => ())
                            case None => Eru.unit
                          }
                          .flatMap { _ =>
                            val totalSize = chunks.map(_.length).sum
                            val result = new Array[Byte](totalSize)
                            var offset = 0
                            chunks.foreach { chunk =>
                              System.arraycopy(chunk, 0, result, offset, chunk.length)
                              offset += chunk.length
                            }
                            Eru.succeed(result)
                          }
                    }
                  }
                }
              }
            }

          case _ =>
            loop()
        }
      }
    }

    loop()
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
            connection.removeStream(streamId)
          } else {
            val endStream = body.isEmpty || body.exists(_.isEmpty)
            withStreamRemoval(streamId) {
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
      Eru.fail(
        H2Error.StreamError(
          streamId,
          H2ErrorCode.ProtocolError,
          Some("Response trailers require contentLength = None")
        )
      )
    } else {
      connection.getStream(streamId).flatMap {
        case None =>
          Eru.fail(H2Error.StreamError(streamId, H2ErrorCode.ProtocolError, Some(s"Unknown stream $streamId")))
        case Some(stream) =>
          stream.state.flatMap { streamState =>
            if streamState.isClosed then {
              connection.removeStream(streamId)
            } else {
              withStreamRemoval(streamId) {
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
      stream.addWindowWaiter(promise).flatMap { _ =>
        connection.addConnectionWindowWaiter(promise).flatMap { _ =>
          val cleanup =
            stream.removeWindowWaiter(promise).flatMap(_ => connection.removeConnectionWindowWaiter(promise))
          (for {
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
        }
      }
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
  ): Eru[H2Error, Nothing] = {
    writeFrame(H2FrameCodec.rstStreamFrame(streamId, errorCode))
      .flatMap(_ => resetAndRemoveStream(streamId))
      .flatMap(_ => Eru.fail(error))
  }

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

  /** Read frames in a loop until we get the expected result. */
  private def readFrameLoop[A](
    handler: H2ParsedFrame => Eru[H2Error | PeerGoaway.type, Option[A]]
  ): Eru[H2Error | PeerGoaway.type, A] = {
    def loop(): Eru[H2Error | PeerGoaway.type, A] = {
      readFrame().flatMap { frame =>
        handler(frame).flatMap {
          case Some(result) => Eru.succeed(result)
          case None => loop()
        }
      }
    }
    loop()
  }

  /** Send GOAWAY and close the connection. */
  def shutdown(errorCode: H2ErrorCode = H2ErrorCode.NoError, debugData: String = ""): Eru[H2Error, Unit] = {
    connection.initiateGoaway().flatMap { lastStreamId =>
      val goawayFrame = H2FrameCodec.goAwayFrame(lastStreamId, errorCode, debugData.getBytes("UTF-8"))
      writeFrame(goawayFrame)
    }
  }
}

object H2ServerConnection {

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
    } yield new H2ServerConnection(
      channel,
      connection,
      runtime,
      maxRequestSize,
      writeLock,
      responseWriteTimeout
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
}
