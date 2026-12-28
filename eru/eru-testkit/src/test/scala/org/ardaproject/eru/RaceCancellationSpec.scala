package org.ardaproject.eru

import java.time.Duration
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import org.ardaproject.eru.prelude.*

/** Regression tests for interruption propagation out of `RuntimeBackend.race`.
  *
  * Interrupting a racing fiber, directly or through an outer `timeout`, must interrupt both race
  * participants, including a participant that starts after the interruption and has not yet stored
  * its thread reference. A participant that ignores interruption keeps the cooperative outcome and
  * must not block race completion. The ordering test repeats a fixed iteration count; it covers
  * those repetitions and does not prove the absence of all interruption ordering races.
  */
class RaceCancellationSpec extends munit.FunSuite {

  given runtime: EruRuntime = EruRuntime.create()

  private val orderingIterations = 20

  private def runGuarded(body: => Unit): (Boolean, Option[Throwable]) = {
    val thrown = new AtomicReference[Option[Throwable]](None)
    val t = new Thread(() => {
      try body
      catch { case e: Throwable => thrown.set(Some(e)) }
    })
    t.start()
    t.join(5000L)
    (t.isAlive == false, Option(thrown.get()).flatten)
  }

  private def runGuardedWithResult[A](body: => A): (Boolean, Option[A]) = {
    val box = new AtomicReference[Option[A]](None)
    val finished = runGuarded { box.set(Some(body)) }._1
    (finished, Option(box.get()).flatten)
  }

  private def awaitUntil(maxMillis: Long)(condition: => Boolean): Boolean = {
    val deadline = System.nanoTime() + maxMillis * 1_000_000L
    var satisfied = condition
    while (!satisfied && System.nanoTime() < deadline) {
      Thread.sleep(10L)
      satisfied = condition
    }
    satisfied
  }

  private def slowParticipant(fin: AtomicBoolean, name: String): Eru[Nothing, String] =
    Eru.interruptibleBlocking {
      Thread.sleep(1500L)
      name
    }
      .ensure(Eru.effectTotal(fin.set(true)))

  test("timeout over a race interrupts both participants and runs their finalizers") {
    val aFin = new AtomicBoolean(false)
    val bFin = new AtomicBoolean(false)
    val (finished, result) = runGuardedWithResult {
      slowParticipant(aFin, "a")
        .race(slowParticipant(bFin, "b"))
        .timeout(Duration.ofMillis(100))
        .attempt
        .unsafeRunSync()
    }

    assert(finished, "timeout over race did not return within 5s")
    result match {
      case Some(Result.Failure(_: TimeoutException)) => ()
      case other => fail(s"expected TimeoutException, got: $other")
    }
    val bothRan = awaitUntil(1000L)(aFin.get() && bFin.get())
    assert(bothRan, s"participant finalizers did not run within 1000ms (aFin=${aFin.get()}, bFin=${bFin.get()})")
  }

  test("direct interrupt of a racing fiber interrupts both participants") {
    val aFin = new AtomicBoolean(false)
    val bFin = new AtomicBoolean(false)
    val program = for {
      fiber <- runtime.fork(slowParticipant(aFin, "a").race(slowParticipant(bFin, "b")))
      _ <- runtime.sleep(Duration.ofMillis(50L))
      _ <- fiber.interrupt(InterruptCause.Cancelled())
      _ <- fiber.await
    } yield ()
    val (finished, thrown) = runGuarded { program.unsafeRunSync() }

    assert(finished, "racing fiber did not terminate within 5s after direct interrupt")
    assert(thrown.isEmpty, s"unexpected throwable: ${thrown}")
    val bothRan = awaitUntil(1000L)(aFin.get() && bFin.get())
    assert(bothRan, s"participant finalizers did not run within 1000ms (aFin=${aFin.get()}, bFin=${bFin.get()})")
  }

  test("interrupt before participant thread references are set cancels each participant once it starts") {
    val failures = scala.collection.mutable.ListBuffer.empty[String]

    var iteration = 0
    while (iteration < orderingIterations) {
      val leftStarted = new AtomicBoolean(false)
      val leftPastCheckpoint = new AtomicBoolean(false)
      val leftFin = new AtomicBoolean(false)
      val rightStarted = new AtomicBoolean(false)
      val rightPastCheckpoint = new AtomicBoolean(false)
      val rightFin = new AtomicBoolean(false)

      val left = Eru.interruptibleBlocking {
        leftStarted.set(true)
        Thread.sleep(400L)
        leftPastCheckpoint.set(true)
        "left"
      }
        .ensure(Eru.effectTotal(leftFin.set(true)))
      val right = Eru.interruptibleBlocking {
        rightStarted.set(true)
        Thread.sleep(400L)
        rightPastCheckpoint.set(true)
        "right"
      }
        .ensure(Eru.effectTotal(rightFin.set(true)))

      val program = for {
        fiber <- runtime.fork(runtime.race(left, right))
        _ <- fiber.interrupt(InterruptCause.Cancelled())
        _ <- fiber.await
      } yield ()

      val (finished, thrown) = runGuarded { program.unsafeRunSync() }
      if (!finished) failures += s"iteration $iteration: racing fiber did not terminate within 5s"
      thrown.foreach(t => failures += s"iteration $iteration: unexpected throwable $t")

      awaitUntil(1000L)(leftFin.get() && rightFin.get())
      if (leftPastCheckpoint.get() || rightPastCheckpoint.get()) {
        failures +=
          s"iteration $iteration: participant ran past checkpoint (leftPast=${leftPastCheckpoint.get()}, rightPast=${rightPastCheckpoint.get()}, leftStarted=${leftStarted.get()}, rightStarted=${rightStarted.get()})"
      }
      if (leftStarted.get() && !leftFin.get()) {
        failures += s"iteration $iteration: left participant started but its finalizer did not run within 1000ms"
      }
      if (rightStarted.get() && !rightFin.get()) {
        failures += s"iteration $iteration: right participant started but its finalizer did not run within 1000ms"
      }
      iteration += 1
    }

    assert(failures.isEmpty, failures.mkString("\n"))
  }

  test("normal winner is not blocked by an interruption-ignoring participant") {
    val ignoredFin = new AtomicBoolean(false)
    val ignoring = Eru.interruptibleBlocking {
      try Thread.sleep(1500L)
      catch { case _: InterruptedException => () }
      "ignored"
    }
      .ensure(Eru.effectTotal(ignoredFin.set(true)))
    val winner = Eru.interruptibleBlocking {
      Thread.sleep(20L)
      "winner"
    }

    val t0 = System.nanoTime()
    val (finished, result) = runGuardedWithResult {
      ignoring.race(winner).unsafeRunSync()
    }
    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

    assert(finished, "race did not return within 5s with an interruption-ignoring participant")
    assert(elapsedMs < 1000L, s"race waited ${elapsedMs}ms instead of returning the winner promptly")
    result match {
      case Some(Right("winner")) => ()
      case other => fail(s"expected Right(winner), got: $other")
    }
    val finRan = awaitUntil(1000L)(ignoredFin.get())
    assert(finRan, "interruption-ignoring participant finalizer did not run after receiving the winner's interrupt")
  }

  test("direct interrupt does not wait for interruption-ignoring participants") {
    val leftFin = new AtomicBoolean(false)
    val rightFin = new AtomicBoolean(false)
    val ignoring = (fin: AtomicBoolean) =>
      Eru.interruptibleBlocking {
        try Thread.sleep(1500L)
        catch { case _: InterruptedException => () }
        "ignored"
      }
        .ensure(Eru.effectTotal(fin.set(true)))
    val program = for {
      fiber <- runtime.fork(ignoring(leftFin).race(ignoring(rightFin)))
      _ <- runtime.sleep(Duration.ofMillis(50L))
      _ <- fiber.interrupt(InterruptCause.Cancelled())
      _ <- fiber.await
    } yield ()

    val t0 = System.nanoTime()
    val (finished, thrown) = runGuarded { program.unsafeRunSync() }
    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

    assert(finished, "racing fiber hung while an interruption-ignoring participant continued")
    assert(thrown.isEmpty, s"unexpected throwable: ${thrown}")
    assert(elapsedMs < 1000L, s"racing fiber awaited an interruption-ignoring participant (${elapsedMs}ms)")
  }

  test("timeout over raceAll interrupts all participants") {
    val fins = List.fill(3)(new AtomicBoolean(false))
    val participants = fins.zipWithIndex.map { case (fin, index) =>
      slowParticipant(fin, s"p$index")
    }

    val (finished, result) = runGuardedWithResult {
      runtime.raceAll(participants).timeout(Duration.ofMillis(100)).attempt.unsafeRunSync()
    }

    assert(finished, "timeout over raceAll did not return within 5s")
    result match {
      case Some(Result.Failure(_: TimeoutException)) => ()
      case other => fail(s"expected TimeoutException, got: $other")
    }
    val allRan = awaitUntil(1000L)(fins.forall(_.get()))
    assert(allRan, s"raceAll participant finalizers did not run within 1000ms (fins=${fins.map(_.get())})")
  }
}
