package org.ardaproject.eru.http

import munit.FunSuite

import org.ardaproject.eru.http.TestHelpers.*

class InboundTrailersSpec extends FunSuite {

  private def state(handle: InboundTrailers): InboundTrailers.State =
    handle.read.assertSuccess

  test("pending handle reads Unavailable before completion") {
    val handle = InboundTrailers.pending.assertSuccess
    assertEquals(state(handle), InboundTrailers.State.Unavailable)
  }

  test("complete(Available) publishes the validated fields in order") {
    val handle = InboundTrailers.pending.assertSuccess
    val fields = List("X-A" -> "one", "X-B" -> "two")
    handle.complete(InboundTrailers.State.Available(fields)).assertSuccess
    assertEquals(state(handle), InboundTrailers.State.Available(fields))
  }

  test("complete(Failed) publishes the typed error") {
    val handle = InboundTrailers.pending.assertSuccess
    val error = HttpError.InvalidRequest(
      InvalidRequest("Trailer field 'content-length' is forbidden in the trailer section", "RFC 9112 Section 7.1.3")
    )
    handle.complete(InboundTrailers.State.Failed(error)).assertSuccess
    assertEquals(state(handle), InboundTrailers.State.Failed(error))
  }

  test("first terminal state wins over a second completion") {
    val available = InboundTrailers.State.Available(List("X-A" -> "one"))
    val failed = InboundTrailers.State.Failed(HttpError.NetworkError("failed", None))

    val firstAvailable = InboundTrailers.pending.assertSuccess
    firstAvailable.complete(available).assertSuccess
    firstAvailable.complete(failed).assertSuccess
    assertEquals(state(firstAvailable), available)

    val firstFailed = InboundTrailers.pending.assertSuccess
    firstFailed.complete(failed).assertSuccess
    firstFailed.complete(available).assertSuccess
    assertEquals(state(firstFailed), failed)
  }

  test("empty handle reports Available(Nil)") {
    assertEquals(state(InboundTrailers.empty), InboundTrailers.State.Available(Nil))
  }

  test("Request.trailers reports Available(Nil) without a server handle and survives copies") {
    val request = Request.get(Uri.parse("http://example.com/trailers").assertSuccess)
    assertEquals(state(request.trailers), InboundTrailers.State.Available(Nil))

    val pending = InboundTrailers.pending.assertSuccess
    val attached = request.withInboundTrailers(pending)
    assertEquals(state(attached.trailers), InboundTrailers.State.Unavailable)

    val copied = attached.copy(headers = attached.headers).withBody(attached.body).mapBody(identity)
    copied.trailers.complete(InboundTrailers.State.Available(List("X-A" -> "one"))).assertSuccess
    assertEquals(state(copied.trailers), InboundTrailers.State.Available(List("X-A" -> "one")))
    assertEquals(state(attached.trailers), InboundTrailers.State.Available(List("X-A" -> "one")))
  }
}
