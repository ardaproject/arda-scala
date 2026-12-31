package org.ardaproject.sarati.xpath

import munit.FunSuite

import org.ardaproject.sarati.ast.xml.*

class XPathStackSafetyTests extends FunSuite {

  private val depth = 50_000

  private def simpleDoc(): XmlDocument = {
    val leaf = XmlNode.Element(qname("r"), List.empty, List(XmlNode.Text("x")))
    (version = "1.0", encoding = Some("UTF-8"), standalone = None, root = leaf)
  }

  private def deepXmlDocument(levels: Int): XmlDocument = {
    var node: XmlNode = XmlNode.Element(
      qname("leaf"),
      List.empty,
      List(
        XmlNode.Text("start"),
        XmlNode.CData("middle"),
        XmlNode.Comment("ignored"),
        XmlNode.ProcessingInstruction("pi", "ignored"),
        XmlNode.Text("end")
      )
    )
    var i = 0
    while i < levels do {
      node = XmlNode.Element(qname("n"), List.empty, List(node))
      i += 1
    }
    (version = "1.0", encoding = Some("UTF-8"), standalone = None, root = node)
  }

  private def evalNumber(doc: XmlDocument, expr: XPathExpr): Double =
    XPathEval.eval(expr, doc) match {
      case Right(XPathValue.Number(n)) => n
      case Left(_) => fail("expected a number result, got an error")
      case Right(_) => fail("expected a number result")
    }

  private def evalBool(doc: XmlDocument, expr: XPathExpr): Boolean =
    XPathEval.eval(expr, doc) match {
      case Right(XPathValue.Bool(b)) => b
      case Left(_) => fail("expected a boolean result, got an error")
      case Right(_) => fail("expected a boolean result")
    }

  private def evalString(doc: XmlDocument, expr: XPathExpr): String =
    XPathEval.eval(expr, doc) match {
      case Right(XPathValue.Str(s)) => s
      case Left(_) => fail("expected a string result, got an error")
      case Right(_) => fail("expected a string result")
    }

  private def evalNodeSetOrders(doc: XmlDocument, expr: XPathExpr): List[Int] =
    XPathEval.eval(expr, doc) match {
      case Right(XPathValue.NodeSet(ns)) => ns.map(_.order)
      case Left(_) => fail("expected a node-set result, got an error")
      case Right(_) => fail("expected a node-set result")
    }

  private def negChain(levels: Int): XPathExpr = {
    var expr: XPathExpr = XPathExpr.Number(7.0)
    var i = 0
    while i < levels do {
      expr = XPathExpr.Negation(expr)
      i += 1
    }
    expr
  }

  private def negAround(levels: Int, inner: XPathExpr): XPathExpr = {
    var expr: XPathExpr = inner
    var i = 0
    while i < levels do {
      expr = XPathExpr.Negation(expr)
      i += 1
    }
    expr
  }

  private def mixedBinaryChain(levels: Int): XPathExpr = {
    var expr: XPathExpr = XPathExpr.Number(1.0)
    var i = 0
    while i < levels do {
      expr = (i % 4) match {
        case 0 => XPathExpr.Arithmetic(expr, XPathExpr.Number(0.0), ArithOp.Mul)
        case 1 => XPathExpr.Comparison(expr, XPathExpr.Literal("not-a-number"), BinaryOp.Lt)
        case 2 => XPathExpr.Or(expr, XPathExpr.Number(1.0))
        case _ => XPathExpr.And(expr, XPathExpr.Number(0.0))
      }
      i += 1
    }
    expr
  }

  private def unionChain(levels: Int): XPathExpr = {
    val documentPath = XPathExpr.Path(isAbsolute = true, List.empty)
    var expr: XPathExpr = documentPath
    var i = 0
    while i < levels do {
      expr = XPathExpr.Union(expr, documentPath)
      i += 1
    }
    expr
  }

  private def filterChain(levels: Int): XPathExpr = {
    val primary = XPathExpr.Path(isAbsolute = true, List.empty)
    val predicate = XPathExpr.And(
      XPathExpr.Comparison(
        XPathExpr.FunctionCall("position", List.empty),
        XPathExpr.Number(1.0),
        BinaryOp.Eq
      ),
      XPathExpr.Comparison(
        XPathExpr.FunctionCall("last", List.empty),
        XPathExpr.Number(1.0),
        BinaryOp.Eq
      )
    )
    var expr: XPathExpr = primary
    var i = 0
    while i < levels do {
      expr = XPathExpr.Filter(expr, List(predicate), List.empty)
      i += 1
    }
    expr
  }

  private def functionCallChain(levels: Int): XPathExpr = {
    var expr: XPathExpr = XPathExpr.Number(1.0)
    var i = 0
    while i < levels do {
      expr = XPathExpr.FunctionCall("number", List(expr))
      i += 1
    }
    expr
  }

  test("descendantText and stringValue handle a 50,000-depth document") {
    val wrapped = wrapDocument(deepXmlDocument(depth))
    val expected = "startmiddleend"
    assertEquals(XPathEval.descendantText(wrapped), expected)
    assertEquals(XPathEval.stringValue(wrapped), expected)
    assertEquals(XPathEval.stringValue(wrapped.root), expected)
  }

  test("negation chain evaluates at 50,000 depth") {
    assertEquals(evalNumber(simpleDoc(), negChain(depth)), 7.0)
  }

  test("mixed binary expression chain evaluates at 50,000 depth") {
    assertEquals(evalBool(simpleDoc(), mixedBinaryChain(depth)), false)
  }

  test("union chain evaluates at 50,000 depth") {
    assertEquals(evalNodeSetOrders(simpleDoc(), unionChain(depth)), List(0))
  }

  test("filter chain evaluates nested predicates at 50,000 depth") {
    assertEquals(evalNodeSetOrders(simpleDoc(), filterChain(depth)), List(0))
  }

  test("function call chain evaluates at 50,000 depth") {
    assertEquals(evalNumber(simpleDoc(), functionCallChain(depth)), 1.0)
  }

  test("multi-argument function receives a deep expression argument at 50,000 depth") {
    val expr = XPathExpr.FunctionCall("concat", List(functionCallChain(depth), XPathExpr.Literal("!")))
    assertEquals(evalString(simpleDoc(), expr), "1!")
  }

  test("evalSteps handles a 50,000-step path") {
    val wrapped = wrapDocument(simpleDoc())
    val selfStep = Step(Axis.Self, NodeTest.Node, List.empty)
    val steps = List.fill(depth)(selfStep)
    val expr = XPathExpr.Path(isAbsolute = false, steps)
    XPathEval.eval(expr, Context(wrapped.root, 1, 1)) match {
      case Right(XPathValue.NodeSet(ns)) =>
        assertEquals(ns.length, 1)
        assertEquals(ns.head.order, 1)
      case Left(_) => fail("expected a node-set result, got an error")
      case Right(_) => fail("expected a node-set result")
    }
  }

  test("deep step predicate evaluates at 50,000 depth") {
    val wrapped = wrapDocument(simpleDoc())
    val predicate = XPathExpr.Comparison(negChain(depth), XPathExpr.Number(7.0), BinaryOp.Eq)
    val step = Step(Axis.Self, NodeTest.Node, List(predicate))
    val expr = XPathExpr.Path(isAbsolute = false, List(step))
    XPathEval.eval(expr, Context(wrapped.root, 1, 1)) match {
      case Right(XPathValue.NodeSet(ns)) =>
        assertEquals(ns.map(_.order), List(1))
      case Left(_) => fail("expected a node-set result, got an error")
      case Right(_) => fail("expected a node-set result")
    }
  }

  test("deep invalid union operands propagate an error at 50,000 depth") {
    val inner = XPathExpr.Union(XPathExpr.Number(1.0), XPathExpr.Number(2.0))
    val expr = negAround(depth - 1, inner)
    XPathEval.eval(expr, simpleDoc()) match {
      case Left(XPathError.Invalid(_)) => ()
      case Left(_) => fail("expected Invalid, got another error")
      case Right(_) => fail("expected Invalid, got a value")
    }
  }

  test("deep invalid filter primary propagates an error at 50,000 depth") {
    val inner = XPathExpr.Filter(XPathExpr.Number(1.0), List(XPathExpr.Number(1.0)), List.empty)
    val expr = negAround(depth - 1, inner)
    XPathEval.eval(expr, simpleDoc()) match {
      case Left(XPathError.Invalid(_)) => ()
      case Left(_) => fail("expected Invalid, got another error")
      case Right(_) => fail("expected Invalid, got a value")
    }
  }

  test("deep invalid function arity propagates an error at 50,000 depth") {
    var expr: XPathExpr = XPathExpr.FunctionCall("count", List.empty)
    var i = 1
    while i < depth do {
      expr = XPathExpr.FunctionCall("number", List(expr))
      i += 1
    }
    XPathEval.eval(expr, simpleDoc()) match {
      case Left(XPathError.Invalid(_)) => ()
      case Left(_) => fail("expected Invalid, got another error")
      case Right(_) => fail("expected Invalid, got a value")
    }
  }
}
