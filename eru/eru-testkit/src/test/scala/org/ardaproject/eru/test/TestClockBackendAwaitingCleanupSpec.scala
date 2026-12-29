package org.ardaproject.eru.test

import java.time.{Duration, Instant}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeoutException}

import org.ardaproject.eru.*
import org.ardaproject.eru.prelude.*

/** Logical-clock contracts for `TestClockBackend.raceAwaitingLoser` and
  * `TestClockBackend.timeoutAwaitingCleanup`.
  *
  * Outcomes of logical-clock races and timeouts are decided by clock advancement. Real-time
  * participants are used only for the interruption-ignoring and late-failure cases. Those cases use
  * guarded workers and bounded polling; they cover the stated repetitions and bounds and do not
  * prove the absence of all scheduling races.
  */
final class TestClockBackendAwaitingCleanupSpec extends munit.FunSuite {

  /** Creates a backend with a fixed logical start time and releases its executor after the body. */
  private def withBackend[A](body: (TestClock, EruRuntime) => A): A = {
    val clock = TestClock.create(Instant.parse("2026-01-01T00:00:00Z"))
    val runtime = EruRuntime.withBackend(TestClockBackend(clock))
    try body(clock, runtime)
    finally {
      val _ = clock.completeAll
      runtime.cleanup()
    }
  }

  /** Waits up to 2 seconds for the clock to hold `count` scheduled callbacks. */
  private def awaitScheduled(clock: TestClock, count: Int): Unit = {
    var spins = 0
    while (clock.pendingCount != count && spins < 2000) {
      Thread.sleep(1L)
      spins += 1
    }
    assertEquals(clock.pendingCount, count, s"expected $count scheduled callbacks")
  }

  /** Runs a body on a separate thread and fails if it does not finish within 5 seconds. */
  private def runGuarded[A](body: => A): A = {
    val result = new AtomicReference[Option[Either[Throwable, A]]](None)
    val worker = new Thread(() => {
      val outcome =
        try Right(body)
        catch { case t: Throwable => Left(t) }
      result.set(Some(outcome))
    })
    worker.start()
    worker.join(5000L)
    if (worker.isAlive) {
      worker.interrupt()
      fail("operation did not terminate within 5000 ms")
    }
    result.get() match {
      case Some(Right(value)) => value
      case Some(Left(t)) => throw t
      case None => fail("worker completed without recording a result")
    }
  }

  /** Polls a condition until it becomes true or the bounded timeout expires. */
  private def awaitCondition(timeoutMs: Long, message: String)(condition: => Boolean): Unit = {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (!condition && System.nanoTime() < deadline) {
      Thread.sleep(1L)
    }
    assert(condition, message)
  }

  /** Fails unless the fiber is still in the active state. */
  private def assertFiberActive[E, A](fiber: Fiber[E, A]): Unit =
    fiber match {
      case uf: UnifiedFiber[?, ?] =>
        uf.currentState match {
          case UnifiedFiberState.Active(_, _, _, _, _, _) => ()
          case UnifiedFiberState.Completed(exit) =>
            fail(s"expected the fiber to remain active, got completed with $exit")
        }
      case other => fail(s"unexpected fiber type: $other")
    }

  /** Polls another fiber for its exit outcome. */
  private def awaitExit[E, A](fiber: Fiber[E, A]): Exit[E, A] =
    fiber.await.unsafeRunSync()

  /** Runs a real-time loop that swallows interruption until a fixed deadline elapses. */
  private def ignoreInterruptsFor(millis: Long): Eru[Nothing, Unit] =
    Eru.interruptibleBlocking {
      val deadline = System.nanoTime() + millis * 1_000_000L
      while (System.nanoTime() < deadline) {
        try Thread.sleep(10L)
        catch { case _: InterruptedException => () }
      }
    }

  /** Waits until cancellation interrupts the participant, then fails or defects. */
  private def failAfterCancellation(boom: Throwable, fin: AtomicBoolean, defect: Boolean): Eru[Throwable, String] = {
    val cancelled = Eru.interruptibleBlocking {
      val latch = new CountDownLatch(1)
      try {
        latch.await()
        ()
      } catch {
        case _: InterruptedException => ()
      }
    }
    val outcome: Eru[Throwable, String] =
      if (defect) Eru.defect[String](boom)
      else Eru.fail[Throwable](boom)
    cancelled
      .flatMap(_ => outcome)
      .ensure(Eru.effectTotal(fin.set(true)))
  }

  /** Counts every interruption while waiting for a release latch, then returns a loser value. */
  private def interruptCountingParticipant(
    interrupts: AtomicInteger,
    release: CountDownLatch,
    fin: AtomicBoolean
  ): Eru[Nothing, String] =
    Eru.interruptibleBlocking {
      var released = false
      while (!released) {
        try {
          release.await()
          released = true
        } catch {
          case _: InterruptedException =>
            val _ = interrupts.incrementAndGet()
        }
      }
    }
      .map(_ => "loser")
      .ensure(Eru.effectTotal(fin.set(true)))

  test("raceAwaitingLoser waits for the logical loser finalizer in both orientations") {
    def runOrientation(
      leftSeconds: Long,
      rightSeconds: Long,
      expected: Either[String, String]
    ): Unit =
      withBackend { (clock, runtime) =>
        val leftFin = new AtomicBoolean(false)
        val rightFin = new AtomicBoolean(false)
        val left = runtime
          .sleep(Duration.ofSeconds(leftSeconds))
          .map(_ => "left")
          .ensure(Eru.effectTotal(leftFin.set(true)))
        val right = runtime
          .sleep(Duration.ofSeconds(rightSeconds))
          .map(_ => "right")
          .ensure(Eru.effectTotal(rightFin.set(true)))

        val observed = runGuarded {
          val fiber = runtime.fork(runtime.raceAwaitingLoser(left, right)).unsafeRunSync()
          awaitScheduled(clock, 2)
          assertEquals(clock.pendingCount, 2)
          assertFiberActive(fiber)
          val t0 = System.nanoTime()
          clock.advance(Duration.ofSeconds(1))
          val exit = awaitExit(fiber)
          val wallMs = (System.nanoTime() - t0) / 1_000_000L
          (exit, wallMs, leftFin.get(), rightFin.get(), clock.pendingCount)
        }

        observed match {
          case (Exit.Success(value), wallMs, leftFinAtReturn, rightFinAtReturn, pending) =>
            assertEquals(value, expected)
            assert(leftFinAtReturn, "left finalizer had not run when raceAwaitingLoser returned")
            assert(rightFinAtReturn, "right finalizer had not run when raceAwaitingLoser returned")
            assertEquals(pending, 0)
            assert(wallMs < 1000L, s"raceAwaitingLoser took ${wallMs}ms from advance to return")
          case other => fail(s"expected the logical winner $expected, got $other")
        }
      }

    runOrientation(1L, 5L, Left("left"))
    runOrientation(5L, 1L, Right("right"))
  }

  test("raceAwaitingLoser lets an immediate non-pure winner win without advancing the clock in both orientations") {
    def runOrientation(leftWinner: Boolean): Unit =
      withBackend { (clock, runtime) =>
        val start = clock.currentTime
        val loserFin = new AtomicBoolean(false)
        val loser = runtime
          .sleep(Duration.ofSeconds(5))
          .map(_ => "loser")
          .ensure(Eru.effectTotal(loserFin.set(true)))
        val winner = Eru.effect { "winner" }

        val observed = runGuarded {
          val t0 = System.nanoTime()
          val result =
            if leftWinner then runtime.raceAwaitingLoser(winner, loser).unsafeRunSync()
            else runtime.raceAwaitingLoser(loser, winner).unsafeRunSync()
          val wallMs = (System.nanoTime() - t0) / 1_000_000L
          (result, wallMs)
        }

        assertEquals(observed._1, if leftWinner then Left("winner") else Right("winner"))
        assert(loserFin.get(), "loser finalizer had not run when raceAwaitingLoser returned")
        assertEquals(clock.currentTime, start)
        assertEquals(clock.pendingCount, 0)
        assert(observed._2 < 1000L, s"raceAwaitingLoser took ${observed._2}ms without clock advancement")
      }

    runOrientation(leftWinner = true)
    runOrientation(leftWinner = false)
  }

  test("raceAwaitingLoser pure-value fast path does not run the loser") {
    withBackend { (clock, runtime) =>
      val start = clock.currentTime
      val leftRan = new AtomicBoolean(false)
      val leftLoser = Eru.effect {
        leftRan.set(true)
        "left"
      }
        .flatMap(_ => runtime.sleep(Duration.ofSeconds(1)).map(_ => "left"))
      val leftResult = runtime.raceAwaitingLoser(Eru.succeed("v"), leftLoser).unsafeRunSync()
      assertEquals(leftResult, Left("v"))
      assert(!leftRan.get(), "the pure fast path must not start the other participant")
      assertEquals(clock.pendingCount, 0)
      assertEquals(clock.currentTime, start)

      val rightRan = new AtomicBoolean(false)
      val rightLoser = Eru.effect {
        rightRan.set(true)
        "right"
      }
        .flatMap(_ => runtime.sleep(Duration.ofSeconds(1)).map(_ => "right"))
      val rightResult = runtime.raceAwaitingLoser(rightLoser, Eru.succeed("v")).unsafeRunSync()
      assertEquals(rightResult, Right("v"))
      assert(!rightRan.get(), "the pure fast path must not start the other participant")
      assertEquals(clock.pendingCount, 0)
      assertEquals(clock.currentTime, start)
    }
  }

  test("timeoutAwaitingCleanup fires at the logical deadline after awaiting the timed-out finalizer") {
    withBackend { (clock, runtime) =>
      val fin = new AtomicBoolean(false)
      val effect = runtime
        .sleep(Duration.ofSeconds(10))
        .map(_ => "late")
        .ensure(Eru.effectTotal(fin.set(true)))

      val observed = runGuarded {
        val fiber = runtime.fork(runtime.timeoutAwaitingCleanup(Duration.ofSeconds(5))(effect)).unsafeRunSync()
        awaitScheduled(clock, 2)
        assertEquals(clock.pendingCount, 2)
        assertFiberActive(fiber)
        clock.advance(Duration.ofSeconds(4))
        assertEquals(clock.pendingCount, 2)
        assertFiberActive(fiber)
        val t0 = System.nanoTime()
        clock.advance(Duration.ofSeconds(1))
        val exit = awaitExit(fiber)
        val wallMs = (System.nanoTime() - t0) / 1_000_000L
        (exit, wallMs, fin.get(), clock.pendingCount)
      }

      observed match {
        case (Exit.Failure(_: TimeoutException), wallMs, finAtReturn, pending) =>
          assert(finAtReturn, "timed-out effect finalizer had not run when timeoutAwaitingCleanup returned")
          assertEquals(pending, 0)
          assert(wallMs < 1000L, s"timeoutAwaitingCleanup took ${wallMs}ms from advance to return")
        case (Exit.Die(_: TimeoutException), wallMs, finAtReturn, pending) =>
          assert(finAtReturn, "timed-out effect finalizer had not run when timeoutAwaitingCleanup returned")
          assertEquals(pending, 0)
          assert(wallMs < 1000L, s"timeoutAwaitingCleanup took ${wallMs}ms from advance to return")
        case other => fail(s"expected a TimeoutException outcome at the deadline, got $other")
      }
    }
  }

  test("timeoutAwaitingCleanup lets pure and immediate non-pure effects win without advancing the clock") {
    withBackend { (clock, runtime) =>
      val start = clock.currentTime
      val pureResult = runtime.timeoutAwaitingCleanup(Duration.ofSeconds(5))(Eru.succeed(42)).unsafeRunSync()
      assertEquals(pureResult, 42)
      assertEquals(clock.currentTime, start)
      assertEquals(clock.pendingCount, 0)

      val observed = runGuarded {
        val t0 = System.nanoTime()
        val nonPureResult = runtime.timeoutAwaitingCleanup(Duration.ofSeconds(5))(Eru.effect { 42 }).unsafeRunSync()
        val wallMs = (System.nanoTime() - t0) / 1_000_000L
        (nonPureResult, wallMs)
      }

      assertEquals(observed._1, 42)
      assertEquals(clock.currentTime, start)
      assertEquals(clock.pendingCount, 0)
      assert(observed._2 < 1000L, s"timeoutAwaitingCleanup took ${observed._2}ms for an immediate effect")
    }
  }

  test("timeout and timeoutAwaitingCleanup reject zero and negative durations without running the effect") {
    withBackend { (clock, runtime) =>
      val start = clock.currentTime
      List(Duration.ZERO, Duration.ofMillis(-1L)).foreach { duration =>
        val timeoutRan = new AtomicBoolean(false)
        val timeoutOutcome = runtime
          .timeout(duration)(Eru.effect { timeoutRan.set(true); 1 })
          .attempt
          .unsafeRunSync()
        timeoutOutcome match {
          case Result.Failure(_: TimeoutException) => ()
          case other => fail(s"timeout($duration) expected TimeoutException, got $other")
        }
        assert(!timeoutRan.get(), s"timeout($duration) ran the effect")
        assertEquals(clock.pendingCount, 0)
        assertEquals(clock.currentTime, start)

        val awaitingRan = new AtomicBoolean(false)
        val awaitingOutcome = runtime
          .timeoutAwaitingCleanup(duration)(Eru.effect { awaitingRan.set(true); 1 })
          .attempt
          .unsafeRunSync()
        awaitingOutcome match {
          case Result.Failure(_: TimeoutException) => ()
          case other => fail(s"timeoutAwaitingCleanup($duration) expected TimeoutException, got $other")
        }
        assert(!awaitingRan.get(), s"timeoutAwaitingCleanup($duration) ran the effect")
        assertEquals(clock.pendingCount, 0)
        assertEquals(clock.currentTime, start)
      }
    }
  }

  test("direct interruption of raceAwaitingLoser and timeoutAwaitingCleanup awaits logical finalizers") {
    withBackend { (clock, runtime) =>
      def assertRaceInterrupt(): Unit = {
        val observed = runGuarded {
          val finA = new AtomicBoolean(false)
          val finB = new AtomicBoolean(false)
          val effect = runtime.raceAwaitingLoser(
            runtime.sleep(Duration.ofSeconds(10)).ensure(Eru.effectTotal(finA.set(true))),
            runtime.sleep(Duration.ofSeconds(10)).ensure(Eru.effectTotal(finB.set(true)))
          )
          val fiber = runtime.fork(effect).unsafeRunSync()
          awaitScheduled(clock, 2)
          assertEquals(clock.pendingCount, 2)
          assertFiberActive(fiber)
          val t0 = System.nanoTime()
          fiber.interrupt(InterruptCause.Cancelled()).unsafeRunSync()
          val exit = awaitExit(fiber)
          val wallMs = (System.nanoTime() - t0) / 1_000_000L
          (exit, finA.get(), finB.get(), clock.pendingCount, wallMs)
        }

        observed match {
          case (Exit.Interrupt(_, _), finAtA, finAtB, pending, wallMs) =>
            assert(finAtA && finAtB, s"finalizers not run at interruption (a=$finAtA, b=$finAtB)")
            assertEquals(pending, 0)
            assert(wallMs < 1000L, s"interrupted raceAwaitingLoser took ${wallMs}ms")
          case other => fail(s"expected Exit.Interrupt, got $other")
        }
      }

      def assertTimeoutInterrupt(): Unit = {
        val observed = runGuarded {
          val fin = new AtomicBoolean(false)
          val effect = runtime.timeoutAwaitingCleanup(Duration.ofSeconds(5))(
            runtime.sleep(Duration.ofSeconds(10)).ensure(Eru.effectTotal(fin.set(true)))
          )
          val fiber = runtime.fork(effect).unsafeRunSync()
          awaitScheduled(clock, 2)
          assertEquals(clock.pendingCount, 2)
          assertFiberActive(fiber)
          val t0 = System.nanoTime()
          fiber.interrupt(InterruptCause.Cancelled()).unsafeRunSync()
          val exit = awaitExit(fiber)
          val wallMs = (System.nanoTime() - t0) / 1_000_000L
          (exit, fin.get(), clock.pendingCount, wallMs)
        }

        observed match {
          case (Exit.Interrupt(_, _), finAtReturn, pending, wallMs) =>
            assert(finAtReturn, "timed effect finalizer had not run at interruption")
            assertEquals(pending, 0)
            assert(wallMs < 1000L, s"interrupted timeoutAwaitingCleanup took ${wallMs}ms")
          case other => fail(s"expected Exit.Interrupt, got $other")
        }
      }

      assertRaceInterrupt()
      assertTimeoutInterrupt()
    }
  }

  test("early thread interruption of raceAwaitingLoser completes cleanup and fails with interruption") {
    withBackend { (clock, runtime) =>
      val finA = new AtomicBoolean(false)
      val finB = new AtomicBoolean(false)
      val outcome = new AtomicReference[Option[Either[Throwable, Either[Unit, Unit]]]](None)
      val effect = runtime.raceAwaitingLoser(
        runtime.sleep(Duration.ofSeconds(10)).ensure(Eru.effectTotal(finA.set(true))),
        runtime.sleep(Duration.ofSeconds(10)).ensure(Eru.effectTotal(finB.set(true)))
      )
      val worker = new Thread(() => {
        val result =
          try Right(effect.unsafeRunSync())
          catch { case t: Throwable => Left(t) }
        outcome.set(Some(result))
      })
      worker.start()
      worker.interrupt()
      worker.join(5000L)

      assert(!worker.isAlive, "early-interrupted raceAwaitingLoser did not terminate within 5000 ms")
      assert(finA.get() && finB.get(), s"finalizers not run at early interruption (a=${finA.get()}, b=${finB.get()})")
      assertEquals(clock.pendingCount, 0)
      outcome.get() match {
        case Some(Left(_: InterruptedException)) => ()
        case Some(Left(other)) => fail(s"expected InterruptedException, got $other")
        case Some(Right(value)) => fail(s"expected interruption, got a winner value $value")
        case None => fail("early-interrupted worker completed without an outcome")
      }
    }
  }

  test("raceAwaitingLoser waits for an 800ms interruption-ignoring loser") {
    withBackend { (_, runtime) =>
      val loserFin = new AtomicBoolean(false)
      val observed = runGuarded {
        val winner = Eru.effect { "win" }
        val loser = ignoreInterruptsFor(800L)
          .map(_ => "lose")
          .ensure(Eru.effectTotal(loserFin.set(true)))
        val t0 = System.nanoTime()
        val result = runtime.raceAwaitingLoser(winner, loser).unsafeRunSync()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        (result, elapsedMs, loserFin.get())
      }

      assertEquals(observed._1, Left("win"))
      assert(observed._3, "interruption-ignoring loser finalizer had not run at return")
      assert(
        observed._2 >= 600L && observed._2 <= 1300L,
        s"expected return in [600, 1300]ms for an 800ms loser, took ${observed._2}ms"
      )
    }
  }

  test("timeoutAwaitingCleanup waits for an 800ms interruption-ignoring timed effect") {
    withBackend { (clock, runtime) =>
      val fin = new AtomicBoolean(false)
      val observed = runGuarded {
        val timed = ignoreInterruptsFor(800L)
          .map(_ => "done")
          .ensure(Eru.effectTotal(fin.set(true)))
        val t0 = System.nanoTime()
        val fiber = runtime.fork(runtime.timeoutAwaitingCleanup(Duration.ofMillis(100))(timed)).unsafeRunSync()
        awaitScheduled(clock, 1)
        clock.advance(Duration.ofMillis(100))
        val exit = awaitExit(fiber)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        (exit, elapsedMs, fin.get(), clock.pendingCount)
      }

      observed match {
        case (Exit.Failure(_: TimeoutException), elapsedMs, finAtReturn, pending) =>
          assert(finAtReturn, "interruption-ignoring timed effect finalizer had not run at return")
          assertEquals(pending, 0)
          assert(
            elapsedMs >= 600L && elapsedMs <= 1300L,
            s"expected return in [600, 1300]ms for an 800ms timed effect, took ${elapsedMs}ms"
          )
        case other => fail(s"expected a TimeoutException outcome, got $other")
      }
    }
  }

  test("raceAwaitingLoser propagates a typed Throwable on the pure and non-pure paths") {
    val boom = new RuntimeException("boom")
    withBackend { (clock, runtime) =>
      val start = clock.currentTime
      val loserRan = new AtomicBoolean(false)
      val skippedLoser = Eru.effect { loserRan.set(true) }
        .flatMap(_ => runtime.sleep(Duration.ofSeconds(5)))
      val pureEnsured = new AtomicBoolean(false)
      val pureResult = runtime
        .raceAwaitingLoser(Eru.fail[Throwable](boom), skippedLoser)
        .ensure(Eru.effectTotal(pureEnsured.set(true)))
        .attempt
        .unsafeRunSync()
      assertEquals(pureResult, Result.Failure(boom))
      assert(pureEnsured.get(), "outer ensure did not run for the pure typed failure winner")
      assert(!loserRan.get(), "the pure failure path must not start the loser")
      assertEquals(clock.pendingCount, 0)
      assertEquals(clock.currentTime, start)

      val mapped = runtime
        .raceAwaitingLoser(Eru.fail[Throwable](boom), skippedLoser)
        .mapError(_ => "handled")
        .attempt
        .unsafeRunSync()
      assertEquals(mapped, Result.Failure("handled"))
      assert(!loserRan.get(), "the pure failure mapError path must not start the loser")
      assertEquals(clock.pendingCount, 0)

      val loserFin = new AtomicBoolean(false)
      val loser = runtime
        .sleep(Duration.ofSeconds(5))
        .map(_ => "loser")
        .ensure(Eru.effectTotal(loserFin.set(true)))
      val observed = runGuarded {
        val t0 = System.nanoTime()
        val nonPureResult = runtime
          .raceAwaitingLoser(Eru.effect[Int](throw boom), loser)
          .attempt
          .unsafeRunSync()
        val wallMs = (System.nanoTime() - t0) / 1_000_000L
        (nonPureResult, wallMs)
      }
      assertEquals(observed._1, Result.Failure(boom))
      assert(loserFin.get(), "loser finalizer had not run for the non-pure typed failure winner")
      assertEquals(clock.pendingCount, 0)
      assert(observed._2 < 1000L, s"non-pure typed failure race took ${observed._2}ms")
    }
  }

  test("timeoutAwaitingCleanup propagates a typed Throwable instead of TimeoutException") {
    val boom = new RuntimeException("boom")
    withBackend { (clock, runtime) =>
      val start = clock.currentTime
      val pureEnsured = new AtomicBoolean(false)
      val pureResult = runtime
        .timeoutAwaitingCleanup(Duration.ofSeconds(5))(Eru.fail[Throwable](boom))
        .ensure(Eru.effectTotal(pureEnsured.set(true)))
        .attempt
        .unsafeRunSync()
      assertEquals(pureResult, Result.Failure(boom))
      assert(pureEnsured.get(), "outer ensure did not run for the pure typed failure")
      assertEquals(clock.pendingCount, 0)
      assertEquals(clock.currentTime, start)

      val mapped = runtime
        .timeoutAwaitingCleanup(Duration.ofSeconds(5))(Eru.fail[Throwable](boom))
        .mapError(_ => "handled")
        .attempt
        .unsafeRunSync()
      assertEquals(mapped, Result.Failure("handled"))
      assertEquals(clock.pendingCount, 0)

      val fin = new AtomicBoolean(false)
      val failing = Eru
        .effect[Int](throw boom)
        .ensure(Eru.effectTotal(fin.set(true)))
      val observed = runGuarded {
        val t0 = System.nanoTime()
        val nonPureResult = runtime
          .timeoutAwaitingCleanup(Duration.ofSeconds(5))(failing)
          .attempt
          .unsafeRunSync()
        val wallMs = (System.nanoTime() - t0) / 1_000_000L
        (nonPureResult, wallMs)
      }
      assertEquals(observed._1, Result.Failure(boom))
      assert(fin.get(), "timed effect finalizer had not run for the non-pure typed failure")
      assertEquals(clock.pendingCount, 0)
      assert(observed._2 < 1000L, s"non-pure typed failure timeout took ${observed._2}ms")
    }
  }

  test("raceAwaitingLoser rethrows a winning defect and runs outer ensure") {
    val boom = new RuntimeException("boom")
    withBackend { (clock, runtime) =>
      val outerEnsured = new AtomicBoolean(false)
      val loserFin = new AtomicBoolean(false)
      val loser = runtime
        .sleep(Duration.ofSeconds(5))
        .map(_ => "loser")
        .ensure(Eru.effectTotal(loserFin.set(true)))
      val observed = runGuarded {
        val thrown = intercept[RuntimeException](
          runtime
            .raceAwaitingLoser(Eru.defect[Int](boom), loser)
            .ensure(Eru.effectTotal(outerEnsured.set(true)))
            .attempt
            .unsafeRunSync()
        )
        (thrown, outerEnsured.get(), loserFin.get(), clock.pendingCount)
      }
      assert(observed._1 eq boom, s"attempt must not catch the raced defect, got ${observed._1}")
      assert(observed._2, "outer ensure must run when raceAwaitingLoser terminates with a defect")
      assert(observed._3, "loser finalizer had not run for a defect winner")
      assertEquals(observed._4, 0)
    }
  }

  test("timeoutAwaitingCleanup rethrows a computation defect instead of TimeoutException") {
    val boom = new RuntimeException("boom")
    withBackend { (clock, runtime) =>
      val outerEnsured = new AtomicBoolean(false)
      val fin = new AtomicBoolean(false)
      val failing = Eru
        .defect[Int](boom)
        .ensure(Eru.effectTotal(fin.set(true)))
      val observed = runGuarded {
        val thrown = intercept[RuntimeException](
          runtime
            .timeoutAwaitingCleanup(Duration.ofSeconds(5))(failing)
            .ensure(Eru.effectTotal(outerEnsured.set(true)))
            .attempt
            .unsafeRunSync()
        )
        (thrown, outerEnsured.get(), fin.get(), clock.pendingCount)
      }
      assert(observed._1 eq boom, s"attempt must not catch the computation defect, got ${observed._1}")
      assert(observed._2, "outer ensure must run when timeoutAwaitingCleanup terminates with a defect")
      assert(observed._3, "timed effect finalizer had not run for a defect")
      assertEquals(observed._4, 0)
    }
  }

  test("raceAwaitingLoser preserves the logical winner when a late loser fails or defects") {
    List(false, true).foreach { defect =>
      withBackend { (clock, runtime) =>
        val boom = new RuntimeException("boom")
        val fin = new AtomicBoolean(false)
        val winner = runtime.sleep(Duration.ofSeconds(1)).map(_ => "win")
        val loser = failAfterCancellation(boom, fin, defect)
        val observed = runGuarded {
          val fiber = runtime.fork(runtime.raceAwaitingLoser(winner, loser)).unsafeRunSync()
          awaitScheduled(clock, 1)
          clock.advance(Duration.ofSeconds(1))
          val exit = awaitExit(fiber)
          (exit, fin.get(), clock.pendingCount)
        }
        observed match {
          case (Exit.Success(Left("win")), finAtReturn, pending) =>
            assert(finAtReturn, s"loser finalizer had not run at return (defect=$defect)")
            assertEquals(pending, 0)
          case other =>
            fail(s"expected the logical winner to survive a late loser failure (defect=$defect), got $other")
        }
      }
    }
  }

  test("timeoutAwaitingCleanup preserves the timeout when a late timed effect fails or defects") {
    List(false, true).foreach { defect =>
      withBackend { (clock, runtime) =>
        val boom = new RuntimeException("boom")
        val fin = new AtomicBoolean(false)
        val timed = failAfterCancellation(boom, fin, defect)
        val observed = runGuarded {
          val fiber = runtime.fork(runtime.timeoutAwaitingCleanup(Duration.ofSeconds(1))(timed)).unsafeRunSync()
          awaitScheduled(clock, 1)
          clock.advance(Duration.ofSeconds(1))
          val exit = awaitExit(fiber)
          (exit, fin.get(), clock.pendingCount)
        }
        observed match {
          case (Exit.Failure(_: TimeoutException), finAtReturn, pending) =>
            assert(finAtReturn, s"timed effect finalizer had not run at return (defect=$defect)")
            assertEquals(pending, 0)
          case other =>
            fail(s"expected the timeout to survive a late failure or defect (defect=$defect), got $other")
        }
      }
    }
  }

  test("raceAwaitingLoser keeps a committed winner when the fiber is interrupted during cleanup") {
    withBackend { (clock, runtime) =>
      val interrupts = new AtomicInteger(0)
      val release = new CountDownLatch(1)
      val fin = new AtomicBoolean(false)
      val winner = runtime.sleep(Duration.ofSeconds(1)).map(_ => "win")
      val loser = interruptCountingParticipant(interrupts, release, fin)
      val observed = runGuarded {
        try {
          val fiber = runtime.fork(runtime.raceAwaitingLoser(winner, loser)).unsafeRunSync()
          awaitScheduled(clock, 1)
          clock.advance(Duration.ofSeconds(1))
          awaitCondition(2000L, "expected the first participant interrupt after the winner committed")(
            interrupts.get() >= 1
          )
          fiber.interrupt(InterruptCause.Cancelled()).unsafeRunSync()
          awaitCondition(2000L, "expected the participant to be re-interrupted while awaiting cleanup")(
            interrupts.get() >= 2
          )
          release.countDown()
          val exit = awaitExit(fiber)
          (exit, fin.get(), interrupts.get(), clock.pendingCount)
        } finally release.countDown()
      }
      observed match {
        case (Exit.Success(Left("win")), finAtReturn, interruptCount, pending) =>
          assert(finAtReturn, "loser finalizer had not run at return")
          assert(interruptCount >= 2, s"expected at least 2 participant interrupts, got $interruptCount")
          assertEquals(pending, 0)
        case other => fail(s"expected the committed winner to survive interruption, got $other")
      }
    }
  }

  test("timeoutAwaitingCleanup keeps a committed timeout when the fiber is interrupted during cleanup") {
    withBackend { (clock, runtime) =>
      val interrupts = new AtomicInteger(0)
      val release = new CountDownLatch(1)
      val fin = new AtomicBoolean(false)
      val timed = interruptCountingParticipant(interrupts, release, fin)
      val observed = runGuarded {
        try {
          val fiber = runtime.fork(runtime.timeoutAwaitingCleanup(Duration.ofSeconds(1))(timed)).unsafeRunSync()
          awaitScheduled(clock, 1)
          clock.advance(Duration.ofSeconds(1))
          awaitCondition(2000L, "expected the first participant interrupt after the timeout committed")(
            interrupts.get() >= 1
          )
          fiber.interrupt(InterruptCause.Cancelled()).unsafeRunSync()
          awaitCondition(2000L, "expected the timed effect to be re-interrupted while awaiting cleanup")(
            interrupts.get() >= 2
          )
          release.countDown()
          val exit = awaitExit(fiber)
          (exit, fin.get(), interrupts.get(), clock.pendingCount)
        } finally release.countDown()
      }
      observed match {
        case (Exit.Failure(_: TimeoutException), finAtReturn, interruptCount, pending) =>
          assert(finAtReturn, "timed effect finalizer had not run at return")
          assert(interruptCount >= 2, s"expected at least 2 participant interrupts, got $interruptCount")
          assertEquals(pending, 0)
        case other => fail(s"expected the committed timeout to survive interruption, got $other")
      }
    }
  }
}
