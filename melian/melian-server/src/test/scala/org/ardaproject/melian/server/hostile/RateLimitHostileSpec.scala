package org.ardaproject.melian.server.hostile

import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import java.util.concurrent.{Callable, Executors, TimeUnit}
import scala.concurrent.duration.*

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*
import org.ardaproject.eru.http.hostile.HostileTestBase
import org.ardaproject.melian.server.RateLimit
import org.ardaproject.melian.server.RateLimit.{InMemoryRateLimitStore, RateLimitResult}

class RateLimitHostileSpec extends HostileTestBase {

  private val okHandler: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
    Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
  }

  private def getRequest(path: String): Request[Body] =
    Request(Method.GET, Uri.http("localhost", path = path), Headers.empty, Body.empty)

  private def run(
    handler: Request[Body] => Eru[HttpError, Response[Body]],
    request: Request[Body]
  ): Response[Body] = handler(request).unsafeRunSync()

  private def header(response: Response[Body], name: String): Option[String] =
    response.headers.getFirst(name).map(_.value)

  test("flooding more than 1,000 distinct keys keeps trackedKeys at maxTrackedKeys and preserves existing windows") {
    requireHostileMode()
    val now = new AtomicLong(0L)
    val store = new InMemoryRateLimitStore(maxTrackedKeys = 64, nanoTime = () => now.get())

    var i = 0
    while i < 64 do {
      assertEquals(store.hit(s"filled-$i", 10.seconds, 2), RateLimitResult.Allowed(1))
      i += 1
    }
    assertEquals(store.trackedKeys, 64)

    var maxObserved = 0
    i = 0
    while i < 1200 do {
      store.hit(s"flood-$i", 10.seconds, 2) match {
        case RateLimitResult.Limited(retryAfterSeconds) =>
          assert(retryAfterSeconds > 0L, s"Expected positive Retry-After for flood-$i, got $retryAfterSeconds")
          assert(
            retryAfterSeconds.toString.forall(_.isDigit),
            s"Retry-After must be digit delta-seconds, got $retryAfterSeconds"
          )
        case other => fail(s"Expected Limited for new key flood-$i at cap, got $other")
      }
      val tracked = store.trackedKeys
      assert(tracked <= 64, s"trackedKeys exceeded maxTrackedKeys=64: $tracked")
      if tracked > maxObserved then maxObserved = tracked
      i += 1
    }
    assertEquals(maxObserved, 64)
    assertEquals(store.trackedKeys, 64)

    assertEquals(store.hit("filled-0", 10.seconds, 2), RateLimitResult.Allowed(0))
    assertEquals(store.hit("filled-0", 10.seconds, 2), RateLimitResult.Limited(10L))
    assertEquals(store.hit("filled-1", 10.seconds, 2), RateLimitResult.Allowed(0))

    now.set(11.seconds.toNanos)
    assertEquals(store.hit("new-after-expiry", 10.seconds, 2), RateLimitResult.Allowed(1))
    assertEquals(store.trackedKeys, 1)
    assertEquals(store.hit("filled-0", 10.seconds, 2), RateLimitResult.Allowed(1))
    assertEquals(store.trackedKeys, 2)
  }

  test("middleware answers 429 with digit Retry-After for new keys at cap without invoking the inner handler") {
    requireHostileMode()
    val now = new AtomicLong(0L)
    val store = new InMemoryRateLimitStore(maxTrackedKeys = 64, nanoTime = () => now.get())
    var i = 0
    while i < 64 do {
      assertEquals(store.hit(s"/filled-$i", 10.seconds, 2), RateLimitResult.Allowed(1))
      i += 1
    }

    val innerCalls = new AtomicInteger(0)
    val countingHandler: Request[Body] => Eru[HttpError, Response[Body]] = { request =>
      innerCalls.incrementAndGet(): Unit
      okHandler(request)
    }
    val handler = RateLimit.middleware(
      RateLimit.Config(
        limit = 2,
        window = 10.seconds,
        store = store,
        keyExtractor = (request: Request[Body]) => request.uri.path
      )
    )(countingHandler)

    i = 0
    while i < 5 do {
      val response = run(handler, getRequest(s"/flood-$i"))
      assertEquals(response.status.value, 429, s"Expected 429 for /flood-$i")
      assertEquals(header(response, "Content-Type"), Some("text/plain; charset=utf-8"))
      val retryAfter = header(response, "Retry-After").getOrElse(fail("Missing Retry-After"))
      assert(retryAfter.nonEmpty && retryAfter.forall(_.isDigit), s"Retry-After must be digit seconds: $retryAfter")
      assert(retryAfter.toLong > 0L, s"Retry-After must be positive: $retryAfter")
      i += 1
    }
    assertEquals(innerCalls.get(), 0, "Inner handler must not run for new keys rejected at cap")
    assertEquals(store.trackedKeys, 64)

    val existing = run(handler, getRequest("/filled-0"))
    assertEquals(existing.status, StatusCode.Ok)
    assertEquals(innerCalls.get(), 1, "An existing tracked key under its limit should invoke the handler")
  }

  test("bounded virtual-thread flood preserves trackedKeys <= maxTrackedKeys") {
    requireHostileMode()
    val now = new AtomicLong(0L)
    val store = new InMemoryRateLimitStore(maxTrackedKeys = 64, nanoTime = () => now.get())

    val executor = Executors.newVirtualThreadPerTaskExecutor()
    try {
      val tasks = (0 until 1200).map { i =>
        executor.submit(new Callable[(RateLimitResult, Int)] {
          def call(): (RateLimitResult, Int) = {
            val result = store.hit(s"virtual-$i", 10.0.seconds, 1)
            (result, store.trackedKeys)
          }
        })
      }
      val results = tasks.map(_.get(30, TimeUnit.SECONDS))

      var allowedCount = 0
      var limitedCount = 0
      var maxSampled = 0
      results.foreach { case (result, tracked) =>
        assert(tracked <= 64, s"trackedKeys exceeded maxTrackedKeys during flood: $tracked")
        if tracked > maxSampled then maxSampled = tracked
        result match {
          case RateLimitResult.Allowed(_) => allowedCount += 1
          case RateLimitResult.Limited(retryAfterSeconds) =>
            assert(retryAfterSeconds >= 0L, s"Negative Retry-After: $retryAfterSeconds")
            limitedCount += 1
        }
      }
      assertEquals(allowedCount, 64)
      assertEquals(limitedCount, 1200 - 64)
      assertEquals(maxSampled, 64)
      assertEquals(store.trackedKeys, 64)
    } finally executor.close()
  }

  test("non-positive maxTrackedKeys is rejected with IllegalArgumentException") {
    requireHostileMode()
    intercept[IllegalArgumentException](new InMemoryRateLimitStore(maxTrackedKeys = 0))
    intercept[IllegalArgumentException](new InMemoryRateLimitStore(maxTrackedKeys = -1))
    intercept[IllegalArgumentException](new InMemoryRateLimitStore(maxTrackedKeys = Int.MinValue))
  }
}
