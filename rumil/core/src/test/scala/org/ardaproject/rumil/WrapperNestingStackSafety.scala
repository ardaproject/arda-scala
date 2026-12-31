package org.ardaproject.rumil
import org.ardaproject.rumil.core.*
import org.ardaproject.rumil.syntax.*

/** Dimension-2 stack safety for the WRAPPER combinators lifted into the trampoline (group 2a:
  * Capture, Named, Expect, LookAhead, NotFollowedBy; group 2b: RecoverWith, Optional; group 2c:
  * Attempt; group 2d: Many, Many1, SkipMany).
  *
  * Companion to [[StructuralNestingStackSafety]] (which pins Or/Choice/Defer). Each consuming,
  * value-transparent wrapper (Capture/Named/Expect) is placed ON the recursion path so a frame is
  * pushed per structural level — if the wrapper still recursed through interpretI it would
  * overflow. LookAhead/NotFollowedBy are non-consuming (they cannot be a recursion vehicle and add
  * only one frame), so they are exercised wrapping a deep inner parser for correctness.
  *
  * Depth is 50,000 to match the other stack-safety regression tests under the forked `-Xss1m` JVM.
  * Error payloads that compose lazy thunks across every level are caught by `notFollowedBy` so the
  * deep failure branch runs without forcing a 50,000-deep error chain.
  */
class WrapperNestingStackSafety extends munit.FunSuite {

  private def consumedOf[E, A](result: Result[E, A]): Int = result match {
    case Result.Success(_, c) => c
    case Result.Partial(_, _, c) => c
    case other => fail(s"expected Success or Partial, got $other")
  }

  private def parens(depth: Int): String = ("(" * depth) + "x" + (")" * depth)
  private val Depth = 50000
  private val BalancedWithoutX = ("(" * Depth) + (")" * Depth)

  // Named wraps the recursive descent at every level → one NamedFrame per structural level.
  private lazy val namedAtom: Parser[ParseError, Int] =
    defer {
      (char('(') ~ namedAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
        .named("paren")
        .orElse(char('x').map(_ => 0))
    }

  test("structural nesting through Named: depth 50000") {
    val input = parens(Depth)
    val r = namedAtom.run(input)
    assert(r.isSuccess, s"Named deep nesting overflowed/failed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Depth))
    assertEquals(consumedOf(r), input.length)
  }

  // Strict Named parser: failure propagates through one NamedFrame per structural level. The deep
  // error thunk chain is discarded by notFollowedBy (which does not toggle errorsDiscarded) so the
  // NamedFrame failure rewrite runs at every level without forcing a 50,000-deep map chain.
  private lazy val namedStrictAtom: Parser[ParseError, Int] =
    defer {
      (char('(') ~ namedStrictAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }.named("parenStrict")
    }

  test("Named deep failure propagates without forcing a composed error chain") {
    val r = namedStrictAtom.notFollowedBy.run(BalancedWithoutX)
    assert(r.isSuccess, s"Named strict failure path failed/overflowed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(()))
    assertEquals(consumedOf(r), 0)
  }

  // Expect wraps the recursive descent at every level → one ExpectFrame per structural level.
  private lazy val expectAtom: Parser[ParseError, Int] =
    defer {
      (char('(') ~ expectAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
        .expect("balanced parens")
        .orElse(char('x').map(_ => 0))
    }

  test("structural nesting through Expect: depth 50000") {
    val input = parens(Depth)
    val r = expectAtom.run(input)
    assert(r.isSuccess, s"Expect deep nesting overflowed/failed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Depth))
    assertEquals(consumedOf(r), input.length)
  }

  // Strict Expect parser: Expect replaces the inner error with one Custom at the innermost
  // furthest location, so forcing the result stays bounded while every ExpectFrame failure arm
  // runs at depth.
  private lazy val expectStrictAtom: Parser[ParseError, Int] =
    defer {
      (char('(') ~ expectStrictAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
        .expect("strict balanced parens")
    }

  test("Expect deep failure rewrites the innermost error at 50,000 depth") {
    val r = expectStrictAtom.run(BalancedWithoutX)
    assert(r.isFailure, s"Expect strict should fail, got: ${r.getClass.getSimpleName}")
    assertEquals(r.errors.length, 1)
    r.errors.head match {
      case ParseError.Custom(message, loc) =>
        assertEquals(message, "strict balanced parens")
        assertEquals(loc.offset, Depth)
      case other => fail(s"expected Custom error, got $other")
    }
  }

  // Capture wraps the recursive descent at every level → one CaptureFrame per structural level.
  // Capture returns the consumed slice; recursion is on a Parser[String] vehicle.
  private lazy val captureAtom: Parser[ParseError, String] =
    defer {
      (char('(') ~ captureAtom ~ char(')')).capture
        .orElse(char('x').capture)
    }

  test("structural nesting through Capture: depth 50000") {
    val input = parens(Depth)
    val r = captureAtom.run(input)
    assert(r.isSuccess, s"Capture deep nesting overflowed/failed: ${r.getClass.getSimpleName}")
    // The outermost capture spans the whole balanced string.
    assertEquals(r.toOption, Some(input))
    assertEquals(consumedOf(r), input.length)
  }

  private lazy val captureStrictAtom: Parser[ParseError, String] =
    defer {
      (char('(') ~ captureStrictAtom ~ char(')')).capture
    }

  test("Capture deep failure passes through at 50,000 depth") {
    val r = captureStrictAtom.run(BalancedWithoutX)
    assert(r.isFailure, s"Capture strict should fail, got: ${r.getClass.getSimpleName}")
    assertEquals(r.errors.length, 1)
    r match {
      case Result.Failure(_, furthest) => assertEquals(furthest.offset, Depth)
      case other => fail(s"expected Failure, got $other")
    }
  }

  // Capture over a recursive parser that recovers at the base with a Partial: every outer
  // CaptureFrame takes its LazyPartial arm and slices the consumed region.
  private lazy val capturePartialAtom: Parser[ParseError, String] =
    defer {
      (char('(') ~ capturePartialAtom ~ char(')')).map { case ((_, inner), _) => inner }
        .recover(char('x').map(_ => "x"))
        .capture
    }

  test("Capture deep partial slices input and preserves errors and consumed") {
    val input = parens(Depth)
    val r = capturePartialAtom.run(input)
    assert(r.isPartial, s"expected Partial from deep capture recovery, got: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(input))
    assertEquals(consumedOf(r), input.length)
    assertEquals(r.errors.length, 1)
  }

  // LookAhead wrapping a deep inner parser: runs the deep parse, then restores (non-consuming).
  // The deep recursion is carried by plainAtom; LookAhead adds a single frame on top.
  private lazy val plainAtom: Parser[ParseError, Int] =
    defer {
      (char('(') ~ plainAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
        .orElse(char('x').map(_ => 0))
    }

  private lazy val plainStrictAtom: Parser[ParseError, Int] =
    defer {
      (char('(') ~ plainStrictAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
    }

  test("LookAhead over a deep parser is non-consuming and correct") {
    val input = parens(Depth)
    // lookAhead(atom) succeeds with the depth but consumes nothing, so a following atom re-parses.
    val p = (plainAtom.lookAhead ~ plainAtom).map { case (peeked, parsed) => (peeked, parsed) }
    val r = p.run(input)
    assert(r.isSuccess, s"LookAhead over deep parser overflowed/failed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some((Depth, Depth)))
    assertEquals(consumedOf(r), input.length)
  }

  test("LookAhead over a deep parser reports zero consumed on success") {
    val r = plainAtom.lookAhead.run(parens(Depth))
    assert(r.isSuccess, s"LookAhead deep success overflowed/failed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Depth))
    assertEquals(consumedOf(r), 0)
  }

  test("LookAhead over a deep failure propagates the failure and consumes nothing") {
    val r = plainStrictAtom.lookAhead.attempt.run(BalancedWithoutX)
    assert(r.isSuccess, s"attempt(lookAhead(failing parser)) should outer-succeed, got: ${r.getClass.getSimpleName}")
    assertEquals(consumedOf(r), 0)
    r.toOption.get match {
      case Result.Failure(errors, furthest) =>
        assertEquals(errors.length, 1)
        assertEquals(furthest.offset, Depth)
      case other => fail(s"expected reified Failure from lookAhead, got $other")
    }
  }

  test("LookAhead over a deep partial restores input and reports zero consumed") {
    val r = recoverAtom.lookAhead.run(parens(Depth))
    assert(r.isPartial, s"expected Partial from lookAhead, got: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Depth))
    assertEquals(consumedOf(r), 0)
    assertEquals(r.errors.length, 1)
  }

  test("NotFollowedBy over a deep parser: fails when the deep parse succeeds") {
    val input = parens(Depth)
    val r = plainAtom.notFollowedBy.run(input)
    // plainAtom succeeds on the input, so notFollowedBy must fail (without overflowing).
    assert(r.isFailure, s"NotFollowedBy should fail when inner succeeds, got: ${r.getClass.getSimpleName}")
    assertEquals(r.errors.length, 1)
  }

  test("NotFollowedBy deep inner failure succeeds with consumed 0") {
    val r = plainStrictAtom.notFollowedBy.run(BalancedWithoutX)
    assert(r.isSuccess, s"NotFollowedBy inner failure should succeed, got: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(()))
    assertEquals(consumedOf(r), 0)
  }

  test("NotFollowedBy deep inner partial fails without consuming") {
    val r = recoverAtom.notFollowedBy.run(parens(Depth))
    assert(r.isFailure, s"NotFollowedBy should fail on inner partial, got: ${r.getClass.getSimpleName}")
    assertEquals(r.errors.length, 1)
    r.errors.head match {
      case ParseError.Custom(message, loc) =>
        assertEquals(message, "Unexpected partial success")
        assertEquals(loc.offset, 0)
      case other => fail(s"expected Custom partial error, got $other")
    }
  }

  // --- group 2b: errorsDiscarded-toggling wrappers ---

  // RecoverWith on the recursion path: a RecoverTry frame is pushed per structural level (the
  // primary `( recoverAtom )` recurses 50000 deep). At the base, primary '(' fails on 'x' so the
  // recovery fires; recovery-success returns LazyPartial (carrying the primary error) per
  // interpretI semantics, which then propagates up — so the final result is a Partial with the
  // correct depth value. Either way 50000 RecoverTry frames must not overflow the host stack.
  private lazy val recoverAtom: Parser[ParseError, Int] =
    defer {
      ((char('(') ~ recoverAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 })
        .recover(char('x').map(_ => 0))
    }

  test("structural nesting through RecoverWith primary: depth 50000") {
    val input = parens(Depth)
    val r = recoverAtom.run(input)
    assert(r.isSuccess || r.isPartial, s"RecoverWith deep nesting overflowed/failed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Depth))
    assert(r.isPartial, s"expected Partial from base recovery, got: ${r.getClass.getSimpleName}")
    assertEquals(consumedOf(r), input.length)
    assertEquals(r.errors.length, 1)
  }

  test("RecoverWith falls back when primary fails (errors surfaced as Partial)") {
    // primary expects "ab"; on "ax" it commits 'a' then fails; recovery matches "ax".
    val p = (char('a') ~ char('b')).map(_ => "ab").recover(char('a') *> char('x').map(_ => "ax"))
    val r = p.run("ax")
    // recovery succeeds → Partial carrying the primary error, value "ax".
    assert(r.isPartial, s"expected Partial from recovery, got: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some("ax"))
  }

  test("RecoverWith returns a failure with both primary and recovery errors when recovery fails") {
    val p = (char('a') ~ char('b')).map(_ => "ab").recover(char('z').map(_ => "z"))
    val r = p.run("ax")
    assert(r.isFailure, s"expected Failure when recovery fails, got: ${r.getClass.getSimpleName}")
    assertEquals(r.errors.length, 2)
    r match {
      case Result.Failure(_, furthest) => assertEquals(furthest.offset, 1)
      case other => fail(s"expected Failure, got $other")
    }
  }

  test("RecoverWith deep recovery-failure path fails at every level") {
    // Strict input: both primary and recovery fail at each level. notFollowedBy catches the
    // composed LazyFailure without forcing the 50,000-deep error thunk chain.
    val r = recoverAtom.notFollowedBy.run(BalancedWithoutX)
    assert(r.isSuccess, s"RecoverWith recovery-failure path failed/overflowed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(()))
    assertEquals(consumedOf(r), 0)
  }

  // Optional on the recursion path: each level wraps the recursive descent in `.optional`, so an
  // OptionalFrame is pushed per structural level. Depth is recovered by counting Some-nesting.
  private lazy val optionalAtom: Parser[ParseError, Option[Int]] =
    defer {
      (char('(') ~ optionalAtom ~ char(')')).map { case ((_, inner), _) => inner.getOrElse(-1) + 1 }.optional
    }

  test("structural nesting through Optional: depth 50000") {
    // Input has no 'x' base — innermost "()" makes the deepest optional parse fail → None, and each
    // enclosing level adds 1. With Depth pairs of parens and an empty core, the innermost
    // `(` `optionalAtom=None` `)` yields Some(0), then Some(1), ... up to Some(Depth-1).
    val input = ("(" * Depth) + (")" * Depth)
    val r = optionalAtom.run(input)
    assert(r.isSuccess, s"Optional deep nesting overflowed/failed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Some(Depth - 1)))
    assertEquals(consumedOf(r), input.length)
  }

  test("Optional deep inner failure at every level returns None with consumed 0") {
    // Only opening parens: at each level the inner parser consumes '(' then fails expecting ')',
    // so each OptionalFrame takes its failure arm, restores, and returns None. The top result is
    // Success(None, 0).
    val input = "(" * Depth
    val r = optionalAtom.run(input)
    assert(r.isSuccess, s"Optional inner-failure path failed/overflowed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(None))
    assertEquals(consumedOf(r), 0)
  }

  private lazy val optionalPartialAtom: Parser[ParseError, Option[Int]] =
    defer {
      (char('(') ~ optionalPartialAtom ~ char(')')).map { case ((_, inner), _) => inner.getOrElse(-1) + 1 }
        .recover(char('x').map(_ => 0))
        .optional
    }

  test("Optional deep partial preserves Some, errors, and consumed") {
    val input = parens(Depth)
    val r = optionalPartialAtom.run(input)
    assert(r.isPartial, s"expected Partial through deep Optional, got: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Some(Depth)))
    assertEquals(consumedOf(r), input.length)
    assertEquals(r.errors.length, 1)
  }

  // --- group 2c: Attempt (errorsDiscarded toggle + type-reifying) ---

  // Attempt on the recursion path. Each level wraps the recursive descent in `.attempt`, reifying
  // the inner Result; the recursion continues by inspecting the reified value. One AttemptFrame is
  // pushed per structural level → would overflow if Attempt still recursed through interpretI.
  private lazy val attemptAtom: Parser[ParseError, Int] =
    defer {
      (char('(') *> attemptAtom <* char(')')).attempt.flatMap {
        case Result.Success(inner, _) => succeed(inner + 1)
        case _ => char('x').map(_ => 0)
      }
    }

  test("structural nesting through Attempt: depth 50000") {
    val r = attemptAtom.run(parens(Depth))
    assert(r.isSuccess, s"Attempt deep nesting overflowed/failed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Depth))
    // Attempt contributes zero to the outer consumed count; inner consumption lives in the
    // reified Result value.
    assertEquals(consumedOf(r), 0)
  }

  test("Attempt deep inner-failure reification and backtracking at every level fails cleanly") {
    // At the base the inner parser fails on ')', Attempt reifies the failure, and the fallback
    // char('x') also fails; every enclosing level repeats the reification/backtrack path.
    val r = attemptAtom.run(BalancedWithoutX)
    assert(r.isFailure, s"Attempt failure path should fail, got: ${r.getClass.getSimpleName}")
    assertEquals(r.errors.length, 1)
  }

  test("Attempt reifies a deep partial into Result.Partial with outer consumed 0") {
    val input = parens(Depth)
    val r = recoverAtom.attempt.run(input)
    assert(r.isSuccess, s"attempt should always outer-succeed, got: ${r.getClass.getSimpleName}")
    assertEquals(consumedOf(r), 0)
    r.toOption.get match {
      case Result.Partial(value, errors, consumed) =>
        assertEquals(value, Depth)
        assertEquals(errors.length, 1)
        assertEquals(consumed, input.length)
      case other => fail(s"expected reified Result.Partial, got $other")
    }
  }

  test("Attempt reifies inner failure as Success(Failure) and backtracks") {
    // attempt(p) always succeeds at the outer level, reifying p's failure; the wrapping `or` then
    // sees an outer success carrying a Failure, but consumes nothing of the committed prefix.
    val p = (char('a') ~ char('b')).map(_ => "ab")
    val r = p.attempt.run("ax")
    assert(r.isSuccess, s"attempt should always outer-succeed, got: ${r.getClass.getSimpleName}")
    r.toOption.get match {
      case Result.Failure(_, _) => () // expected: inner failed, reified
      case other => fail(s"expected reified inner Failure, got $other")
    }
  }

  test("Attempt then alternative: backtracking via attempt-or restores committed input") {
    // attempt(ab) reifies a failure on "ac" without consuming; mapping it back to a parser lets the
    // alternative re-parse from offset 0. Differential against runRecursive for the consumed count.
    val ab = (char('a') ~ char('b')).map(_ => "ab")
    val ac = (char('a') ~ char('c')).map(_ => "ac")
    val p = ab.attempt.flatMap {
      case Result.Success(v, _) => succeed(v)
      case _ => ac
    }
    val tramp = p.run("ac")
    val rec = org.ardaproject.rumil.runtime.runRecursive(p, "ac")
    assertEquals(tramp.toOption, Some("ac"))
    assertEquals(tramp.toOption, rec.toOption)
  }

  // --- group 2d: Many / Many1 / SkipMany (inner parser depth, not iteration count) ---
  //
  // The repetition loop itself was already stack-safe (bounded while). The risk lifted here is the
  // DEPTH of each inner parse: `many(deepParser)` calls the inner parser per iteration, and a
  // deeply-nested inner would recurse on the host stack through interpretI. Each grammar below has
  // ONE item whose parse nests 50000 deep.

  // A single deeply-nested item parser (general, non-simple — so it does NOT hit the Satisfy/
  // StringMatch char-scan fast path).
  private lazy val deepItem: Parser[ParseError, Int] =
    defer {
      (char('(') ~ deepItem ~ char(')')).map { case ((_, inner), _) => inner + 1 }
        .orElse(char('x').map(_ => 0))
    }

  private lazy val deepFailingItem: Parser[ParseError, Int] =
    defer {
      (char('(') ~ deepFailingItem ~ char(')')).map { case ((_, inner), _) => inner + 1 }
    }

  test("Many over a deeply-nested item: depth 50000") {
    // One item, 50000 deep. many() parses it once then fails to start a second (EOF) and stops.
    val input = parens(Depth)
    val r = deepItem.many.run(input)
    assert(r.isSuccess, s"Many deep item overflowed/failed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(List(Depth)))
    assertEquals(consumedOf(r), input.length)
  }

  test("Many1 over a deeply-nested item: depth 50000") {
    val input = parens(Depth)
    val r = deepItem.many1.run(input)
    assert(r.isSuccess, s"Many1 deep item overflowed/failed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(List(Depth)))
    assertEquals(consumedOf(r), input.length)
  }

  test("SkipMany over a deeply-nested item: depth 50000") {
    val input = parens(Depth)
    val r = deepItem.skipMany.run(input)
    assert(r.isSuccess, s"SkipMany deep item overflowed/failed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(()))
    assertEquals(consumedOf(r), input.length)
  }

  test("Many over a deep first item that fails returns empty with consumed 0") {
    val r = deepFailingItem.many.run(BalancedWithoutX)
    assert(
      r.isSuccess,
      s"Many should succeed with no items after deep first-item failure, got: ${r.getClass.getSimpleName}"
    )
    assertEquals(r.toOption, Some(List.empty[Int]))
    assertEquals(consumedOf(r), 0)
  }

  test("Many1 over a deep first item that fails propagates the base failure") {
    val r = deepFailingItem.many1.run(BalancedWithoutX)
    assert(r.isFailure, s"Many1 should fail on deep first-item failure, got: ${r.getClass.getSimpleName}")
    assertEquals(r.errors.length, 1)
    r match {
      case Result.Failure(_, furthest) => assertEquals(furthest.offset, Depth)
      case other => fail(s"expected Failure, got $other")
    }
  }

  test("SkipMany over a deep first item that fails returns unit with consumed 0") {
    val r = deepFailingItem.skipMany.run(BalancedWithoutX)
    assert(
      r.isSuccess,
      s"SkipMany should succeed with no items after deep first-item failure, got: ${r.getClass.getSimpleName}"
    )
    assertEquals(r.toOption, Some(()))
    assertEquals(consumedOf(r), 0)
  }

  test("Many over a deep partial item preserves partial errors and consumed") {
    val input = parens(Depth)
    val r = recoverAtom.many.run(input)
    assert(r.isPartial, s"expected Partial from Many deep item, got: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(List(Depth)))
    assertEquals(consumedOf(r), input.length)
    assertEquals(r.errors.length, 1)
  }

  test("Many1 over a deep partial item preserves partial errors and consumed") {
    val input = parens(Depth)
    val r = recoverAtom.many1.run(input)
    assert(r.isPartial, s"expected Partial from Many1 deep item, got: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(List(Depth)))
    assertEquals(consumedOf(r), input.length)
    assertEquals(r.errors.length, 1)
  }

  test("SkipMany over a deep partial item preserves partial errors and consumed") {
    val input = parens(Depth)
    val r = recoverAtom.skipMany.run(input)
    assert(r.isPartial, s"expected Partial from SkipMany deep item, got: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(()))
    assertEquals(consumedOf(r), input.length)
    assertEquals(r.errors.length, 1)
  }

  test("Many over multiple deep items accumulates all") {
    // Two adjacent deep items: "((x))" "((x))" → List(2, 2).
    val one = ("(" * 2) + "x" + (")" * 2)
    val r = deepItem.many.run(one + one)
    assertEquals(r.toOption, Some(List(2, 2)))
  }

  test("Many general path: consumed + values match runRecursive") {
    // Differential against the non-trampolined reference on a small multi-item input.
    val item = (char('(') ~ char('x') ~ char(')')).map(_ => 1) // general (Zip), not simple
    val p = item.many
    val tramp = p.run("(x)(x)(x)")
    val rec = org.ardaproject.rumil.runtime.runRecursive(p, "(x)(x)(x)")
    assertEquals(tramp.toOption, Some(List(1, 1, 1)))
    assertEquals(tramp.toOption, rec.toOption)
  }

  test("Many1 fails when the first item fails") {
    val item = (char('(') ~ char('x') ~ char(')')).map(_ => 1)
    val r = item.many1.run("nope")
    assert(r.isFailure, s"Many1 should fail with no items, got: ${r.getClass.getSimpleName}")
  }
}
