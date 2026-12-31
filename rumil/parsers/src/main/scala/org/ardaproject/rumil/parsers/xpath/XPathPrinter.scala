package org.ardaproject.rumil.parsers.xpath

import org.ardaproject.sarati.xpath.*

/** Prints an [[XPathExpr]] back to text in a canonical abbreviated form: `.` for `self::node()`,
  * `..` for `parent::node()`, `@` for the attribute axis, `//` for `descendant-or-self::node()`, an
  * omitted `child::`, and full `axis::test` otherwise.
  *
  * Traversal uses an explicit heap worklist, so expression depth is limited by the heap and does
  * not consume the calling stack. The stack-safety tests cover 50,000-depth expressions, and the
  * probe ladder reached 1M depth at `-Xss1m` under `-Xmx2g` with no stack ceiling. The output is
  * unchanged from the recursive printer. [[printXPath]] materializes the complete printed string in
  * memory.
  *
  * The output reparses to the same AST for every parser-reachable expression. Two exceptions are
  * inherent to XPath 1.0, both unreachable from [[parseXPath]]: a negative `XPathExpr.Number` (the
  * grammar has no signed literals — it prints via [[XPathEval.formatNumber]] and reparses as unary
  * negation), and a literal containing both quote kinds (XPath 1.0 literals cannot represent one;
  * it prints single-quote-delimited).
  */
def printXPath(expr: XPathExpr): String = {
  val builder = new StringBuilder
  val worklist = new scala.collection.mutable.ArrayDeque[PrintTask]
  worklist.append(PrintTask.Expr(expr))
  while worklist.nonEmpty do {
    worklist.removeLast() match {
      case PrintTask.Expr(current) => enqueueExpr(current, worklist)
      case PrintTask.Steps(steps) => enqueueSteps(steps, worklist)
      case PrintTask.StepTask(step) => enqueueStep(step, worklist)
      case PrintTask.Text(text) => builder.append(text)
    }
  }
  builder.toString
}

private enum PrintTask {
  case Expr(expr: XPathExpr)
  case Steps(steps: List[Step])
  case StepTask(step: Step)
  case Text(text: String)
}

private def enqueueExpr(
  expr: XPathExpr,
  worklist: scala.collection.mutable.ArrayDeque[PrintTask]
): Unit = expr match {
  case XPathExpr.Or(left, right) =>
    worklist.append(PrintTask.Expr(right))
    worklist.append(PrintTask.Text(" or "))
    worklist.append(PrintTask.Expr(left))
  case XPathExpr.And(left, right) =>
    worklist.append(PrintTask.Expr(right))
    worklist.append(PrintTask.Text(" and "))
    worklist.append(PrintTask.Expr(left))
  case XPathExpr.Comparison(left, right, op) =>
    worklist.append(PrintTask.Expr(right))
    worklist.append(PrintTask.Text(s" ${comparisonOperator(op)} "))
    worklist.append(PrintTask.Expr(left))
  case XPathExpr.Arithmetic(left, right, op) =>
    worklist.append(PrintTask.Expr(right))
    worklist.append(PrintTask.Text(s" ${arithmeticOperator(op)} "))
    worklist.append(PrintTask.Expr(left))
  case XPathExpr.Negation(inner) =>
    worklist.append(PrintTask.Expr(inner))
    worklist.append(PrintTask.Text("-"))
  case XPathExpr.Union(left, right) =>
    worklist.append(PrintTask.Expr(right))
    worklist.append(PrintTask.Text(" | "))
    worklist.append(PrintTask.Expr(left))
  case XPathExpr.Path(isAbsolute, steps) =>
    if steps.nonEmpty then worklist.append(PrintTask.Steps(steps))
    if isAbsolute then worklist.append(PrintTask.Text("/"))
  case XPathExpr.Filter(primary, predicates, steps) =>
    if steps.nonEmpty then worklist.append(PrintTask.Steps(steps))
    if steps.nonEmpty then worklist.append(PrintTask.Text("/"))
    predicates.reverseIterator.foreach { predicate =>
      worklist.append(PrintTask.Text("]"))
      worklist.append(PrintTask.Expr(predicate))
      worklist.append(PrintTask.Text("["))
    }
    worklist.append(PrintTask.Text(")"))
    worklist.append(PrintTask.Expr(primary))
    worklist.append(PrintTask.Text("("))
  case XPathExpr.Literal(value) => worklist.append(PrintTask.Text(quoteLiteral(value)))
  case XPathExpr.Number(value) => worklist.append(PrintTask.Text(XPathEval.formatNumber(value)))
  case XPathExpr.VariableRef(name) => worklist.append(PrintTask.Text(s"$$$name"))
  case XPathExpr.FunctionCall(name, args) =>
    worklist.append(PrintTask.Text(")"))
    var isFirst = true
    args.reverseIterator.foreach { arg =>
      if !isFirst then worklist.append(PrintTask.Text(", "))
      worklist.append(PrintTask.Expr(arg))
      isFirst = false
    }
    worklist.append(PrintTask.Text(s"$name("))
}

private def enqueueSteps(
  steps: List[Step],
  worklist: scala.collection.mutable.ArrayDeque[PrintTask]
): Unit = {
  var isFirst = true
  steps.reverseIterator.foreach { step =>
    if !isFirst then worklist.append(PrintTask.Text("/"))
    worklist.append(PrintTask.StepTask(step))
    isFirst = false
  }
}

/** One step; bare `self::node()`/`parent::node()`/`descendant-or-self::node()` print as `.`, `..`
  * and the empty `//` glue respectively — only without predicates, which the abbreviated forms
  * cannot carry per the Step grammar.
  */
private def enqueueStep(
  step: Step,
  worklist: scala.collection.mutable.ArrayDeque[PrintTask]
): Unit = {
  val test = printTest(step.test)
  val bare = step.test == NodeTest.Node && step.predicates.isEmpty
  step.axis match {
    case Axis.Self if bare => worklist.append(PrintTask.Text("."))
    case Axis.Parent if bare => worklist.append(PrintTask.Text(".."))
    case Axis.DescendantOrSelf if bare => ()
    case axis =>
      step.predicates.reverseIterator.foreach { predicate =>
        worklist.append(PrintTask.Text("]"))
        worklist.append(PrintTask.Expr(predicate))
        worklist.append(PrintTask.Text("["))
      }
      worklist.append(PrintTask.Text(test))
      val prefix = axis match {
        case Axis.Child => ""
        case Axis.Attribute => "@"
        case other => s"${axisName(other)}::"
      }
      if prefix.nonEmpty then worklist.append(PrintTask.Text(prefix))
  }
}

private def printTest(test: NodeTest): String = test match {
  case NodeTest.Name(NameTest.Any) => "*"
  case NodeTest.Name(NameTest.AnyLocalInNamespace(prefix)) => s"$prefix:*"
  case NodeTest.Name(NameTest.AnyNamespace(local)) => s"*:$local"
  case NodeTest.Name(NameTest.Named(None, local)) => local
  case NodeTest.Name(NameTest.Named(Some(prefix), local)) => s"$prefix:$local"
  case NodeTest.Node => "node()"
  case NodeTest.Text => "text()"
  case NodeTest.Comment => "comment()"
  case NodeTest.ProcessingInstruction(None) => "processing-instruction()"
  case NodeTest.ProcessingInstruction(Some(lit)) => s"processing-instruction(${quoteLiteral(lit)})"
}

private def comparisonOperator(op: BinaryOp): String = op match {
  case BinaryOp.Eq => "="
  case BinaryOp.Ne => "!="
  case BinaryOp.Lt => "<"
  case BinaryOp.Le => "<="
  case BinaryOp.Gt => ">"
  case BinaryOp.Ge => ">="
}

private def arithmeticOperator(op: ArithOp): String = op match {
  case ArithOp.Add => "+"
  case ArithOp.Sub => "-"
  case ArithOp.Mul => "*"
  case ArithOp.Div => "div"
  case ArithOp.Mod => "mod"
}

private val axisName: Map[Axis, String] = Map(
  Axis.Child -> "child",
  Axis.Descendant -> "descendant",
  Axis.Parent -> "parent",
  Axis.Ancestor -> "ancestor",
  Axis.FollowingSibling -> "following-sibling",
  Axis.PrecedingSibling -> "preceding-sibling",
  Axis.Following -> "following",
  Axis.Preceding -> "preceding",
  Axis.Attribute -> "attribute",
  Axis.Namespace -> "namespace",
  Axis.Self -> "self",
  Axis.DescendantOrSelf -> "descendant-or-self",
  Axis.AncestorOrSelf -> "ancestor-or-self"
)

/** `'...'` unless the value itself contains `'`, then `"..."`. A value containing both quote kinds
  * has no XPath 1.0 representation; it prints single-quote-delimited (lossy).
  */
private def quoteLiteral(value: String): String =
  if !value.contains('\'') then s"'$value'" else s""""$value""""
