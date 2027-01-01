package org.ardaproject.melian.server

import munit.FunSuite

import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.duration.*

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*

import RateLimit.RateLimitResult

class RateLimitSpec extends FunSuite {

  private def get(path: String): Request[Body] =
    Request(Method.GET, Uri.http("localhost", path = path), Headers.empty, Body.empty)

  private def run(
    handler: Request[Body] => Eru[HttpError, Response[Body]],
    request: Request[Body]
  ): Response[Body] = handler(request).unsafeRunSync()

  private def header(response: Response[Body], name: String): Option[String] =
    response.headers.getFirst(name).map(_.value)

  private val okHandler: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
    Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
  }

  test("RateLimit: new keys are rejected at cap and existing windows keep their counts (M12)") {
    val now = 0L
    val store = new RateLimit.InMemoryRateLimitStore(maxTrackedKeys = 2, nanoTime = () => now)

    assertEquals(store.hit("A", 10.seconds, 2), RateLimitResult.Allowed(1))
    assertEquals(store.hit("A", 10.seconds, 2), RateLimitResult.Allowed(0))
    assertEquals(store.hit("B", 10.seconds, 2), RateLimitResult.Allowed(1))
    assertEquals(store.hit("C", 10.seconds, 2), RateLimitResult.Limited(10L))
    assertEquals(store.trackedKeys, 2)
    assertEquals(store.hit("A", 10.seconds, 2), RateLimitResult.Limited(10L))
    assertEquals(store.hit("B", 10.seconds, 2), RateLimitResult.Allowed(0))
  }

  test("RateLimit: cap rejection renders 429 with Retry-After and Content-Type (M12)") {
    val now = 0L
    val store = new RateLimit.InMemoryRateLimitStore(maxTrackedKeys = 1, nanoTime = () => now)
    val handler = RateLimit.middleware(
      RateLimit.Config(
        limit = 1,
        window = 10.seconds,
        store = store,
        keyExtractor = (r: Request[Body]) => r.uri.path
      )
    )(okHandler)

    val first = run(handler, get("/a"))
    assertEquals(first.status, StatusCode.Ok)
    val second = run(handler, get("/b"))
    assertEquals(second.status.value, 429)
    assertEquals(header(second, "Content-Type"), Some("text/plain; charset=utf-8"))
    assertEquals(header(second, "Retry-After"), Some("10"))
    val third = run(handler, get("/a"))
    assertEquals(third.status.value, 429)
    assert(
      header(third, "Retry-After").exists(_.forall(_.isDigit)),
      s"Retry-After must be delta-seconds: ${header(third, "Retry-After")}"
    )
    assertEquals(store.trackedKeys, 1)
  }

  test("RateLimit: expired windows are evicted when a new key arrives at cap (M12)") {
    val now = new AtomicLong(0L)
    val store = new RateLimit.InMemoryRateLimitStore(maxTrackedKeys = 2, nanoTime = () => now.get())

    assertEquals(store.hit("A", 10.seconds, 1), RateLimitResult.Allowed(0))
    assertEquals(store.hit("B", 10.seconds, 1), RateLimitResult.Allowed(0))
    now.set(1.second.toNanos)
    assertEquals(store.hit("C", 10.seconds, 1), RateLimitResult.Limited(9L))
    assertEquals(store.trackedKeys, 2)

    now.set(11.seconds.toNanos)
    assertEquals(store.hit("C", 10.seconds, 1), RateLimitResult.Allowed(0))
    assertEquals(store.trackedKeys, 1)
    assertEquals(store.hit("A", 10.seconds, 1), RateLimitResult.Allowed(0))
    assertEquals(store.trackedKeys, 2)
  }

  test("RateLimit: cap rejection reports Retry-After until the earliest tracked window expires (M12)") {
    val now = new AtomicLong(0L)
    val store = new RateLimit.InMemoryRateLimitStore(maxTrackedKeys = 2, nanoTime = () => now.get())

    assertEquals(store.hit("A", 10.seconds, 1), RateLimitResult.Allowed(0))
    now.set(1.second.toNanos)
    assertEquals(store.hit("B", 10.seconds, 1), RateLimitResult.Allowed(0))
    assertEquals(store.hit("C", 10.seconds, 1), RateLimitResult.Limited(9L))
  }

  test("RateLimit: cap rejection rounds fractional retry delay up to seconds (M12)") {
    val now = new AtomicLong(0L)
    val store = new RateLimit.InMemoryRateLimitStore(maxTrackedKeys = 2, nanoTime = () => now.get())

    assertEquals(store.hit("A", 10.seconds, 1), RateLimitResult.Allowed(0))
    assertEquals(store.hit("B", 10.seconds, 1), RateLimitResult.Allowed(0))
    now.set(500.millis.toNanos)
    assertEquals(store.hit("C", 10.seconds, 1), RateLimitResult.Limited(10L))
  }

  test("RateLimit: existing-key over-limit Retry-After uses the injected clock (M12)") {
    val now = new AtomicLong(0L)
    val store = new RateLimit.InMemoryRateLimitStore(maxTrackedKeys = 4, nanoTime = () => now.get())

    assertEquals(store.hit("A", 10.seconds, 1), RateLimitResult.Allowed(0))
    now.set(3.seconds.toNanos)
    assertEquals(store.hit("A", 10.seconds, 1), RateLimitResult.Limited(7L))
    now.set(10.seconds.toNanos)
    assertEquals(store.hit("A", 10.seconds, 1), RateLimitResult.Allowed(0))
  }

  test("RateLimit: non-positive maxTrackedKeys, limit, and window are rejected (M12)") {
    intercept[IllegalArgumentException](new RateLimit.InMemoryRateLimitStore(maxTrackedKeys = 0))
    intercept[IllegalArgumentException](new RateLimit.InMemoryRateLimitStore(maxTrackedKeys = -1))
    intercept[IllegalArgumentException](RateLimit.Config(limit = 0))
    intercept[IllegalArgumentException](RateLimit.Config(limit = -1))
    intercept[IllegalArgumentException](RateLimit.Config(limit = 1, window = 0.seconds))
    intercept[IllegalArgumentException](RateLimit.Config(limit = 1, window = (-1).second))
    intercept[IllegalArgumentException](RateLimit.Config(limit = 1, window = Duration.Inf))
    intercept[IllegalArgumentException](RateLimit.Config(limit = 1, window = Duration.Undefined))

    val config = RateLimit.Config(limit = 1)
    assertEquals(config.limit, 1)
    assertEquals(config.window, 1.minute)
    config.store match {
      case _: RateLimit.InMemoryRateLimitStore => ()
      case other => fail(s"Expected InMemoryRateLimitStore, got $other")
    }
  }
}
