package org.ardaproject.eru

import java.time.Duration
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import org.ardaproject.eru.prelude.*

/** Contracts for `raceAwaitingLoser` and `timeoutAwaitingCleanup`.
  *
  * Return from `raceAwaitingLoser`, and from `timeoutAwaitingCleanup` on timeout expiry, occurs
  * only after the awaited participant's finalizers have run. Error and defect propagation matches
  * `race` and `timeout`.
  *
  * The interruption-ignoring tests use 800 ms participants and accept elapsed values in [600, 1300]
  * ms from the operation start: a non-awaiting race returns near the 50 ms winner, while scheduling
  * jitter on a loaded host is tens of milliseconds, so the 200 ms lower and 500 ms upper tolerances
  * distinguish awaiting from not awaiting without making normal-load runs flaky. Each guarded call
  * runs on a separate thread joined for 5000 ms. These tests cover the stated repetitions and
  * bounds and do not prove the absence of all scheduling races.
  */
class RaceAwaitingLoserSpec extends munit.FunSuite {

  given runtime: EruRuntime = EruRuntime.create()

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

  private def slowParticipant(fin: AtomicBoolean, name: String): Eru[Nothing, String] =
    Eru.interruptibleBlocking {
      Thread.sleep(1500L)
      name
    }
      .ensure(Eru.effectTotal(fin.set(true)))

  private def ignoringInterruptsFor(millis: Long): Eru[Nothing, Unit] =
    Eru.interruptibleBlocking {
      val deadline = System.nanoTime() + millis * 1_000_000L
      while (System.nanoTime() < deadline) {
        try Thread.sleep(10L)
        catch { case _: InterruptedException => () }
      }
    }

  private def ignoringParticipant(millis: Long, fin: AtomicBoolean, value: String): Eru[Nothing, String] =
    ignoringInterruptsFor(millis)
      .map(_ => value)
      .ensure(Eru.effectTotal(fin.set(true)))

  test("raceAwaitingLoser waits for an interruptible loser's finalizer") {
    val slowFin = new AtomicBoolean(false)
    val past = new AtomicBoolean(false)
    val fast = Eru.interruptibleBlocking {
      Thread.sleep(20L)
      "fast"
    }
    val slow = Eru.interruptibleBlocking {
      Thread.sleep(1500L)
      past.set(true)
      "slow"
    }
      .ensure(Eru.effectTotal(slowFin.set(true)))

    val (finished, observed) = runGuardedWithResult {
      val t0 = System.nanoTime()
      val result = fast.raceAwaitingLoser(slow).unsafeRunSync()
      val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
      (result, elapsedMs, slowFin.get(), past.get())
    }

    assert(finished, "raceAwaitingLoser did not return within 5s")
    observed match {
      case Some((result, elapsedMs, finAtReturn, pastCheckpoint)) =>
        assertEquals(result, Left("fast"))
        assert(finAtReturn, "loser finalizer had not run when raceAwaitingLoser returned")
        assert(!pastCheckpoint, "loser body ran past the interruption checkpoint")
        assert(elapsedMs < 1000L, s"raceAwaitingLoser took ${elapsedMs}ms, expected under 1000ms")
      case None => fail("raceAwaitingLoser produced no result")
    }
  }

  test("raceAwaitingLoser waits for an interruption-ignoring loser to finish") {
    val loserFin = new AtomicBoolean(false)
    val winner = Eru.interruptibleBlocking {
      Thread.sleep(50L)
      "win"
    }
    val loser = ignoringParticipant(800L, loserFin, "lose")

    val (finished, observed) = runGuardedWithResult {
      val t0 = System.nanoTime()
      val result = loser.raceAwaitingLoser(winner).unsafeRunSync()
      val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
      (result, elapsedMs, loserFin.get())
    }

    assert(finished, "raceAwaitingLoser did not return within 5s with an interruption-ignoring loser")
    observed match {
      case Some((result, elapsedMs, finAtReturn)) =>
        assertEquals(result, Right("win"))
        assert(finAtReturn, "interruption-ignoring loser finalizer had not run at return")
        assert(
          elapsedMs >= 600L && elapsedMs <= 1300L,
          s"expected return in [600, 1300]ms for an 800ms loser, took ${elapsedMs}ms"
        )
      case None => fail("raceAwaitingLoser produced no result")
    }
  }

  test("timeoutAwaitingCleanup waits for an interruptible timed-out computation's finalizer") {
    val fin = new AtomicBoolean(false)
    val slow = Eru.interruptibleBlocking {
      Thread.sleep(1500L)
      "slow"
    }
      .ensure(Eru.effectTotal(fin.set(true)))

    val (finished, observed) = runGuardedWithResult {
      val t0 = System.nanoTime()
      val outcome = slow.timeoutAwaitingCleanup(Duration.ofMillis(100)).attempt.unsafeRunSync()
      val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
      (outcome, elapsedMs, fin.get())
    }

    assert(finished, "timeoutAwaitingCleanup did not return within 5s")
    observed match {
      case Some((outcome, elapsedMs, finAtReturn)) =>
        outcome match {
          case Result.Failure(_: TimeoutException) => ()
          case other => fail(s"expected Result.Failure(TimeoutException), got $other")
        }
        assert(finAtReturn, "timed-out computation finalizer had not run at return")
        assert(elapsedMs < 1000L, s"timeoutAwaitingCleanup took ${elapsedMs}ms, expected under 1000ms")
      case None => fail("timeoutAwaitingCleanup produced no result")
    }
  }

  test("timeoutAwaitingCleanup waits for an interruption-ignoring computation to finish") {
    val fin = new AtomicBoolean(false)
    val computation = ignoringParticipant(800L, fin, "done")

    val (finished, observed) = runGuardedWithResult {
      val t0 = System.nanoTime()
      val outcome = computation.timeoutAwaitingCleanup(Duration.ofMillis(100)).attempt.unsafeRunSync()
      val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
      (outcome, elapsedMs, fin.get())
    }

    assert(finished, "timeoutAwaitingCleanup did not return within 5s with an interruption-ignoring computation")
    observed match {
      case Some((outcome, elapsedMs, finAtReturn)) =>
        outcome match {
          case Result.Failure(_: TimeoutException) => ()
          case other => fail(s"expected Result.Failure(TimeoutException), got $other")
        }
        assert(finAtReturn, "interruption-ignoring computation finalizer had not run at return")
        assert(
          elapsedMs >= 600L && elapsedMs <= 1300L,
          s"expected return in [600, 1300]ms for an 800ms computation, took ${elapsedMs}ms"
        )
      case None => fail("timeoutAwaitingCleanup produced no result")
    }
  }

  test("timeoutAwaitingCleanup returns fast computations without waiting for the timeout") {
    val (finished, observed) = runGuardedWithResult {
      val t0 = System.nanoTime()
      val fastOutcome = Eru.interruptibleBlocking {
        Thread.sleep(20L)
        42
      }
        .timeoutAwaitingCleanup(Duration.ofMillis(1500))
        .attempt
        .unsafeRunSync()
      val fastElapsedMs = (System.nanoTime() - t0) / 1_000_000L

      val t1 = System.nanoTime()
      val pureOutcome = Eru
        .succeed(42)
        .timeoutAwaitingCleanup(Duration.ofMillis(1500))
        .attempt
        .unsafeRunSync()
      val pureElapsedMs = (System.nanoTime() - t1) / 1_000_000L

      (fastOutcome, fastElapsedMs, pureOutcome, pureElapsedMs)
    }

    assert(finished, "timeoutAwaitingCleanup did not return within 5s for fast computations")
    observed match {
      case Some((fastOutcome, fastElapsedMs, pureOutcome, pureElapsedMs)) =>
        assertEquals(fastOutcome, Result.Success(42))
        assert(
          fastElapsedMs < 1000L,
          s"fast computation waited ${fastElapsedMs}ms instead of returning promptly"
        )
        assertEquals(pureOutcome, Result.Success(42))
        assert(pureElapsedMs < 500L, s"pure computation waited ${pureElapsedMs}ms")
      case None => fail("timeoutAwaitingCleanup produced no result for fast computations")
    }
  }

  test("raceAwaitingLoser propagates a winning typed Throwable through attempt, ensure, and mapError") {
    val boom = new RuntimeException("boom")
    val ensureFlag = new AtomicBoolean(false)
    val slowFin = new AtomicBoolean(false)
    val slow = slowParticipant(slowFin, "slow")

    val (finished, observed) = runGuardedWithResult {
      val pureResult = Eru
        .fail[Throwable](boom)
        .raceAwaitingLoser(slow)
        .ensure(Eru.effectTotal(ensureFlag.set(true)))
        .attempt
        .unsafeRunSync()
      val mapped = Eru
        .fail[Throwable](boom)
        .raceAwaitingLoser(slow)
        .mapError(_ => "handled")
        .attempt
        .unsafeRunSync()

      val nonPureFin = new AtomicBoolean(false)
      val nonPureSlow = slowParticipant(nonPureFin, "slow")
      val nonPureResult = Eru
        .effect[Int](throw boom)
        .raceAwaitingLoser(nonPureSlow)
        .attempt
        .unsafeRunSync()
      (pureResult, mapped, nonPureResult, nonPureFin.get(), ensureFlag.get())
    }

    assert(finished, "raceAwaitingLoser did not return within 5s for a typed Throwable winner")
    observed match {
      case Some((pureResult, mapped, nonPureResult, nonPureFinAtReturn, ensureAtReturn)) =>
        assertEquals(pureResult, Result.Failure(boom))
        assertEquals(mapped, Result.Failure("handled"))
        assertEquals(nonPureResult, Result.Failure(boom))
        assert(nonPureFinAtReturn, "loser finalizer had not run at return for a typed failure winner")
        assert(ensureAtReturn, "ensure did not observe the raced typed Throwable failure")
      case None => fail("raceAwaitingLoser produced no result")
    }
  }

  test("raceAwaitingLoser rethrows a winning defect and runs outer ensure") {
    val boom = new RuntimeException("boom")
    val ensureFlag = new AtomicBoolean(false)
    val loserFin = new AtomicBoolean(false)
    val loser = slowParticipant(loserFin, "slow")

    val (finished, observed) = runGuardedWithResult {
      val thrownByBoundary = intercept[RuntimeException](
        Eru
          .defect[Int](boom)
          .raceAwaitingLoser(loser)
          .ensure(Eru.effectTotal(ensureFlag.set(true)))
          .attempt
          .unsafeRunSync()
      )
      (thrownByBoundary, ensureFlag.get(), loserFin.get())
    }

    assert(finished, "raceAwaitingLoser did not return within 5s for a defect winner")
    observed match {
      case Some((thrownByBoundary, ensureAtReturn, loserFinAtReturn)) =>
        assert(thrownByBoundary eq boom, s"attempt must not catch the raced defect, got $thrownByBoundary")
        assert(ensureAtReturn, "outer ensure must run when raceAwaitingLoser terminates with a defect")
        assert(loserFinAtReturn, "loser finalizer had not run at return for a defect winner")
      case None => fail("raceAwaitingLoser produced no result")
    }
  }

  test("raceAwaitingLoser returns the winner when the loser fails with a typed Throwable") {
    val boom = new RuntimeException("boom")
    val loserFin = new AtomicBoolean(false)
    val winner = Eru.interruptibleBlocking {
      Thread.sleep(20L)
      "winner"
    }
    val loser = ignoringInterruptsFor(1500L)
      .flatMap(_ => Eru.fail[Throwable](boom))
      .ensure(Eru.effectTotal(loserFin.set(true)))

    val (finished, observed) = runGuardedWithResult {
      val result = winner.raceAwaitingLoser(loser).unsafeRunSync()
      (result, loserFin.get())
    }

    assert(finished, "raceAwaitingLoser did not return within 5s with a failing loser")
    observed match {
      case Some((result, loserFinAtReturn)) =>
        assertEquals(result, Left("winner"))
        assert(loserFinAtReturn, "loser finalizer had not run at return")
      case None => fail("raceAwaitingLoser produced no result")
    }
  }

  test("raceAwaitingLoser returns the winner when the loser defects") {
    val boom = new RuntimeException("boom")
    val loserFin = new AtomicBoolean(false)
    val winner = Eru.interruptibleBlocking {
      Thread.sleep(20L)
      "winner"
    }
    val loser = ignoringInterruptsFor(1500L)
      .flatMap(_ => Eru.defect[Nothing](boom))
      .ensure(Eru.effectTotal(loserFin.set(true)))

    val (finished, observed) = runGuardedWithResult {
      val result = winner.raceAwaitingLoser(loser).unsafeRunSync()
      (result, loserFin.get())
    }

    assert(finished, "raceAwaitingLoser did not return within 5s with a defect loser")
    observed match {
      case Some((result, loserFinAtReturn)) =>
        assertEquals(result, Left("winner"))
        assert(loserFinAtReturn, "loser finalizer had not run at return")
      case None => fail("raceAwaitingLoser produced no result")
    }
  }

  test("timeoutAwaitingCleanup propagates a typed Throwable instead of TimeoutException") {
    val boom = new RuntimeException("boom")
    val ensureFlag = new AtomicBoolean(false)
    val failingFin = new AtomicBoolean(false)
    val failing = Eru
      .effect[Int](throw boom)
      .ensure(Eru.effectTotal(failingFin.set(true)))

    val (finished, observed) = runGuardedWithResult {
      val pureResult = Eru
        .fail[Throwable](boom)
        .timeoutAwaitingCleanup(Duration.ofSeconds(1))
        .ensure(Eru.effectTotal(ensureFlag.set(true)))
        .attempt
        .unsafeRunSync()
      val mapped = Eru
        .fail[Throwable](boom)
        .timeoutAwaitingCleanup(Duration.ofSeconds(1))
        .mapError(_ => "handled")
        .attempt
        .unsafeRunSync()
      val nonPureResult = failing
        .timeoutAwaitingCleanup(Duration.ofSeconds(1))
        .attempt
        .unsafeRunSync()
      (pureResult, mapped, nonPureResult, failingFin.get(), ensureFlag.get())
    }

    assert(finished, "timeoutAwaitingCleanup did not return within 5s for a typed Throwable")
    observed match {
      case Some((pureResult, mapped, nonPureResult, failingFinAtReturn, ensureAtReturn)) =>
        assertEquals(pureResult, Result.Failure(boom))
        assertEquals(mapped, Result.Failure("handled"))
        assertEquals(nonPureResult, Result.Failure(boom))
        assert(failingFinAtReturn, "computation finalizer had not run at return for a typed failure")
        assert(ensureAtReturn, "ensure did not observe the timed-out computation's typed Throwable")
      case None => fail("timeoutAwaitingCleanup produced no result")
    }
  }

  test("timeoutAwaitingCleanup rethrows a computation defect instead of TimeoutException") {
    val boom = new RuntimeException("boom")
    val ensureFlag = new AtomicBoolean(false)

    val (finished, observed) = runGuardedWithResult {
      val thrownByBoundary = intercept[RuntimeException](
        Eru
          .defect[Int](boom)
          .timeoutAwaitingCleanup(Duration.ofSeconds(1))
          .ensure(Eru.effectTotal(ensureFlag.set(true)))
          .attempt
          .unsafeRunSync()
      )
      (thrownByBoundary, ensureFlag.get())
    }

    assert(finished, "timeoutAwaitingCleanup did not return within 5s for a defect computation")
    observed match {
      case Some((thrownByBoundary, ensureAtReturn)) =>
        assert(thrownByBoundary eq boom, s"attempt must not catch the computation defect, got $thrownByBoundary")
        assert(ensureAtReturn, "outer ensure must run when timeoutAwaitingCleanup terminates with a defect")
      case None => fail("timeoutAwaitingCleanup produced no result")
    }
  }

  test("direct interrupt of the fiber running raceAwaitingLoser awaits both finalizers") {
    val aFin = new AtomicBoolean(false)
    val bFin = new AtomicBoolean(false)

    val (finished, observed) = runGuardedWithResult {
      val t0 = System.nanoTime()
      val program = for {
        fiber <- runtime.fork(slowParticipant(aFin, "a").raceAwaitingLoser(slowParticipant(bFin, "b")))
        _ <- runtime.sleep(Duration.ofMillis(50L))
        _ <- fiber.interrupt(InterruptCause.Cancelled())
        exit <- fiber.await
      } yield (exit, aFin.get(), bFin.get(), (System.nanoTime() - t0) / 1_000_000L)
      program.unsafeRunSync()
    }

    assert(finished, "fiber running raceAwaitingLoser did not terminate within 5s after direct interrupt")
    observed match {
      case Some((exit, aFinAtReturn, bFinAtReturn, elapsedMs)) =>
        exit match {
          case Exit.Interrupt(_, _) => ()
          case other => fail(s"expected Exit.Interrupt, got $other")
        }
        assert(
          aFinAtReturn && bFinAtReturn,
          s"finalizers not run at completion (aFin=$aFinAtReturn, bFin=$bFinAtReturn)"
        )
        assert(elapsedMs < 1000L, s"interrupted awaiting race took ${elapsedMs}ms, expected under 1000ms")
      case None => fail("fiber running raceAwaitingLoser produced no result")
    }
  }

  test("direct interrupt of the fiber running raceAwaitingLoser waits for an interruption-ignoring participant") {
    val ignoreFin = new AtomicBoolean(false)
    val interruptibleFin = new AtomicBoolean(false)
    val ignoring = ignoringParticipant(800L, ignoreFin, "ignored")
    val interruptible = slowParticipant(interruptibleFin, "other")

    val (finished, observed) = runGuardedWithResult {
      val t0 = System.nanoTime()
      val program = for {
        fiber <- runtime.fork(ignoring.raceAwaitingLoser(interruptible))
        _ <- runtime.sleep(Duration.ofMillis(50L))
        _ <- fiber.interrupt(InterruptCause.Cancelled())
        exit <- fiber.await
      } yield (exit, ignoreFin.get(), interruptibleFin.get(), (System.nanoTime() - t0) / 1_000_000L)
      program.unsafeRunSync()
    }

    assert(
      finished,
      "fiber running raceAwaitingLoser did not terminate within 5s with an interruption-ignoring participant"
    )
    observed match {
      case Some((exit, ignoreFinAtReturn, interruptibleFinAtReturn, elapsedMs)) =>
        exit match {
          case Exit.Interrupt(_, _) => ()
          case other => fail(s"expected Exit.Interrupt, got $other")
        }
        assert(
          ignoreFinAtReturn && interruptibleFinAtReturn,
          s"finalizers not run at completion (ignoreFin=$ignoreFinAtReturn, interruptibleFin=$interruptibleFinAtReturn)"
        )
        assert(
          elapsedMs >= 600L && elapsedMs <= 1300L,
          s"expected return in [600, 1300]ms for an 800ms ignoring participant, took ${elapsedMs}ms"
        )
      case None => fail("fiber running raceAwaitingLoser produced no result")
    }
  }
}
