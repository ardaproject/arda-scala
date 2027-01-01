package org.ardaproject.melian.server

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.annotation.tailrec
import scala.concurrent.duration.*

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*
import org.ardaproject.melian.ResponseContentType

/** Request rate limiting over a fixed window per key.
  *
  * Each request records a hit for its key (client identity, API key, tenant -- whatever the
  * keyExtractor derives; the default keys on the resolved client address that eru-http
  * 1.0.0-alpha.2 exposes as `Request.clientAddress`, falling back to a global key for requests
  * without one, e.g. in tests). Over-limit requests answer 429 Too Many Requests via eru-http's
  * `Response.tooManyRequests` factory, so the `Retry-After` header carries the seconds left in the
  * window.
  *
  * The in-memory store is per-process; for distributed deployments implement [[RateLimitStore]]
  * against a shared backend (the trait is deliberately tiny).
  */
object RateLimit {

  /** The outcome of recording one hit for a key. */
  enum RateLimitResult derives CanEqual {
    case Allowed(remaining: Int)
    case Limited(retryAfterSeconds: Long)
  }

  /** Storage for per-key fixed windows. Must be thread-safe; `hit` is atomic per key. */
  trait RateLimitStore {
    def hit(key: String, window: Duration, limit: Int): RateLimitResult
  }

  /** Thread-safe in-memory fixed-window store. The per-key window rolls from the first hit in the
    * window. `maxTrackedKeys` is a hard cap on tracked keys: when a new key arrives at the cap,
    * windows whose last hit is at least one full window old are evicted first; if no expired window
    * can be evicted, the hit returns `Limited` with the seconds until the earliest tracked window
    * can be evicted and the new key is not inserted. Existing tracked windows keep their counts
    * across cap rejections and unrelated evictions. `maxTrackedKeys` must be positive.
    *
    * `nanoTime` supplies the clock for all time checks; the default reads `System.nanoTime()`.
    */
  final class InMemoryRateLimitStore(
    maxTrackedKeys: Int = 65_536,
    nanoTime: () => Long = () => System.nanoTime()
  ) extends RateLimitStore {
    require(maxTrackedKeys > 0, s"maxTrackedKeys must be positive, got $maxTrackedKeys")

    private final case class Window(startNanos: Long, count: Int, lastSeenNanos: Long)
    private val windows = new ConcurrentHashMap[String, Window]()
    private val trackedSlots = new AtomicInteger(0)

    private[server] def trackedKeys: Int = windows.size()

    def hit(key: String, window: Duration, limit: Int): RateLimitResult = {
      val now = nanoTime()
      val windowNanos = window.toNanos
      recordOrAdmit(key, now, windowNanos, limit)
    }

    @tailrec
    private def recordOrAdmit(key: String, now: Long, windowNanos: Long, limit: Int): RateLimitResult =
      recordExisting(key, now, windowNanos, limit) match {
        case Some(result) => result
        case None =>
          val reserved =
            if tryReserveSlot() then true
            else {
              evictExpired(now, windowNanos)
              tryReserveSlot()
            }
          if reserved then
            insertReserved(key, now, limit) match {
              case Some(result) => result
              case None => recordOrAdmit(key, now, windowNanos, limit)
            }
          else if windows.containsKey(key) then recordOrAdmit(key, now, windowNanos, limit)
          else limitedForNewKey(now, windowNanos)
      }

    // computeIfPresent is atomic per key and never inserts a missing key, so the tracked-slot
    // invariant is preserved for existing-key updates.
    private def recordExisting(
      key: String,
      now: Long,
      windowNanos: Long,
      limit: Int
    ): Option[RateLimitResult] = {
      val outcome = new AtomicReference[Option[RateLimitResult]](None)
      windows.computeIfPresent(
        key,
        (_, existing) => {
          val current =
            if now - existing.startNanos < windowNanos then existing
            else Window(now, 0, now)
          if current.count < limit then {
            outcome.set(Some(RateLimitResult.Allowed(limit - current.count - 1)))
            Window(current.startNanos, current.count + 1, now)
          } else {
            val elapsed = now - current.startNanos
            val remainingSeconds = math.max(0L, (windowNanos - elapsed + 999_999_999L) / 1_000_000_000L)
            outcome.set(Some(RateLimitResult.Limited(remainingSeconds)))
            Window(current.startNanos, current.count, now)
          }
        }
      )
      outcome.get()
    }

    // The caller holds a reserved slot. If another thread inserted the key first, release the slot
    // and return None so the caller retries as an existing-key update.
    private def insertReserved(key: String, now: Long, limit: Int): Option[RateLimitResult] =
      Option(windows.putIfAbsent(key, Window(now, 1, now))) match {
        case None => Some(RateLimitResult.Allowed(limit - 1))
        case Some(_) =>
          releaseSlot()
          None
      }

    private def limitedForNewKey(now: Long, windowNanos: Long): RateLimitResult = {
      val earliest = earliestDelay(windows.values().iterator(), now, windowNanos, Long.MaxValue)
      val clamped =
        if earliest == Long.MaxValue then 0L
        else math.max(0L, earliest)
      val retryAfterSeconds = (clamped + 999_999_999L) / 1_000_000_000L
      RateLimitResult.Limited(retryAfterSeconds)
    }

    @tailrec
    private def earliestDelay(
      entries: java.util.Iterator[Window],
      now: Long,
      windowNanos: Long,
      current: Long
    ): Long =
      if entries.hasNext then {
        val delay = entries.next().lastSeenNanos + windowNanos - now
        earliestDelay(entries, now, windowNanos, math.min(current, delay))
      } else current

    @tailrec
    private def tryReserveSlot(): Boolean = {
      val current = trackedSlots.get()
      if current >= maxTrackedKeys then false
      else if trackedSlots.compareAndSet(current, current + 1) then true
      else tryReserveSlot()
    }

    private def releaseSlot(): Unit = {
      val _ = trackedSlots.decrementAndGet()
    }

    private def evictExpired(now: Long, windowNanos: Long): Unit = {
      val entries = windows.entrySet().iterator()
      while entries.hasNext do {
        val entry = entries.next()
        val value = entry.getValue
        if now - value.lastSeenNanos >= windowNanos then if windows.remove(entry.getKey, value) then releaseSlot()
      }
    }
  }

  final case class Config(
    limit: Int,
    window: Duration = 1.minute,
    keyExtractor: Request[Body] => String = (request: Request[Body]) =>
      request.clientAddress.fold("global")(_.hostAddress),
    store: RateLimitStore = InMemoryRateLimitStore()
  ) {
    require(limit > 0, s"limit must be positive, got $limit")
    require(window.isFinite && window.toNanos > 0, s"window must be positive and finite, got $window")
  }

  def middleware(config: Config)(
    inner: Request[Body] => Eru[HttpError, Response[Body]]
  ): Request[Body] => Eru[HttpError, Response[Body]] = { (request: Request[Body]) =>
    config.store.hit(config.keyExtractor(request), config.window, config.limit) match {
      case RateLimitResult.Allowed(_) => inner(request)
      case RateLimitResult.Limited(retryAfter) =>
        // eru-http 1.0.0-alpha.2 ships the tooManyRequests factory (finding 3): it renders
        // non-negative delay-seconds and fails on negative delays, so the error channel here
        // widens to HttpError via the same InvalidResponse mapping.
        Response
          .tooManyRequests(java.time.Duration.ofSeconds(retryAfter), Body.text("Rate limit exceeded"))
          .mapError { case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
            HttpError.InvalidResponse(InvalidResponse(err.toString, "Retry-After header"))
          }
          .flatMap(ResponseContentType.ensure)
    }
  }
}
