package org.ardaproject.eru.http.h2

import org.ardaproject.eru.*

/** HTTP/2 stream state machine per RFC 9113 Section 5.1.
  *
  * Manages stream state transitions and validates frame operations using Eru's effect-based state
  * management via Ref for thread-safe, fiber-safe concurrent access.
  *
  * @param streamId
  *   the stream identifier (odd for client-initiated, even for server-initiated)
  * @param stateRef
  *   atomic reference to current stream state
  * @param sendWindowRef
  *   atomic reference to send flow control window
  * @param receiveWindowRef
  *   atomic reference to receive flow control window
  * @see
  *   [[https://www.rfc-editor.org/rfc/rfc9113#section-5.1 RFC 9113 Section 5.1]]
  */
final class H2Stream private (
  val streamId: Int,
  private val stateRef: Ref[H2StreamState],
  private val sendWindowRef: Ref[Int],
  private val receiveWindowRef: Ref[Int],
  private val windowWaitersRef: Ref[List[Promise[Nothing, Unit]]]
)(using private val eruRuntime: EruRuntime) {

  /** Current stream state. */
  def state: Eru[Nothing, H2StreamState] = stateRef.get

  /** Current send window size. */
  def sendWindow: Eru[Nothing, Int] = sendWindowRef.get

  /** Current receive window size. */
  def receiveWindow: Eru[Nothing, Int] = receiveWindowRef.get

  /** Apply a state transition for sending HEADERS.
    *
    * @param endStream
    *   true if END_STREAM flag is set
    * @return
    *   Eru effect that succeeds with the new state or fails with H2Error
    */
  def sendHeaders(endStream: Boolean): Eru[H2Error, H2StreamState] = {
    stateRef.modify { currentState =>
      currentState match {
        case H2StreamState.Idle =>
          val newState = if endStream then H2StreamState.HalfClosedLocal else H2StreamState.Open
          (newState, Right(newState))

        case H2StreamState.ReservedLocal =>
          val newState = if endStream then H2StreamState.Closed else H2StreamState.HalfClosedRemote
          (newState, Right(newState))

        case H2StreamState.Open =>
          if endStream then (H2StreamState.HalfClosedLocal, Right(H2StreamState.HalfClosedLocal))
          else (H2StreamState.Open, Right(H2StreamState.Open))

        case H2StreamState.HalfClosedRemote =>
          val newState = if endStream then H2StreamState.Closed else H2StreamState.HalfClosedRemote
          (newState, Right(newState))

        case other =>
          (other, Left(H2Error.StreamStateViolation(streamId, s"Cannot send HEADERS in state $other")))
      }
    }.flatMap {
      case Right(newState) => Eru.succeed(newState)
      case Left(error) => Eru.fail(error)
    }
  }

  /** Apply a state transition for receiving HEADERS.
    *
    * @param endStream
    *   true if END_STREAM flag is set
    * @return
    *   Eru effect that succeeds with the new state or fails with H2Error
    */
  def receiveHeaders(endStream: Boolean): Eru[H2Error, H2StreamState] = {
    stateRef.modify { currentState =>
      currentState match {
        case H2StreamState.Idle =>
          val newState = if endStream then H2StreamState.HalfClosedRemote else H2StreamState.Open
          (newState, Right(newState))

        case H2StreamState.ReservedRemote =>
          val newState = if endStream then H2StreamState.Closed else H2StreamState.HalfClosedLocal
          (newState, Right(newState))

        case H2StreamState.Open =>
          val newState = if endStream then H2StreamState.HalfClosedRemote else H2StreamState.Open
          (newState, Right(newState))

        case H2StreamState.HalfClosedLocal =>
          val newState = if endStream then H2StreamState.Closed else H2StreamState.HalfClosedLocal
          (newState, Right(newState))

        case other =>
          (other, Left(H2Error.StreamStateViolation(streamId, s"Cannot receive HEADERS in state $other")))
      }
    }.flatMap {
      case Right(newState) => Eru.succeed(newState)
      case Left(error) => Eru.fail(error)
    }
  }

  /** Apply a state transition for sending DATA.
    *
    * @param endStream
    *   true if END_STREAM flag is set
    * @return
    *   Eru effect that succeeds with the new state or fails with H2Error
    */
  def sendData(endStream: Boolean): Eru[H2Error, H2StreamState] = {
    stateRef.modify { currentState =>
      currentState match {
        case H2StreamState.Open =>
          if endStream then {
            (H2StreamState.HalfClosedLocal, Right(H2StreamState.HalfClosedLocal))
          } else {
            (H2StreamState.Open, Right(H2StreamState.Open))
          }

        case H2StreamState.HalfClosedRemote =>
          if endStream then {
            (H2StreamState.Closed, Right(H2StreamState.Closed))
          } else {
            (H2StreamState.HalfClosedRemote, Right(H2StreamState.HalfClosedRemote))
          }

        case other =>
          (other, Left(H2Error.StreamStateViolation(streamId, s"Cannot send DATA in state $other")))
      }
    }.flatMap {
      case Right(newState) => Eru.succeed(newState)
      case Left(error) => Eru.fail(error)
    }
  }

  /** Apply a state transition for receiving DATA.
    *
    * @param endStream
    *   true if END_STREAM flag is set
    * @return
    *   Eru effect that succeeds with the new state or fails with H2Error
    */
  def receiveData(endStream: Boolean): Eru[H2Error, H2StreamState] = {
    stateRef.modify { currentState =>
      currentState match {
        case H2StreamState.Open =>
          if endStream then {
            (H2StreamState.HalfClosedRemote, Right(H2StreamState.HalfClosedRemote))
          } else {
            (H2StreamState.Open, Right(H2StreamState.Open))
          }

        case H2StreamState.HalfClosedLocal =>
          if endStream then {
            (H2StreamState.Closed, Right(H2StreamState.Closed))
          } else {
            (H2StreamState.HalfClosedLocal, Right(H2StreamState.HalfClosedLocal))
          }

        case other =>
          (other, Left(H2Error.StreamStateViolation(streamId, s"Cannot receive DATA in state $other")))
      }
    }.flatMap {
      case Right(newState) => Eru.succeed(newState)
      case Left(error) => Eru.fail(error)
    }
  }

  /** Apply a state transition for sending or receiving RST_STREAM.
    *
    * @return
    *   Eru effect that always succeeds (RST_STREAM can be sent/received in any state)
    */
  def reset(): Eru[H2Error, H2StreamState] = {
    stateRef.set(H2StreamState.Closed).flatMap(_ => wakeAllWindowWaiters).map(_ => H2StreamState.Closed)
  }

  /** Consume from the send window (when sending DATA).
    *
    * @param size
    *   number of bytes to consume
    * @return
    *   Eru effect that succeeds if window has capacity or fails with H2Error
    */
  def consumeSendWindow(size: Int): Eru[H2Error, Int] = {
    sendWindowRef.modify { current =>
      if size <= current then {
        val newWindow = current - size
        (newWindow, Right(newWindow))
      } else {
        (current, Left(H2Error.FlowControlViolation(streamId, s"Send window exhausted: need $size, have $current")))
      }
    }.flatMap {
      case Right(newWindow) => Eru.succeed(newWindow)
      case Left(error) => Eru.fail(error)
    }
  }

  /** Replenish the send window (when receiving WINDOW_UPDATE or SETTINGS change).
    *
    * When the new window is >0, wakes every registered window waiter.
    *
    * @param increment
    *   window size increment (can be negative for SETTINGS changes)
    * @return
    *   Eru effect that succeeds with new window size or fails if overflow
    */
  def replenishSendWindow(increment: Int): Eru[H2Error, Int] = {
    sendWindowRef.modify { current =>
      val newWindow = current.toLong + increment
      if newWindow > Int.MaxValue || newWindow < Int.MinValue then {
        (
          current,
          Left(
            (
              current,
              H2Error.FlowControlViolation(streamId, s"Flow control window out of range: $current + $increment")
            )
          )
        )
      } else {
        (newWindow.toInt, Right((current, newWindow.toInt)))
      }
    }.flatMap {
      case Right((_, newWindow)) =>
        if newWindow > 0 then wakeAllWindowWaiters.map(_ => newWindow)
        else Eru.succeed(newWindow)
      case Left((_, error)) => Eru.fail(error)
    }
  }

  /** Wait until the send window becomes available (>0) or the stream is closed.
    *
    * Returns immediately when the send window is positive or the stream state is Closed. Otherwise
    * registers a waiter and re-checks after registration so a concurrent wakeup is not lost.
    *
    * @return
    *   Suspending effect that completes when window is available or stream is closed
    */
  def waitForWindowAvailable: Suspending[Nothing, Unit] = new Suspending({
    sendWindowRef.get.flatMap { window =>
      stateRef.get.flatMap { state =>
        if window > 0 || state == H2StreamState.Closed then Eru.unit
        else {
          Promise.make[Nothing, Unit](using eruRuntime).flatMap { promise =>
            windowWaitersRef.update(promise :: _).flatMap { _ =>
              sendWindowRef.get.flatMap { latestWindow =>
                stateRef.get.flatMap { latestState =>
                  if latestWindow > 0 || latestState == H2StreamState.Closed then {
                    promise
                      .succeed(())
                      .eru
                      .flatMap(_ => windowWaitersRef.update(_.filterNot(_ eq promise)))
                      .map(_ => ())
                  } else {
                    promise.await.eru
                      .flatMap(_ => windowWaitersRef.update(_.filterNot(_ eq promise)))
                      .map(_ => ())
                  }
                }
              }
            }
          }
        }
      }
    }
  })

  /** Register an additional waiter completed by window replenishment, reset, or GOAWAY wakeups. */
  private[h2] def addWindowWaiter(promise: Promise[Nothing, Unit]): Eru[Nothing, Unit] =
    windowWaitersRef.update(promise :: _).map(_ => ())

  /** Remove a previously registered waiter. Safe when the waiter list was already drained. */
  private[h2] def removeWindowWaiter(promise: Promise[Nothing, Unit]): Eru[Nothing, Unit] =
    windowWaitersRef.update(_.filterNot(_ eq promise)).map(_ => ())

  /** Number of currently registered stream send-window waiters (test/diagnostics). */
  private[h2] def windowWaiterCount: Eru[Nothing, Int] =
    windowWaitersRef.get.map(_.size)

  /** Wake all registered waiters without changing stream state. Called on connection GOAWAY. */
  private[h2] def wakeWindowWaiters: Eru[Nothing, Unit] = wakeAllWindowWaiters

  private def wakeAllWindowWaiters: Eru[Nothing, Unit] =
    windowWaitersRef.modify(waiters => (Nil, waiters)).flatMap { waiters =>
      Eru.foreach(waiters)(promise => promise.succeed(()).eru).map(_ => ())
    }

  /** Consume from the receive window (when receiving DATA).
    *
    * @param size
    *   number of bytes received
    * @return
    *   Eru effect that succeeds with remaining window or fails if sender violated flow control
    */
  def consumeReceiveWindow(size: Int): Eru[H2Error, Int] = {
    receiveWindowRef.modify { current =>
      if size <= current then {
        val newWindow = current - size
        (newWindow, Right(newWindow))
      } else {
        (current, Left(H2Error.FlowControlViolation(streamId, s"Received $size bytes but window is $current")))
      }
    }.flatMap {
      case Right(newWindow) => Eru.succeed(newWindow)
      case Left(error) => Eru.fail(error)
    }
  }

  /** Replenish the receive window (before sending WINDOW_UPDATE).
    *
    * @param increment
    *   window size increment
    * @return
    *   Eru effect that succeeds with new window size or fails if overflow
    */
  def replenishReceiveWindow(increment: Int): Eru[H2Error, Int] = {
    receiveWindowRef.modify { current =>
      val newWindow = current.toLong + increment
      if newWindow > Int.MaxValue || newWindow < Int.MinValue then {
        (
          current,
          Left(H2Error.FlowControlViolation(streamId, s"Flow control window out of range: $current + $increment"))
        )
      } else {
        (newWindow.toInt, Right(newWindow.toInt))
      }
    }.flatMap {
      case Right(newWindow) => Eru.succeed(newWindow)
      case Left(error) => Eru.fail(error)
    }
  }

  /** Check if a frame can be sent in the current state.
    *
    * RST_STREAM and PRIORITY can always be sent; WINDOW_UPDATE can be sent on any non-closed
    * stream; CONTINUATION follows the HEADERS rules.
    *
    * @param frameType
    *   the frame type to send
    * @return
    *   Eru effect that succeeds if allowed or fails with H2Error
    */
  def canSend(frameType: Byte): Eru[H2Error, Unit] = {
    stateRef.get.flatMap { currentState =>
      val allowed = frameType match {
        case H2Frame.FrameType.Data =>
          currentState.canSendData
        case H2Frame.FrameType.Headers =>
          currentState.canSendHeaders
        case H2Frame.FrameType.RstStream =>
          true
        case H2Frame.FrameType.Priority =>
          true
        case H2Frame.FrameType.WindowUpdate =>
          !currentState.isClosed
        case H2Frame.FrameType.Continuation =>
          currentState.canSendHeaders
        case _ =>
          false
      }

      if allowed then {
        Eru.unit
      } else {
        Eru.fail(
          H2Error.StreamStateViolation(
            streamId,
            s"Cannot send ${H2Frame.FrameType.name(frameType)} in state $currentState"
          )
        )
      }
    }
  }

  /** Check if a frame can be received in the current state.
    *
    * RST_STREAM and PRIORITY can always be received; WINDOW_UPDATE can be received on any
    * non-closed stream; CONTINUATION follows the HEADERS rules.
    *
    * @param frameType
    *   the frame type to receive
    * @return
    *   Eru effect that succeeds if allowed or fails with H2Error
    */
  def canReceive(frameType: Byte): Eru[H2Error, Unit] = {
    stateRef.get.flatMap { currentState =>
      val allowed = frameType match {
        case H2Frame.FrameType.Data =>
          currentState.canReceiveData
        case H2Frame.FrameType.Headers =>
          currentState.canReceiveHeaders
        case H2Frame.FrameType.RstStream =>
          true
        case H2Frame.FrameType.Priority =>
          true
        case H2Frame.FrameType.WindowUpdate =>
          !currentState.isClosed
        case H2Frame.FrameType.Continuation =>
          currentState.canReceiveHeaders
        case _ =>
          false
      }

      if allowed then {
        Eru.unit
      } else {
        Eru.fail(
          H2Error.StreamStateViolation(
            streamId,
            s"Cannot receive ${H2Frame.FrameType.name(frameType)} in state $currentState"
          )
        )
      }
    }
  }

  override def toString: String =
    s"H2Stream(id=$streamId)"
}

object H2Stream {

  /** Default initial window size per RFC 9113 Section 6.9.2. */
  val DefaultInitialWindowSize: Int = 65535

  /** Create a new stream in idle state.
    *
    * The window waiter list starts empty; waiters park only when the send window is not positive.
    *
    * @param streamId
    *   the stream identifier
    * @param initialWindowSize
    *   initial flow control window (default 65535)
    * @return
    *   Eru effect with the new H2Stream
    */
  def apply(
    streamId: Int,
    initialWindowSize: Int = DefaultInitialWindowSize
  )(using EruRuntime): Eru[Nothing, H2Stream] = {
    for {
      stateRef <- Ref.make(H2StreamState.Idle)
      sendWindowRef <- Ref.make(initialWindowSize)
      receiveWindowRef <- Ref.make(initialWindowSize)
      windowWaiters <- Ref.make(List.empty[Promise[Nothing, Unit]])
    } yield new H2Stream(streamId, stateRef, sendWindowRef, receiveWindowRef, windowWaiters)
  }

  /** Create a stream reserved by local PUSH_PROMISE. */
  def reservedLocal(streamId: Int, initialWindowSize: Int = DefaultInitialWindowSize)(using
    EruRuntime
  ): Eru[Nothing, H2Stream] = {
    for {
      stateRef <- Ref.make(H2StreamState.ReservedLocal)
      sendWindowRef <- Ref.make(initialWindowSize)
      receiveWindowRef <- Ref.make(initialWindowSize)
      windowWaiters <- Ref.make(List.empty[Promise[Nothing, Unit]])
    } yield new H2Stream(streamId, stateRef, sendWindowRef, receiveWindowRef, windowWaiters)
  }

  /** Create a stream reserved by remote PUSH_PROMISE. */
  def reservedRemote(streamId: Int, initialWindowSize: Int = DefaultInitialWindowSize)(using
    EruRuntime
  ): Eru[Nothing, H2Stream] = {
    for {
      stateRef <- Ref.make(H2StreamState.ReservedRemote)
      sendWindowRef <- Ref.make(initialWindowSize)
      receiveWindowRef <- Ref.make(initialWindowSize)
      windowWaiters <- Ref.make(List.empty[Promise[Nothing, Unit]])
    } yield new H2Stream(streamId, stateRef, sendWindowRef, receiveWindowRef, windowWaiters)
  }
}
