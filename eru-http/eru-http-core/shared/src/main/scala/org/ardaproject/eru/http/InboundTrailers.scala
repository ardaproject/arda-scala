package org.ardaproject.eru.http

import org.ardaproject.eru.*

/** Handle for the validated trailer fields received with an inbound request body.
  *
  * The handle is attached to a server-parsed [[Request]] and read through [[Request.trailers]].
  * [[read]] returns a non-blocking snapshot of the current state; it never awaits body completion
  * and cannot deadlock a handler that has not pulled its body. The state advances to a terminal
  * value only when the handler-observed body stream reaches clean `None` or fails.
  */
final class InboundTrailers private[http] (private val state: Option[Ref[InboundTrailers.State]]) {

  /** Reads the current trailer state without blocking. */
  def read: Eru[Nothing, InboundTrailers.State] = state match {
    case Some(ref) => ref.get
    case None => Eru.succeed(InboundTrailers.State.Available(Nil))
  }

  /** Publishes a terminal state if the handle is still [[InboundTrailers.State.Unavailable]]. First
    * terminal state wins: a repeated or concurrent completion never overwrites it.
    */
  private[http] def complete(next: InboundTrailers.State): Eru[Nothing, Unit] = state match {
    case Some(ref) =>
      ref.update {
        case InboundTrailers.State.Unavailable => next
        case terminal => terminal
      }
        .map(_ => ())
    case None => Eru.unit
  }
}

object InboundTrailers {

  /** Observable trailer state for an inbound request body. */
  enum State derives CanEqual {
    case Unavailable
    case Available(fields: List[(String, String)])
    case Failed(error: HttpError)
  }

  private[http] val Key: AttributeKey[InboundTrailers] =
    AttributeKey[InboundTrailers]("eru-http-inbound-trailers")

  /** Creates a handle whose initial state is [[State.Unavailable]]. */
  private[http] def pending: Eru[Nothing, InboundTrailers] =
    Ref.make[State](State.Unavailable).map(ref => new InboundTrailers(Some(ref)))

  /** A handle that always reports [[State.Available]] with no fields. */
  private[http] val empty: InboundTrailers = new InboundTrailers(None)
}
