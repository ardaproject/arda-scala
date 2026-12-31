package org.ardaproject.rumil
import org.ardaproject.rumil.core.*
import org.ardaproject.rumil.syntax.*

class StackSafetyTests extends munit.FunSuite {

  /** Smoke test: `run` parses a deeply left-associated `~` chain without overflow.
    *
    * The combinator `~` creates left-associative trees: `(((a ~ b) ~ c) ~ d)` becomes nested
    * `FlatMap` nodes. `run` routes those nodes through `TrampolineOpt` continuation frames, so host
    * stack use stays constant in chain depth. This suite keeps a conservative 1,000-parser smoke
    * case; higher-depth coverage lives in `TrampolineStackSafetyTest` (a 5,000,000-parser `~`
    * chain), `StructuralNestingStackSafety` (200,000-deep structural nesting), and
    * `TrampolineWrapperMemoStackSafety` (50,000-deep wrapper/memo/trace/intern nesting).
    */
  test("stack safety: 1,000 sequential parsers using ~") {
    // Create a deeply left-associated sequence: char('a') ~ char('a') ~ ... (1000 times)
    // Conservative smoke case; TrampolineStackSafetyTest covers the 5,000,000-parser chain
    val n = 1000
    var parser: Parser[ParseError, Any] = char('a')

    for _ <- 1 until n do parser = parser ~ char('a')

    val input = "a" * n
    val result = parser.run(input)

    // If we get here without StackOverflowError, we're stack-safe for practical purposes
    assert(result.isSuccess, s"Should successfully parse $n 'a' characters")
  }

  test("stack safety: 1,000 sequential parsers using flatMap") {
    // Even more direct test: explicit flatMap chain
    val n = 1000
    var parser: Parser[ParseError, List[Char]] = char('a').map(List(_))

    for _ <- 1 until n do parser = parser.flatMap(acc => char('a').map(c => c :: acc))

    val input = "a" * n
    val result = parser.run(input)

    assert(result.isSuccess, s"Should successfully parse $n 'a' characters via flatMap")
  }

  test("stack safety: deeply nested many combinator") {
    // Test the many combinator which uses internal recursion
    // many() is iterative internally, so this tests input size not stack depth
    val manyA = char('a').many
    val input = "a" * 5000

    val result = manyA.run(input)

    assert(result.isSuccess, "Should handle 5,000 repetitions without stack overflow")
    result.toOption.foreach { chars =>
      assertEquals(chars.size, 5000, "Should parse all 5,000 characters")
    }
  }

  test("stack safety: left-recursive rule with deep recursion") {
    // Test left recursion doesn't cause stack overflow
    lazy val expr: Parser[ParseError, Int] = rule {
      (expr ~ char('+') ~ digit.map(_.asDigit)).map { case ((e, _), d) => e + d } |
        digit.map(_.asDigit)
    }

    // Deep left-recursive parse: 1+1+1+1+... (500 times)
    // Conservative smoke case; TrampolineWrapperMemoStackSafety covers 50,000-deep rule nesting
    val input = "1" + ("+1" * 500)
    val result = expr.run(input)

    assert(result.isSuccess, "Left-recursive parser should handle deep recursion")
    result.toOption.foreach { value =>
      assertEquals(value, 501, "Should correctly evaluate 1 + 500")
    }
  }
}
