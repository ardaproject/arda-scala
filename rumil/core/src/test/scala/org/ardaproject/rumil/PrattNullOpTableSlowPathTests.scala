package org.ardaproject.rumil

import munit.FunSuite

import scala.compiletime.asMatchable

import org.ardaproject.rumil.core.*
import org.ardaproject.rumil.runtime.run
import org.ardaproject.rumil.runtime.runRecursive
import org.ardaproject.rumil.syntax.*

/** Regression coverage for the `Pratt` null-`opTable` `getOp` slow path.
  *
  * Every parser here builds its operator symbol from nested `defer`/`map` wrappers, so
  * `compileOpTable` returns null (the symbol is not a single-char `Parser.Satisfy`) and
  * `TrampolineOpt` must evaluate `getOp` on a `PrattGetOp` continuation frame rather than a
  * synchronous `interpretI` call. Shallow cases are differential against the recursive
  * `runRecursive` reference and pin values, consumed counts, and partial/error outcomes. Deep cases
  * run at 50,000 nested-wrapper depth under the forked `-Xss1m` JVM with a 60-second limit.
  */
class PrattNullOpTableSlowPathTests extends FunSuite {

  private val DeepDepth = 50000
  private val DeepLimitMs = 60000L

  /** Wraps `base` in `depth` alternating defer/map layers. The outer `Defer` means
    * `compileOpTable`'s single-char `Satisfy` shape does not match, forcing the null-`opTable`
    * `getOp` path; every layer is a distinct parser node on the evaluation depth axis.
    */
  private def nested(base: Parser[ParseError, Char], depth: Int): Parser[ParseError, Char] = {
    var sym = base
    var i = 0
    while i < depth do {
      val prev = sym
      val wrapped = prev.map(identity)
      sym = defer(wrapped)
      i += 1
    }
    sym
  }

  private val digitInt: Parser[ParseError, Int] =
    digit.map(_.toString.toInt)

  private def infix(atom: Parser[ParseError, Int], sym: Parser[ParseError, Char]): Parser[ParseError, Int] =
    pratt(atom, List(Operator.InfixLeft(sym, 10, (a: Int, b: Int) => a + b)))

  private def infixAndPostfix(
    atom: Parser[ParseError, Int],
    plus: Parser[ParseError, Char],
    bang: Parser[ParseError, Char]
  ): Parser[ParseError, Int] =
    pratt(
      atom,
      List(
        Operator.InfixLeft(plus, 10, (a: Int, b: Int) => a + b),
        Operator.Postfix(bang, 20, (n: Int) => n * 10)
      )
    )

  private def postfix(atom: Parser[ParseError, Int], sym: Parser[ParseError, Char]): Parser[ParseError, Int] =
    pratt(atom, List(Operator.Postfix(sym, 10, (n: Int) => n + 1)))

  private val partialPlusSym: Parser[ParseError, Char] = char('#').recover(char('+'))
  private val partialBangSym: Parser[ParseError, Char] = char('#').recover(char('!'))
  private val partialAtom: Parser[ParseError, Int] = char('#').map(_ => -1).recover(digitInt)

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

  private def describeValue(value: Any): String = value.asMatchable match {
    case result: Result[?, ?] => describeResult(result)
    case other => String.valueOf(other)
  }

  private def errorShape(err: Any): String = err.asMatchable match {
    case ParseError.Unexpected(found, expected, loc) =>
      s"Unexpected(found=$found,expected=${expected.toList.sorted.mkString("{", ",", "}")},off=${loc.offset})"
    case ParseError.EndOfInput(expected, loc) =>
      s"EndOfInput(expected=$expected,off=${loc.offset})"
    case ParseError.Custom(message, loc) =>
      s"Custom(message=$message,off=${loc.offset})"
    case other => String.valueOf(other)
  }

  private def differential[A](parser: Parser[ParseError, A], input: String)(using
    munit.Location
  ): Result[ParseError, A] = {
    val trampolined = run(parser, input)
    val recursive = runRecursive(parser, input)
    assertEquals(
      describeResult(trampolined),
      describeResult(recursive),
      s"run vs runRecursive mismatch on input '$input'"
    )
    trampolined
  }

  private def consumedOf[E, A](result: Result[E, A])(using munit.Location): Int = result match {
    case Result.Success(_, c) => c
    case Result.Partial(_, _, c) => c
    case other => fail(s"expected Success or Partial, got $other")
  }

  private def partialErrorCount[E, A](result: Result[E, A])(using munit.Location): Int = result match {
    case Result.Partial(_, errors, _) => errors.size
    case other => fail(s"expected Partial, got $other")
  }

  private def runDeep[A](name: String)(body: => A): A = {
    val start = System.nanoTime()
    val value = body
    val elapsedMs = (System.nanoTime() - start) / 1000000L
    println(s"[stack-safety] $name depth=$DeepDepth elapsedMs=$elapsedMs")
    assert(elapsedMs < DeepLimitMs, s"$name took $elapsedMs ms, over the $DeepLimitMs ms limit")
    value
  }

  // --- Shallow behavior and differential coverage ---

  test("null-opTable slow path: infix, postfix, mixed, weak, and failed operator lookups") {
    val plus = nested(char('+'), 4)
    val bang = nested(char('!'), 4)
    val expr = infix(digitInt, plus)
    val post = postfix(digitInt, bang)
    val mixed = infixAndPostfix(digitInt, plus, bang)

    val r1 = differential(expr, "1+2")
    assertEquals(r1, Result.Success(3, 3))
    val r2 = differential(expr, "1+2+3")
    assertEquals(r2, Result.Success(6, 5))
    val r3 = differential(expr, "1-2")
    assertEquals(r3, Result.Success(1, 1))

    val p1 = differential(post, "1!!")
    assertEquals(p1, Result.Success(3, 3))
    val p2 = differential(post, "5!")
    assertEquals(p2, Result.Success(6, 2))

    val m1 = differential(mixed, "2+3!")
    assertEquals(m1, Result.Success(32, 4))
  }

  test("null-opTable slow path: empty operator list matches runRecursive") {
    val empty = pratt(digitInt, List.empty)
    val ok = differential(empty, "7")
    assertEquals(ok, Result.Success(7, 1))
    val bad = differential(empty, "x")
    assert(bad.isFailure)
  }

  test("null-opTable slow path: LazyPartial operator preserves partial errors and consumed") {
    val plus = nested(partialPlusSym, 4)
    val bang = nested(partialBangSym, 4)
    val expr = infix(digitInt, plus)
    val post = postfix(digitInt, bang)
    val mixed = infixAndPostfix(digitInt, plus, bang)

    val r = differential(expr, "1+2")
    assert(r.isPartial, s"expected Partial, got $r")
    assertEquals(r.toOption, Some(3))
    assertEquals(consumedOf(r), 3)
    assertEquals(partialErrorCount(r), 1)

    val p = differential(post, "1!")
    assert(p.isPartial, s"expected Partial, got $p")
    assertEquals(p.toOption, Some(2))
    assertEquals(consumedOf(p), 2)

    val w = differential(expr, "1+2+3")
    assert(w.isPartial, s"expected Partial, got $w")
    assertEquals(w.toOption, Some(6))
    assertEquals(consumedOf(w), 5)

    val m = differential(mixed, "2+3!")
    assert(m.isPartial, s"expected Partial, got $m")
    assertEquals(m.toOption, Some(32))
    assertEquals(consumedOf(m), 4)
  }

  test("null-opTable slow path: LazyPartial lhs preserves partial errors and consumed") {
    val plus = nested(char('+'), 4)
    val bang = nested(char('!'), 4)
    val expr = infix(partialAtom, plus)
    val post = postfix(partialAtom, bang)

    val r = differential(expr, "1+2")
    assert(r.isPartial, s"expected Partial, got $r")
    assertEquals(r.toOption, Some(3))
    assertEquals(consumedOf(r), 3)
    assertEquals(partialErrorCount(r), 2)

    val p = differential(post, "1!")
    assert(p.isPartial, s"expected Partial, got $p")
    assertEquals(p.toOption, Some(2))
    assertEquals(consumedOf(p), 2)
  }

  test("null-opTable slow path: combined LazyPartial lhs and operator preserves error order") {
    val plus = nested(partialPlusSym, 4)
    val bang = nested(partialBangSym, 4)
    val expr = infix(partialAtom, plus)
    val post = postfix(partialAtom, bang)

    val r = differential(expr, "1+2")
    assert(r.isPartial, s"expected Partial, got $r")
    assertEquals(r.toOption, Some(3))
    assertEquals(consumedOf(r), 3)
    assertEquals(partialErrorCount(r), 3)

    val p = differential(post, "1!")
    assert(p.isPartial, s"expected Partial, got $p")
    assertEquals(p.toOption, Some(2))
    assertEquals(consumedOf(p), 2)
    assertEquals(partialErrorCount(p), 2)
  }

  // --- Deep null-opTable getOp cases at 50,000 nesting depth ---

  test("null-opTable slow path: deep infix getOp success at depth 50000") {
    val plus = nested(char('+'), DeepDepth)
    val parser = infix(digitInt, plus)
    val input = "1+2"
    val r = runDeep("prattNullOpTableInfixSuccess") { run(parser, input) }
    assertEquals(r, Result.Success(3, 3))
  }

  test("null-opTable slow path: deep postfix getOp success at depth 50000") {
    val bang = nested(char('!'), DeepDepth)
    val parser = postfix(digitInt, bang)
    val input = "1!!"
    val r = runDeep("prattNullOpTablePostfixSuccess") { run(parser, input) }
    assertEquals(r, Result.Success(3, 3))
  }

  test("null-opTable slow path: deep operator failure restores lhs at depth 50000") {
    val plus = nested(char('+'), DeepDepth)
    val parser = infix(digitInt, plus)
    val input = "1-2"
    val r = runDeep("prattNullOpTableOperatorFailure") { run(parser, input) }
    assertEquals(r, Result.Success(1, 1))
  }

  test("null-opTable slow path: deep LazyPartial operator at depth 50000") {
    val plus = nested(partialPlusSym, DeepDepth)
    val parser = infix(digitInt, plus)
    val input = "1+2"
    val r = runDeep("prattNullOpTablePartialOperator") { run(parser, input) }
    assert(r.isPartial, s"expected Partial, got $r")
    assertEquals(r.toOption, Some(3))
    assertEquals(consumedOf(r), 3)
    assertEquals(partialErrorCount(r), 1)
  }

  test("null-opTable slow path: deep LazyPartial lhs at depth 50000") {
    val plus = nested(char('+'), DeepDepth)
    val parser = infix(partialAtom, plus)
    val input = "1+2"
    val r = runDeep("prattNullOpTablePartialLhs") { run(parser, input) }
    assert(r.isPartial, s"expected Partial, got $r")
    assertEquals(r.toOption, Some(3))
    assertEquals(consumedOf(r), 3)
    assertEquals(partialErrorCount(r), 2)
  }

  test("null-opTable slow path: deep combined partial lhs and operator at depth 50000") {
    val plus = nested(partialPlusSym, DeepDepth)
    val parser = infix(partialAtom, plus)
    val input = "1+2"
    val r = runDeep("prattNullOpTableCombinedPartial") { run(parser, input) }
    assert(r.isPartial, s"expected Partial, got $r")
    assertEquals(r.toOption, Some(3))
    assertEquals(consumedOf(r), 3)
    assertEquals(partialErrorCount(r), 3)
  }
}
