package org.ardaproject.rumil

import munit.FunSuite

import org.ardaproject.rumil.core.*
import org.ardaproject.rumil.core.GreenNode.*
import org.ardaproject.rumil.syntax.*

/** Stack-safety and behavior tests for the trampolined `Trace`, `Debug`, `InternedGreen`, and
  * `Memo` (`memoize`/`rule`) frames in [[org.ardaproject.rumil.runtime.TrampolineOpt]].
  *
  * The deep tests run at 50,000 nesting depth through `run` (not `runRecursive`) under the forked
  * `rumilCore` JVM configured with `-Xss1m`. Each deep test also asserts its own 60-second limit.
  */
class TrampolineWrapperMemoStackSafety extends FunSuite {

  private val Depth = 50000
  private val DeepLimitMs = 60000L

  private def parens(depth: Int): String = ("(" * depth) + "x" + (")" * depth)

  private val DeepInput = parens(Depth)

  private def withDiscardedErr[A](body: => A): A = {
    val saved = System.err
    val discard = new java.io.PrintStream(java.io.OutputStream.nullOutputStream())
    try {
      System.setErr(discard)
      body
    } finally {
      System.setErr(saved)
      discard.close()
    }
  }

  private def runDeep[A](name: String)(body: => A): A = {
    val start = System.nanoTime()
    val value = body
    val elapsedMs = (System.nanoTime() - start) / 1000000L
    println(s"[stack-safety] $name depth=$Depth elapsedMs=$elapsedMs")
    assert(elapsedMs < DeepLimitMs, s"$name took $elapsedMs ms, over the $DeepLimitMs ms limit")
    value
  }

  private def consumedOf[E, A](result: Result[E, A]): Int = result match {
    case Result.Success(_, c) => c
    case Result.Partial(_, _, c) => c
    case other => fail(s"expected Success or Partial, got $other")
  }

  private lazy val ruleAtom: Parser[ParseError, Int] =
    rule {
      (char('(') ~ ruleAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
        .orElse(char('x').map(_ => 0))
    }

  private lazy val memoAtom: Parser[ParseError, Int] =
    defer {
      (char('(') ~ memoAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
        .orElse(char('x').map(_ => 0))
    }.memoize

  private lazy val traceAtom: Parser[ParseError, Int] =
    org.ardaproject.rumil.core.trace(
      defer {
        (char('(') ~ traceAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
          .orElse(char('x').map(_ => 0))
      },
      "paren"
    )

  private lazy val debugAtom: Parser[ParseError, Int] =
    org.ardaproject.rumil.core.debug(
      defer {
        (char('(') ~ debugAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
          .orElse(char('x').map(_ => 0))
      },
      "paren"
    )

  private lazy val internTokenAtom: Parser[ParseError, GreenNode] =
    internToken(
      defer {
        (char('(') *> internTokenAtom <* char(')'))
          .orElse(char('x').map(_ => Token(TokenKind.Identifier, "x")))
      }
    )

  private lazy val internTreeAtom: Parser[ParseError, GreenNode] =
    internTree(
      defer {
        (char('(') *> internTreeAtom <* char(')'))
          .orElse(char('x').map(_ => Token(TokenKind.Identifier, "x")))
      }
    )

  // Strict grammars fail at the innermost level after recursing Depth levels: each wrapper frame
  // on the recursion path sees the failure arm. Partial grammars recover at the base so every
  // outer wrapper frame sees a LazyPartial.
  private val BalancedWithoutX = ("(" * Depth) + (")" * Depth)
  private val XToken: GreenNode = Token(TokenKind.Identifier, "x")

  private lazy val ruleStrictAtom: Parser[ParseError, Int] =
    rule {
      (char('(') ~ ruleStrictAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
    }

  private lazy val rulePartialAtom: Parser[ParseError, Int] =
    rule {
      (char('(') ~ rulePartialAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
        .recover(char('x').map(_ => 0))
    }

  private lazy val memoStrictAtom: Parser[ParseError, Int] =
    defer {
      (char('(') ~ memoStrictAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
    }.memoize

  private lazy val memoPartialAtom: Parser[ParseError, Int] =
    defer {
      (char('(') ~ memoPartialAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
        .recover(char('x').map(_ => 0))
    }.memoize

  private lazy val traceStrictAtom: Parser[ParseError, Int] =
    org.ardaproject.rumil.core.trace(
      defer { (char('(') ~ traceStrictAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 } },
      "parenStrict"
    )

  private lazy val tracePartialAtom: Parser[ParseError, Int] =
    org.ardaproject.rumil.core.trace(
      defer {
        (char('(') ~ tracePartialAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
          .recover(char('x').map(_ => 0))
      },
      "parenPartial"
    )

  private lazy val debugStrictAtom: Parser[ParseError, Int] =
    org.ardaproject.rumil.core.debug(
      defer { (char('(') ~ debugStrictAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 } },
      "parenStrict"
    )

  private lazy val debugPartialAtom: Parser[ParseError, Int] =
    org.ardaproject.rumil.core.debug(
      defer {
        (char('(') ~ debugPartialAtom ~ char(')')).map { case ((_, inner), _) => inner + 1 }
          .recover(char('x').map(_ => 0))
      },
      "parenPartial"
    )

  private lazy val internTokenStrictAtom: Parser[ParseError, GreenNode] =
    internToken(defer { char('(') *> internTokenStrictAtom <* char(')') })

  private lazy val internTreeStrictAtom: Parser[ParseError, GreenNode] =
    internTree(defer { char('(') *> internTreeStrictAtom <* char(')') })

  private lazy val internTokenPartialAtom: Parser[ParseError, GreenNode] =
    internToken(
      defer {
        (char('(') *> internTokenPartialAtom <* char(')'))
          .recover(char('x').map(_ => XToken))
      }
    )

  test("ruleParens: depth 50000") {
    val r = runDeep("ruleParens") { ruleAtom.run(DeepInput) }
    assert(r.isSuccess, s"ruleParens failed or overflowed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Depth))
    assertEquals(consumedOf(r), DeepInput.length)
  }

  test("memoParens: depth 50000") {
    val r = runDeep("memoParens") { memoAtom.run(DeepInput) }
    assert(r.isSuccess, s"memoParens failed or overflowed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Depth))
    assertEquals(consumedOf(r), DeepInput.length)
  }

  test("traceParens: depth 50000") {
    withDiscardedErr {
      val r = runDeep("traceParens") { traceAtom.run(DeepInput) }
      assert(r.isSuccess, s"traceParens failed or overflowed: ${r.getClass.getSimpleName}")
      assertEquals(r.toOption, Some(Depth))
      assertEquals(consumedOf(r), DeepInput.length)
    }
  }

  test("debugParens: depth 50000") {
    withDiscardedErr {
      val r = runDeep("debugParens") { debugAtom.run(DeepInput) }
      assert(r.isSuccess, s"debugParens failed or overflowed: ${r.getClass.getSimpleName}")
      assertEquals(r.toOption, Some(Depth))
      assertEquals(consumedOf(r), DeepInput.length)
    }
  }

  test("internTokenParens: depth 50000") {
    val r = runDeep("internTokenParens") { internTokenAtom.run(DeepInput) }
    assert(r.isSuccess, s"internTokenParens failed or overflowed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Token(TokenKind.Identifier, "x")))
    assertEquals(consumedOf(r), DeepInput.length)
  }

  test("internTreeParens: depth 50000") {
    val r = runDeep("internTreeParens") { internTreeAtom.run(DeepInput) }
    assert(r.isSuccess, s"internTreeParens failed or overflowed: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Token(TokenKind.Identifier, "x")))
    assertEquals(consumedOf(r), DeepInput.length)
  }

  test("rule strict failure: depth 50000") {
    val r = runDeep("ruleStrictFail") { ruleStrictAtom.run(BalancedWithoutX) }
    assert(r.isFailure, s"ruleStrictFail should fail: ${r.getClass.getSimpleName}")
    assertEquals(r.errors.length, 1)
    r match {
      case Result.Failure(_, furthest) => assertEquals(furthest.offset, Depth)
      case other => fail(s"expected Failure, got $other")
    }
  }

  test("memoize strict failure: depth 50000") {
    val r = runDeep("memoStrictFail") { memoStrictAtom.run(BalancedWithoutX) }
    assert(r.isFailure, s"memoStrictFail should fail: ${r.getClass.getSimpleName}")
    assertEquals(r.errors.length, 1)
    r match {
      case Result.Failure(_, furthest) => assertEquals(furthest.offset, Depth)
      case other => fail(s"expected Failure, got $other")
    }
  }

  test("rule partial: depth 50000") {
    val r = runDeep("rulePartial") { rulePartialAtom.run(DeepInput) }
    assert(r.isPartial, s"rulePartial should be Partial: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Depth))
    assertEquals(consumedOf(r), DeepInput.length)
    assertEquals(r.errors.length, 1)
  }

  test("memoize partial: depth 50000") {
    val r = runDeep("memoPartial") { memoPartialAtom.run(DeepInput) }
    assert(r.isPartial, s"memoPartial should be Partial: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(Depth))
    assertEquals(consumedOf(r), DeepInput.length)
    assertEquals(r.errors.length, 1)
  }

  test("trace strict failure: depth 50000") {
    withDiscardedErr {
      val r = runDeep("traceStrictFail") { traceStrictAtom.run(BalancedWithoutX) }
      assert(r.isFailure, s"traceStrictFail should fail: ${r.getClass.getSimpleName}")
      assertEquals(r.errors.length, 1)
      r match {
        case Result.Failure(_, furthest) => assertEquals(furthest.offset, Depth)
        case other => fail(s"expected Failure, got $other")
      }
    }
  }

  test("debug strict failure: depth 50000") {
    withDiscardedErr {
      val r = runDeep("debugStrictFail") { debugStrictAtom.run(BalancedWithoutX) }
      assert(r.isFailure, s"debugStrictFail should fail: ${r.getClass.getSimpleName}")
      assertEquals(r.errors.length, 1)
      r match {
        case Result.Failure(_, furthest) => assertEquals(furthest.offset, Depth)
        case other => fail(s"expected Failure, got $other")
      }
    }
  }

  test("trace partial: depth 50000") {
    withDiscardedErr {
      val r = runDeep("tracePartial") { tracePartialAtom.run(DeepInput) }
      assert(r.isPartial, s"tracePartial should be Partial: ${r.getClass.getSimpleName}")
      assertEquals(r.toOption, Some(Depth))
      assertEquals(consumedOf(r), DeepInput.length)
      assertEquals(r.errors.length, 1)
    }
  }

  test("debug partial: depth 50000") {
    withDiscardedErr {
      val r = runDeep("debugPartial") { debugPartialAtom.run(DeepInput) }
      assert(r.isPartial, s"debugPartial should be Partial: ${r.getClass.getSimpleName}")
      assertEquals(r.toOption, Some(Depth))
      assertEquals(consumedOf(r), DeepInput.length)
      assertEquals(r.errors.length, 1)
    }
  }

  test("internToken and internTree strict failure: depth 50000") {
    val tokenR = runDeep("internTokenStrictFail") { internTokenStrictAtom.run(BalancedWithoutX) }
    assert(tokenR.isFailure, s"internTokenStrictFail should fail: ${tokenR.getClass.getSimpleName}")
    assertEquals(tokenR.errors.length, 1)
    tokenR match {
      case Result.Failure(_, furthest) => assertEquals(furthest.offset, Depth)
      case other => fail(s"expected Failure, got $other")
    }
    val treeR = runDeep("internTreeStrictFail") { internTreeStrictAtom.run(BalancedWithoutX) }
    assert(treeR.isFailure, s"internTreeStrictFail should fail: ${treeR.getClass.getSimpleName}")
    assertEquals(treeR.errors.length, 1)
    treeR match {
      case Result.Failure(_, furthest) => assertEquals(furthest.offset, Depth)
      case other => fail(s"expected Failure, got $other")
    }
  }

  test("internToken partial: depth 50000") {
    val r = runDeep("internTokenPartial") { internTokenPartialAtom.run(DeepInput) }
    assert(r.isPartial, s"internTokenPartial should be Partial: ${r.getClass.getSimpleName}")
    assertEquals(r.toOption, Some(XToken))
    assertEquals(consumedOf(r), DeepInput.length)
    assertEquals(r.errors.length, 1)
  }

  test("TraceFrame works under many, or, and flatMap") {
    withDiscardedErr {
      assertEquals(digit.trace("d").many.run("123").toOption, Some(List('1', '2', '3')))
      assertEquals(
        char('a').trace("a").orElse(char('b').trace("b")).run("b").toOption,
        Some('b')
      )
      assertEquals(
        digit.trace("d1").flatMap(d => char(d).trace("d2")).run("44").toOption,
        Some('4')
      )
    }
  }

  test("DebugFrame works under many, or, and flatMap") {
    withDiscardedErr {
      assertEquals(digit.debug("d").many.run("123").toOption, Some(List('1', '2', '3')))
      assertEquals(
        char('a').debug("a").orElse(char('b').debug("b")).run("b").toOption,
        Some('b')
      )
      assertEquals(
        digit.debug("d1").flatMap(d => char(d).debug("d2")).run("44").toOption,
        Some('4')
      )
    }
  }

  test("MemoFrame simple cache works under many, or, and flatMap") {
    assertEquals(char('a').memoize.many.run("aaa").toOption, Some(List('a', 'a', 'a')))

    val branch = (char('a') ~ char('b')).memoize
      .map(_ => "ab")
      .orElse((char('a') ~ char('c')).memoize.map(_ => "ac"))
    val branchResult = branch.run("ac")
    assertEquals(branchResult.toOption, Some("ac"))
    assertEquals(consumedOf(branchResult), 2)

    val flat = char('a').memoize.flatMap(a => char('b').memoize.map(b => (a, b)))
    assertEquals(flat.run("ab").toOption, Some(('a', 'b')))
  }

  test("MemoFrame left recursion works under many, or, and flatMap") {
    lazy val expr: Parser[ParseError, Int] = rule {
      (expr ~ char('+') ~ digit.map(_.asDigit)).map { case ((a, _), b) => a + b } |
        digit.map(_.asDigit)
    }

    assertEquals(expr.many.run("1+2").toOption, Some(List(3)))
    assertEquals(expr.orElse(succeed(-1)).run("1+2").toOption, Some(3))
    assertEquals(expr.flatMap(v => succeed(v * 2)).run("1+2").toOption, Some(6))
  }

  test("InternedGreenFrame works under many, or, and flatMap") {
    val tokenParser = internToken(
      char('+').map(_ => Token(TokenKind.Operator, "+"))
    )
    tokenParser.many.run("+++").toOption match {
      case Some(greens) =>
        assertEquals(greens.length, 3)
        assert(greens.forall(_ eq greens.head), "expected canonical token instances within one parse")
      case other => fail(s"expected Success, got $other")
    }
    val tokenOr = tokenParser.orElse(
      char('x').map(_ => Token(TokenKind.Identifier, "x"))
    )
    assertEquals(tokenOr.run("+").toOption, Some(Token(TokenKind.Operator, "+")))
    assertEquals(tokenOr.run("x").toOption, Some(Token(TokenKind.Identifier, "x")))
    tokenParser.flatMap(a => tokenParser.map(b => (a, b))).run("++") match {
      case Result.Success((a, b), c) =>
        assert(a eq b, "expected flatMap composition to reuse the canonical token")
        assertEquals(c, 2)
      case other => fail(s"expected Success, got $other")
    }

    val treeLeaf: GreenNode = Token(TokenKind.Operator, "+")
    val treeParser = internTree(
      char('+').map(_ => GreenNode.treeOfVec(SyntaxKind.Expression, Vector(treeLeaf)))
    )
    treeParser.many.run("+++").toOption match {
      case Some(trees) =>
        assertEquals(trees.length, 3)
        assert(trees.forall(_ eq trees.head), "expected canonical tree instances within one parse")
      case other => fail(s"expected Success, got $other")
    }
    val treeOr = treeParser.orElse(
      char('x').map(_ => Token(TokenKind.Identifier, "x"))
    )
    assert(treeOr.run("x").isSuccess)
    treeParser.flatMap(a => treeParser.map(b => (a, b))).run("++") match {
      case Result.Success((a, b), c) =>
        assert(a eq b, "expected flatMap composition to reuse the canonical tree")
        assertEquals(c, 2)
      case other => fail(s"expected Success, got $other")
    }
  }

  test("TraceFrame and DebugFrame preserve failure, partial, and consumed results") {
    withDiscardedErr {
      val bare = char('a')
      val traceFail = bare.trace("t").run("b")
      val debugFail = bare.debug("d").run("b")
      assert(traceFail.isFailure)
      assert(debugFail.isFailure)
      assertEquals(traceFail, org.ardaproject.rumil.runtime.runRecursive(bare.trace("t"), "b"))
      assertEquals(debugFail, org.ardaproject.rumil.runtime.runRecursive(bare.debug("d"), "b"))

      val partialBase = (char('a') ~ char('b')).map(_ => "ab").recover(succeed("x"))
      val tracePartial = partialBase.trace("tp").run("ac")
      val debugPartial = partialBase.debug("dp").run("ac")
      assert(tracePartial.isPartial)
      assert(debugPartial.isPartial)
      assertEquals(tracePartial.toOption, Some("x"))
      assertEquals(debugPartial.toOption, Some("x"))
      assertEquals(consumedOf(tracePartial), 0)
      assertEquals(consumedOf(debugPartial), 0)
      assertEquals(
        tracePartial,
        org.ardaproject.rumil.runtime.runRecursive(partialBase.trace("tp"), "ac")
      )
      assertEquals(
        debugPartial,
        org.ardaproject.rumil.runtime.runRecursive(partialBase.debug("dp"), "ac")
      )

      val ok = string("abc").trace("t").debug("d").run("abc")
      assertEquals(ok.toOption, Some("abc"))
      assertEquals(consumedOf(ok), 3)
    }
  }

  test("MemoFrame preserves failure, partial, and consumed results") {
    val memoFailParser = char('a').memoize
    val memoFail = memoFailParser.run("x")
    assert(memoFail.isFailure)
    assertEquals(memoFail, org.ardaproject.rumil.runtime.runRecursive(memoFailParser, "x"))

    val memoPartialParser = (char('a') ~ char('b')).memoize.recover(succeed(('x', 'x')))
    val memoPartial = memoPartialParser.run("ac")
    assert(memoPartial.isPartial)
    assertEquals(memoPartial.toOption, Some(('x', 'x')))
    assertEquals(consumedOf(memoPartial), 0)
    assertEquals(
      memoPartial,
      org.ardaproject.rumil.runtime.runRecursive(memoPartialParser, "ac")
    )

    lazy val expr: Parser[ParseError, Int] = rule {
      (expr ~ char('+') ~ digit.map(_.asDigit)).map { case ((a, _), b) => a + b } |
        digit.map(_.asDigit)
    }
    val ruleOk = expr.run("1+2+3")
    assertEquals(ruleOk.toOption, Some(6))
    assertEquals(consumedOf(ruleOk), 5)
    assertEquals(ruleOk, org.ardaproject.rumil.runtime.runRecursive(expr, "1+2+3"))

    val ruleFailParser = rule(char('a'))
    val ruleFail = ruleFailParser.run("b")
    assert(ruleFail.isFailure)
    assertEquals(ruleFail, org.ardaproject.rumil.runtime.runRecursive(ruleFailParser, "b"))

    val rulePartialParser =
      rule((char('a') ~ char('b')).map(_ => "ab").recover(succeed("x")))
    val rulePartial = rulePartialParser.run("ac")
    assert(rulePartial.isPartial)
    assertEquals(rulePartial.toOption, Some("x"))
    assertEquals(consumedOf(rulePartial), 0)
    assertEquals(
      rulePartial,
      org.ardaproject.rumil.runtime.runRecursive(rulePartialParser, "ac")
    )
  }

  test("InternedGreenFrame preserves failure, partial, and consumed results") {
    val leafA: GreenNode = Token(TokenKind.Identifier, "a")
    val tokenParser = internToken(char('a').map(_ => leafA))
    val tokenFail = tokenParser.run("b")
    assert(tokenFail.isFailure)
    assertEquals(tokenFail, org.ardaproject.rumil.runtime.runRecursive(tokenParser, "b"))
    val tokenOk = tokenParser.run("a")
    assertEquals(tokenOk.toOption, Some(leafA))
    assertEquals(consumedOf(tokenOk), 1)

    val tokenPartialParser = internToken(
      (char('a') ~ char('b')).map(_ => leafA).recover(succeed(leafA))
    )
    val tokenPartial = tokenPartialParser.run("ac")
    assert(tokenPartial.isPartial)
    assertEquals(tokenPartial.toOption, Some(leafA))
    assertEquals(consumedOf(tokenPartial), 0)
    assertEquals(
      tokenPartial,
      org.ardaproject.rumil.runtime.runRecursive(tokenPartialParser, "ac")
    )

    val treeLeaf = GreenNode.treeOfVec(SyntaxKind.Expression, Vector(leafA))
    val treeParser = internTree(char('z').map(_ => treeLeaf))
    val treeFail = treeParser.run("b")
    assert(treeFail.isFailure)
    assertEquals(treeFail, org.ardaproject.rumil.runtime.runRecursive(treeParser, "b"))
    val treeOk = treeParser.run("z")
    assertEquals(treeOk.toOption, Some(treeLeaf))
    assertEquals(consumedOf(treeOk), 1)

    val treePartialParser = internTree(
      (char('a') ~ char('b')).map(_ => treeLeaf).recover(succeed(treeLeaf))
    )
    val treePartial = treePartialParser.run("ac")
    assert(treePartial.isPartial)
    assertEquals(treePartial.toOption, Some(treeLeaf))
    assertEquals(consumedOf(treePartial), 0)
    assertEquals(
      treePartial,
      org.ardaproject.rumil.runtime.runRecursive(treePartialParser, "ac")
    )
  }
}
