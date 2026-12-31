package org.ardaproject.rumil

import scala.compiletime.asMatchable

import org.ardaproject.rumil.core.*
import org.ardaproject.rumil.core.GreenNode.*
import org.ardaproject.rumil.runtime.runRecursive
import org.ardaproject.rumil.syntax.*

/** Shallow differential checks for consumed accounting between the trampolined `run` interpreter
  * and the recursive `runRecursive` reference.
  *
  * The `consumed` accumulator is threaded top-down through the trampoline, so a composite inner
  * parser leaves its prefix legs in the accumulator while the arriving value/result carries only
  * the last leg's suffix. Frames that reify or cache the inner result must reconstruct the full
  * inner consumption relative to their entry. These tests pin `Attempt` and `Memo` (simple cache,
  * LR seed/grow) plus the audited wrapper frames with composite inner parsers across success,
  * failure-after-prefix, partial, and EOF outcomes.
  */
class ConsumedAccountingDifferentialTests extends munit.FunSuite {

  private def errorShape(err: Any): String = err.asMatchable match {
    case ParseError.Unexpected(found, expected, loc) =>
      s"Unexpected(found=$found,expected=${expected.toList.sorted.mkString("{", ",", "}")},off=${loc.offset})"
    case ParseError.EndOfInput(expected, loc) =>
      s"EndOfInput(expected=$expected,off=${loc.offset})"
    case ParseError.Custom(message, loc) =>
      s"Custom(message=$message,off=${loc.offset})"
    case other => String.valueOf(other)
  }

  private def describeValue(value: Any): String = value.asMatchable match {
    case result: Result[?, ?] => describeResult(result)
    case other => String.valueOf(other)
  }

  private def describeResult(result: Result[?, ?]): String = result match {
    case Result.Success(value, consumed) =>
      s"Success(${describeValue(value)},consumed=$consumed)"
    case Result.Partial(value, errors, consumed) =>
      val errs = errors.map(errorShape).mkString("[", ",", "]")
      s"Partial(${describeValue(value)},errors=$errs,consumed=$consumed)"
    case Result.Failure(errors, furthest) =>
      val errs = errors.map(errorShape).mkString("[", ",", "]")
      s"Failure(errors=$errs,furthest=${furthest.offset})"
  }

  private def differential[A](parser: Parser[ParseError, A], input: String)(using munit.Location): Unit = {
    val trampolined = parser.run(input)
    val recursive = runRecursive(parser, input)
    val trampDesc = describeResult(trampolined)
    val recDesc = describeResult(recursive)
    assertEquals(
      trampDesc,
      recDesc,
      s"run vs runRecursive mismatch on input '$input': run=$trampDesc runRecursive=$recDesc"
    )
  }

  private def checkAll[A](parser: Parser[ParseError, A], inputs: String*)(using munit.Location): Unit =
    inputs.foreach(input => differential(parser, input))

  private def withDiscardedErr[A](body: => A): A = {
    val original = System.err
    val sink = new java.io.PrintStream(java.io.OutputStream.nullOutputStream())
    System.setErr(sink)
    try body
    finally {
      System.setErr(original)
      sink.close()
    }
  }

  private val ab = char('a') ~ char('b')
  private val skipLeft = char('a') *> char('b')
  private val skipRight = char('a') <* char('b')

  /** Composite inner parser that recovers after the primary's committed 'a' failure on "ax". */
  private val partialAb: Parser[ParseError, String] =
    ab.map(_ => "ab").recover(char('a') *> char('x').map(_ => "ax"))

  /** Composite inner parser that recovers with zero recovery consumption on "ax". */
  private val partialZero: Parser[ParseError, String] =
    ab.map(_ => "ab").recover(succeed("fallback"))

  // --- Attempt ---

  test("Attempt: composite Zip/SkipLeft/SkipRight/FlatMap match runRecursive") {
    checkAll(ab.attempt, "ab", "ax", "a", "")
    checkAll(skipLeft.attempt, "ab", "ax", "a", "")
    checkAll(skipRight.attempt, "ab", "ax", "a", "")
    val flatMapped = char('a').flatMap(a => char('b').map(b => s"$a$b"))
    checkAll(flatMapped.attempt, "ab", "ax", "a", "")
  }

  test("Attempt: nested Or in Zip matches runRecursive") {
    val innerOr = ab.map(_ => "ab").orElse(char('a').map(_ => "a"))
    val nested = (innerOr ~ char('c')).map { case (left, right) => s"$left$right" }
    checkAll(nested.attempt, "abc", "abx", "ac", "ax", "")
  }

  test("Attempt: recovery and partial primaries match runRecursive") {
    checkAll(partialAb.attempt, "ab", "ax", "a", "")
    checkAll(partialZero.attempt, "ab", "ax", "a", "")
    val recoveryOnly = char('a').map(_ => "a").recover(char('b') *> char('c').map(_ => "bc"))
    checkAll(recoveryOnly.attempt, "a", "bc", "bd", "")
  }

  test("Attempt: rule left recursion matches runRecursive") {
    lazy val expr: Parser[ParseError, Int] = rule {
      (expr ~ char('+') ~ digit.map(_.asDigit)).map { case ((left, _), right) => left + right } |
        digit.map(_.asDigit)
    }
    checkAll(expr.attempt, "1+2", "1+2+3", "1+x", "1", "")
  }

  // --- Memo ---

  test("Memo: composite first evaluation matches runRecursive") {
    val m = ab.memoize
    checkAll(m, "ab", "ax", "a", "")
  }

  test("Memo: composite cache hit within one parse matches runRecursive") {
    val m = ab.memoize
    checkAll(m.lookAhead ~ m, "ab", "ax", "a", "")
  }

  test("Memo: composite partial cache hit matches runRecursive") {
    val consumedRecoveryMemo = partialAb.memoize
    checkAll(consumedRecoveryMemo.lookAhead ~ consumedRecoveryMemo, "ax", "ab", "")
    val zeroRecoveryMemo = partialZero.memoize
    checkAll(zeroRecoveryMemo.lookAhead ~ zeroRecoveryMemo, "ax", "ab", "")
  }

  test("Memo: rule(composite) cache hit matches runRecursive") {
    val r = rule(ab)
    checkAll(r.lookAhead ~ r, "ab", "ax", "a", "")
  }

  test("Memo: composite at nonzero offset matches runRecursive") {
    val m = ab.memoize
    checkAll(char('a') *> (m.lookAhead ~ m), "aab", "aax", "aa", "")
    val r = rule(ab)
    checkAll(char('a') *> (r.lookAhead ~ r), "aab", "aax", "aa", "")
  }

  test("Memo: rule left-recursion consumed matches runRecursive") {
    lazy val expr: Parser[ParseError, Int] = rule {
      (expr ~ char('+') ~ digit.map(_.asDigit)).map { case ((left, _), right) => left + right } |
        digit.map(_.asDigit)
    }
    checkAll(expr, "1", "1+2", "1+2+3", "1+x", "")
    checkAll(expr.attempt, "1+2", "1+2+3", "1+x")
    checkAll(char('a') *> expr, "a1", "a1+2", "a1+2+3", "ax", "")
    checkAll(char('a') *> expr.attempt, "a1+2", "a1+x")
  }

  // --- Audited wrapper frames with composite inner parsers ---

  test("Capture with composite inner matches runRecursive") {
    checkAll(ab.capture, "ab", "ax", "a", "")
    checkAll(skipLeft.capture, "ab", "ax", "a", "")
    checkAll(skipRight.capture, "ab", "ax", "a", "")
    checkAll(partialAb.capture, "ab", "ax", "a", "")
    checkAll(partialZero.capture, "ab", "ax", "a", "")
  }

  test("LookAhead with composite inner matches runRecursive") {
    checkAll(ab.lookAhead, "ab", "ax", "a", "")
    checkAll(skipLeft.lookAhead, "ab", "ax", "a", "")
    checkAll(skipRight.lookAhead, "ab", "ax", "a", "")
    checkAll(partialAb.lookAhead, "ab", "ax", "a", "")
    checkAll(partialZero.lookAhead, "ab", "ax", "a", "")
  }

  test("NotFollowedBy with composite inner matches runRecursive") {
    checkAll(ab.notFollowedBy, "ab", "ax", "a", "")
    checkAll(skipLeft.notFollowedBy, "ab", "ax", "a", "")
    checkAll(skipRight.notFollowedBy, "ab", "ax", "a", "")
    checkAll(partialAb.notFollowedBy, "ab", "ax", "a", "")
    checkAll(partialZero.notFollowedBy, "ab", "ax", "a", "")
  }

  test("Optional with composite inner matches runRecursive") {
    checkAll(ab.optional, "ab", "ax", "a", "")
    checkAll(skipLeft.optional, "ab", "ax", "a", "")
    checkAll(skipRight.optional, "ab", "ax", "a", "")
    checkAll(partialAb.optional, "ab", "ax", "a", "")
    checkAll(partialZero.optional, "ab", "ax", "a", "")
  }

  test("RecoverWith primary and recovery with composite inner match runRecursive") {
    val primaryComposite = ab.map(_ => "ab").recover(char('x').map(_ => "rx"))
    checkAll(primaryComposite, "ab", "ax", "xx", "a", "")

    val recoveryComposite =
      char('a').map(_ => "a").recover((char('b') ~ char('c')).map { case (b, c) => s"$b$c" })
    checkAll(recoveryComposite, "a", "bc", "bd", "")

    val bothComposite =
      ab.map(_ => "ab").recover(skipLeft.map(_ => "ax"))
    checkAll(bothComposite, "ab", "ax", "a", "")

    val primaryPartial = partialAb.recover(succeed("outer"))
    checkAll(primaryPartial, "ab", "ax", "")
  }

  test("Many/Many1/SkipMany with composite item match runRecursive") {
    checkAll(ab.map(_ => "ab").many, "ab", "abab", "ax", "a", "")
    checkAll(ab.map(_ => "ab").many1, "ab", "abab", "ax", "a", "")
    checkAll(ab.map(_ => "ab").skipMany, "ab", "abab", "ax", "a", "")
    checkAll(skipLeft.map(_ => "ab").many, "ab", "abab", "ax", "")
    checkAll(skipRight.map(_ => "ab").many1, "ab", "abab", "ax", "")
    checkAll(partialAb.many, "ax", "ab", "abax", "")
    checkAll(partialAb.many1, "ax", "ab", "abax", "")
    checkAll(partialAb.skipMany, "ax", "ab", "abax", "")
  }

  test("Or with composite branches matches runRecursive") {
    val left = ab.map(_ => "ab")
    val right = skipLeft.map(_ => "ax")
    checkAll(left.orElse(right), "ab", "ax", "a", "")
    checkAll(partialAb.orElse(char('z').map(_ => "z")), "ax", "ab", "z", "")
    checkAll(ab.map(_ => "ab").orElse(partialAb), "ax", "ab", "")
  }

  test("Choice with composite alternatives matches runRecursive") {
    val p = choice(
      List(
        ab.map(_ => "ab"),
        skipLeft.map(_ => "ax"),
        skipRight.map(_ => "a")
      )
    )
    checkAll(p, "ab", "ax", "a", "")
    val withPartial = choice(List(partialAb, char('z').map(_ => "z")))
    checkAll(withPartial, "ax", "ab", "z", "")
  }

  test("Named and Expect with composite inner match runRecursive") {
    checkAll(ab.named("ab"), "ab", "ax", "a", "")
    checkAll(skipLeft.named("skip-left"), "ab", "ax", "a", "")
    checkAll(partialAb.named("partial-ab"), "ax", "ab", "")
    checkAll(ab.expect("ab expected"), "ab", "ax", "a", "")
    checkAll(skipRight.expect("skip-right expected"), "ab", "ax", "a", "")
    checkAll(partialAb.expect("partial expected"), "ax", "ab", "")
  }

  test("Trace and Debug with composite inner match runRecursive") {
    withDiscardedErr {
      checkAll(ab.trace("ab-trace"), "ab", "ax", "a", "")
      checkAll(skipLeft.trace("skip-left-trace"), "ab", "ax", "")
      checkAll(partialAb.trace("partial-trace"), "ax", "ab", "")
      checkAll(ab.debug("ab-debug"), "ab", "ax", "a", "")
      checkAll(skipRight.debug("skip-right-debug"), "ab", "ax", "")
      checkAll(partialAb.debug("partial-debug"), "ax", "ab", "")
    }
  }

  test("InternedGreen with composite inner matches runRecursive") {
    val leaf: GreenNode = Token(TokenKind.Identifier, "a")
    val tokenParser = internToken(ab.map(_ => leaf))
    checkAll(tokenParser, "ab", "ax", "a", "")
    val tokenPartial = internToken(partialAb.map(_ => leaf))
    checkAll(tokenPartial, "ax", "ab", "")
    val treeLeaf = GreenNode.treeOfVec(SyntaxKind.Expression, Vector(leaf))
    val treeParser = internTree(ab.map(_ => treeLeaf))
    checkAll(treeParser, "ab", "ax", "a", "")
    val treePartial = internTree(partialZero.map(_ => treeLeaf))
    checkAll(treePartial, "ax", "ab", "")
  }

  test("deeply composed wrapper chain with composite inner matches runRecursive") {
    val chain =
      (ab.map(_ => "ab") ~ char('c').map(_.toString)).map { case (left, right) => left + right }
        .flatMap(mid => skipLeft.map(_ => s"$mid!"))
        .capture
        .named("chain")
        .recover(partialAb)
        .optional
        .attempt
    checkAll(chain, "abcab", "ax", "ab", "abx", "")
  }
}
