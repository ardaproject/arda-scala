package org.ardaproject.melian.server

import munit.FunSuite

import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import scala.concurrent.duration.*

import org.ardaproject.eru.Eru
import org.ardaproject.eru.Result
import org.ardaproject.eru.http.*
import org.ardaproject.sarati.codec.JsonEncoders

import JsonEncoders.given

class SessionSpec extends FunSuite {

  private def get(path: String, headerPairs: List[(String, String)] = Nil): Request[Body] = {
    val base = Request(Method.GET, Uri.http("localhost", path = path), Headers.empty, Body.empty)
    headerPairs
      .foldLeft[Eru[Any, Request[Body]]](Eru.succeed(base)) { case (acc, (name, value)) =>
        acc.flatMap(_.addHeader(name, value))
      }
      .unsafeRunSync()
  }

  private def okResponse: Response[Body] =
    Response(StatusCode.Ok, Headers.empty, Body.text("ok"))

  private def saveFailingStore: Session.SessionStore = new Session.SessionStore {
    def load(id: String): Eru[HttpError, Option[Session.SessionData]] = Eru.succeed(None)

    def save(id: String, data: Session.SessionData, ttl: Duration): Eru[HttpError, Unit] =
      Eru.fail(HttpError.NetworkError("save failed"))

    def remove(id: String): Eru[HttpError, Unit] = Eru.succeed(())
  }

  private def removeFailingStore: Session.SessionStore = new Session.SessionStore {
    def load(id: String): Eru[HttpError, Option[Session.SessionData]] =
      Eru.succeed(Some(Session.SessionData()))

    def save(id: String, data: Session.SessionData, ttl: Duration): Eru[HttpError, Unit] = Eru.succeed(())

    def remove(id: String): Eru[HttpError, Unit] =
      Eru.fail(HttpError.NetworkError("remove failed"))
  }

  private def loadFailingStore: Session.SessionStore = new Session.SessionStore {
    def load(id: String): Eru[HttpError, Option[Session.SessionData]] =
      Eru.fail(HttpError.NetworkError("load failed"))

    def save(id: String, data: Session.SessionData, ttl: Duration): Eru[HttpError, Unit] = Eru.succeed(())

    def remove(id: String): Eru[HttpError, Unit] = Eru.succeed(())
  }

  test("InMemorySessionStore: cap rejects a new key at capacity and keeps live entries") {
    val now = new AtomicLong(0L)
    val store = new Session.InMemorySessionStore(maxEntries = 2, nanoTime = () => now.get())

    store.save("A", Session.SessionData(Map("k" -> "A")), 10.seconds).unsafeRunSync()
    store.save("B", Session.SessionData(Map("k" -> "B")), 10.seconds).unsafeRunSync()
    assertEquals(store.trackedEntries, 2)

    store.save("C", Session.SessionData(Map("k" -> "C")), 10.seconds).attempt.unsafeRunSync() match {
      case Result.Failure(HttpError.NetworkError(message, _)) =>
        assert(message.contains("maxEntries"), s"Expected capacity message naming maxEntries, got: $message")
      case other => fail(s"Expected HttpError.NetworkError, got: $other")
    }

    assertEquals(store.load("A").unsafeRunSync().flatMap(_.get("k")), Some("A"))
    assertEquals(store.load("B").unsafeRunSync().flatMap(_.get("k")), Some("B"))
    assertEquals(store.load("C").unsafeRunSync(), None)
    assertEquals(store.trackedEntries, 2)

    store.save("A", Session.SessionData(Map("k" -> "A2")), 10.seconds).unsafeRunSync()
    assertEquals(store.load("A").unsafeRunSync().flatMap(_.get("k")), Some("A2"))
    assertEquals(store.trackedEntries, 2)
  }

  test("InMemorySessionStore: expired entries are swept when a new save arrives at capacity") {
    val now = new AtomicLong(0L)
    val store = new Session.InMemorySessionStore(maxEntries = 2, nanoTime = () => now.get())

    store.save("A", Session.SessionData(Map("k" -> "A")), 10.seconds).unsafeRunSync()
    store.save("B", Session.SessionData(Map("k" -> "B")), 10.seconds).unsafeRunSync()
    now.set(1.second.toNanos)

    store.save("C", Session.SessionData(Map("k" -> "C")), 10.seconds).attempt.unsafeRunSync() match {
      case Result.Failure(HttpError.NetworkError(message, _)) =>
        assert(message.contains("maxEntries"), s"Expected capacity message naming maxEntries, got: $message")
      case other => fail(s"Expected HttpError.NetworkError, got: $other")
    }
    assertEquals(store.trackedEntries, 2)

    now.set(11.seconds.toNanos)
    store.save("C", Session.SessionData(Map("k" -> "C")), 10.seconds).unsafeRunSync()
    assertEquals(store.load("A").unsafeRunSync(), None)
    assertEquals(store.load("B").unsafeRunSync(), None)
    assertEquals(store.load("C").unsafeRunSync().flatMap(_.get("k")), Some("C"))
    assertEquals(store.trackedEntries, 1)
  }

  test("InMemorySessionStore: lazy load expiry frees a slot for a later save") {
    val now = new AtomicLong(0L)
    val store = new Session.InMemorySessionStore(maxEntries = 2, nanoTime = () => now.get())

    store.save("C", Session.SessionData(Map("k" -> "C")), 10.seconds).unsafeRunSync()
    store.save("D", Session.SessionData(Map("k" -> "D")), 5.seconds).unsafeRunSync()
    assertEquals(store.trackedEntries, 2)

    now.set(6.seconds.toNanos)
    assertEquals(store.load("D").unsafeRunSync(), None)
    assertEquals(store.trackedEntries, 1)
    assertEquals(store.load("C").unsafeRunSync().flatMap(_.get("k")), Some("C"))

    store.save("E", Session.SessionData(Map("k" -> "E")), 10.seconds).unsafeRunSync()
    assertEquals(store.load("E").unsafeRunSync().flatMap(_.get("k")), Some("E"))
    assertEquals(store.trackedEntries, 2)
  }

  test("Session validation rejects non-positive maxEntries and non-positive or non-finite maxAge") {
    intercept[IllegalArgumentException](new Session.InMemorySessionStore(maxEntries = 0))
    intercept[IllegalArgumentException](new Session.InMemorySessionStore(maxEntries = -1))
    intercept[IllegalArgumentException](Session.Config(maxAge = 0.seconds))
    intercept[IllegalArgumentException](Session.Config(maxAge = (-1).second))
    intercept[IllegalArgumentException](Session.Config(maxAge = Duration.Inf))
    intercept[IllegalArgumentException](Session.Config(maxAge = Duration.MinusInf))
    intercept[IllegalArgumentException](Session.Config(maxAge = Duration.Undefined))

    val defaultConfig = Session.Config()
    assertEquals(defaultConfig.maxAge, 24.hours)
    defaultConfig.store match {
      case _: Session.InMemorySessionStore => ()
      case other => fail(s"Expected InMemorySessionStore, got $other")
    }
    assertEquals(Session.Config(maxAge = 1.second).maxAge, 1.second)
  }

  test("Session: Session.current is cleared after a successful request") {
    val store = new Session.InMemorySessionStore
    val writer: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      Session.current.getOrElse(fail("Session handle missing")).set("hello", "world")
      Eru.succeed(okResponse)
    }
    val handler = Session.middleware(Session.Config(secure = false, store = store))(writer)
    val response = handler(get("/page")).unsafeRunSync()

    assertEquals(response.status, StatusCode.Ok)
    assert(Session.current.isEmpty, s"Session.current must be cleared: ${Session.current}")
  }

  test("Session: Session.current is cleared after a typed failure") {
    val store = new Session.InMemorySessionStore
    val failing: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      assert(Session.current.isDefined, "Session handle missing")
      Eru.fail(HttpError.NetworkError("typed failure"))
    }
    val handler = Session.middleware(Session.Config(secure = false, store = store))(failing)
    handler(get("/page")).attempt.unsafeRunSync() match {
      case Result.Failure(HttpError.NetworkError(message, _)) => assertEquals(message, "typed failure")
      case other => fail(s"Expected HttpError.NetworkError, got: $other")
    }
    assert(Session.current.isEmpty, s"Session.current must be cleared: ${Session.current}")
  }

  test("Session: Session.current is cleared when handler construction throws") {
    val store = new Session.InMemorySessionStore
    val throwing: Request[Body] => Eru[HttpError, Response[Body]] = _ => sys.error("construction")
    val handler = Session.middleware(Session.Config(secure = false, store = store))(throwing)

    intercept[RuntimeException] {
      val _ = handler(get("/page")).unsafeRunSync()
    }
    assert(Session.current.isEmpty, s"Session.current must be cleared: ${Session.current}")
  }

  test("Session: Session.current is cleared when a defect escapes the handler effect") {
    val store = new Session.InMemorySessionStore
    val defectHandler: Request[Body] => Eru[HttpError, Response[Body]] =
      _ => Eru.defer[HttpError, Response[Body]](sys.error("defect"))
    val handler = Session.middleware(Session.Config(secure = false, store = store))(defectHandler)

    intercept[RuntimeException] {
      val _ = handler(get("/page")).unsafeRunSync()
    }
    assert(Session.current.isEmpty, s"Session.current must be cleared: ${Session.current}")
  }

  test("Session: a store save failure fails the request and clears Session.current") {
    val writer: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      Session.current.getOrElse(fail("Session handle missing")).set("hello", "world")
      Eru.succeed(okResponse)
    }
    val handler = Session.middleware(Session.Config(secure = false, store = saveFailingStore))(writer)
    handler(get("/page")).attempt.unsafeRunSync() match {
      case Result.Failure(HttpError.NetworkError(message, _)) => assertEquals(message, "save failed")
      case other => fail(s"Expected HttpError.NetworkError, got: $other")
    }
    assert(Session.current.isEmpty, s"Session.current must be cleared: ${Session.current}")
  }

  test("Session: a store remove failure fails the request and clears Session.current") {
    val logout: Request[Body] => Eru[HttpError, Response[Body]] = { _ =>
      Session.current.getOrElse(fail("Session handle missing")).invalidate()
      Eru.succeed(okResponse)
    }
    val handler = Session.middleware(Session.Config(secure = false, store = removeFailingStore))(logout)
    handler(get("/page", headerPairs = List("Cookie" -> "sid=known"))).attempt.unsafeRunSync() match {
      case Result.Failure(HttpError.NetworkError(message, _)) => assertEquals(message, "remove failed")
      case other => fail(s"Expected HttpError.NetworkError, got: $other")
    }
    assert(Session.current.isEmpty, s"Session.current must be cleared: ${Session.current}")
  }

  test("Session: a store load failure fails the request without invoking the handler") {
    val invoked = new AtomicBoolean(false)
    val handler = Session.middleware(Session.Config(secure = false, store = loadFailingStore)) { _ =>
      invoked.set(true)
      Eru.succeed(okResponse)
    }
    handler(get("/page", headerPairs = List("Cookie" -> "sid=known"))).attempt.unsafeRunSync() match {
      case Result.Failure(HttpError.NetworkError(message, _)) => assertEquals(message, "load failed")
      case other => fail(s"Expected HttpError.NetworkError, got: $other")
    }
    assert(!invoked.get(), "Handler must not run when the store load fails")
    assert(Session.current.isEmpty, s"Session.current must be cleared: ${Session.current}")
  }
}
