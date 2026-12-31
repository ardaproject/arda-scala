package org.ardaproject.rumil.parsers.xpath

import munit.FunSuite

import org.ardaproject.rumil.core.*
import org.ardaproject.rumil.syntax.*
import org.ardaproject.sarati.ast.xml.*
import org.ardaproject.sarati.xpath.*

class XPathStackSafetyTests extends FunSuite {

  private val depth = 50_000

  private def simpleDoc(): XmlDocument = {
    val leaf = XmlNode.Element(qname("r"), List.empty, List(XmlNode.Text("x")))
    (version = "1.0", encoding = Some("UTF-8"), standalone = None, root = leaf)
  }

  private def negChain(levels: Int): XPathExpr = {
    var expr: XPathExpr = XPathExpr.Number(1.0)
    var i = 0
    while i < levels do {
      expr = XPathExpr.Negation(expr)
      i += 1
    }
    expr
  }

  test("deep negation chain prints at 50,000 depth") {
    val expected = "-" * depth + "1"
    val printed = printXPath(negChain(depth))
    assertEquals(printed.length, depth + 1)
    assertEquals(printed, expected)
  }

  test("deep mixed expression prints at 50,000 depth with expected content") {
    val stepName = NodeTest.Name(NameTest.Named(None, "b"))
    val pathName = NodeTest.Name(NameTest.Named(None, "a"))
    var expr: XPathExpr = XPathExpr.Number(1.0)
    // Each wrapper transform is tracked independently of printXPath: prefixes are collected in
    // application order and reversed before the base "1", suffixes are appended in application
    // order. Swapping operands, changing an operator token, or altering filter/path/function text
    // changes the expected string even when the total length is unchanged.
    val prefixes = scala.collection.mutable.ArrayBuffer.empty[String]
    val suffixes = scala.collection.mutable.ArrayBuffer.empty[String]
    var i = 0
    while i < depth do {
      (i % 9) match {
        case 0 =>
          expr = XPathExpr.Or(expr, XPathExpr.Number(1.0))
          suffixes += " or 1"
        case 1 =>
          expr = XPathExpr.And(expr, XPathExpr.Number(0.0))
          suffixes += " and 0"
        case 2 =>
          expr = XPathExpr.Comparison(expr, XPathExpr.Literal("x"), BinaryOp.Lt)
          suffixes += " < 'x'"
        case 3 =>
          expr = XPathExpr.Arithmetic(expr, XPathExpr.Number(0.0), ArithOp.Mul)
          suffixes += " * 0"
        case 4 =>
          expr = XPathExpr.Negation(expr)
          prefixes += "-"
        case 5 =>
          expr = XPathExpr.Union(expr, XPathExpr.Path(isAbsolute = true, List.empty))
          suffixes += " | /"
        case 6 =>
          expr = XPathExpr.Filter(
            expr,
            List(XPathExpr.Number(1.0)),
            List(Step(Axis.Child, stepName, List(XPathExpr.Number(2.0))))
          )
          prefixes += "("
          suffixes += ")[1]/b[2]"
        case 7 =>
          expr = XPathExpr.FunctionCall("number", List(expr))
          prefixes += "number("
          suffixes += ")"
        case _ =>
          expr = XPathExpr.Path(isAbsolute = false, List(Step(Axis.Child, pathName, List(expr))))
          prefixes += "a["
          suffixes += "]"
      }
      i += 1
    }
    val expectedBuilder = new StringBuilder
    var p = prefixes.length - 1
    while p >= 0 do {
      expectedBuilder.append(prefixes(p))
      p -= 1
    }
    expectedBuilder.append('1')
    var s = 0
    while s < suffixes.length do {
      expectedBuilder.append(suffixes(s))
      s += 1
    }
    val expected = expectedBuilder.toString
    val printed = printXPath(expr)
    assertEquals(
      printed.length,
      expected.length,
      "printed length differs from the independently built expected string"
    )
    assertEquals(printed, expected)
  }

  test("parseXPath handles 50,000 unary negation depth") {
    val result = parseXPath("-" * depth + "1")
    assert(result.isSuccess, "expected a successful parse")
  }

  test("parseXPath and XPathEval handle 50,000 unary negation depth") {
    parseXPath("-" * depth + "1") match {
      case Result.Success(expr, _) =>
        XPathEval.eval(expr, simpleDoc()) match {
          case Right(XPathValue.Number(value)) => assertEquals(value, 1.0)
          case Left(_) => fail("expected a number result, got an error")
          case Right(_) => fail("expected a number result")
        }
      case _ => fail("expected a successful parse")
    }
  }
}
