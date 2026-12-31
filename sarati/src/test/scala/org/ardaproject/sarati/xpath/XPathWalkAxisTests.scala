package org.ardaproject.sarati.xpath

import munit.FunSuite

import org.ardaproject.sarati.ast.xml.*

class XPathWalkAxisTests extends FunSuite {

  private def attr(local: String, value: String): (QName, String) = (qname(local), value)

  private lazy val richWrapped: Document = {
    val b = XmlNode.Element(
      qname("b"),
      List(attr("z", "3")),
      List(XmlNode.Text("t2"))
    )
    val a = XmlNode.Element(
      qname("a"),
      List(attr("x", "1")),
      List(
        XmlNode.Text("t1"),
        XmlNode.Comment("c"),
        XmlNode.ProcessingInstruction("pi", "d"),
        b
      )
    )
    val c = XmlNode.Element(
      qname("c"),
      List(attr("w", "4")),
      List(XmlNode.Text("t3"), XmlNode.ProcessingInstruction("q", "r"))
    )
    val root = XmlNode.Element(qname("r"), List(attr("k", "0")), List(a, c))
    val raw: XmlDocument = (version = "1.0", encoding = Some("UTF-8"), standalone = None, root = root)
    wrapDocument(raw)
  }

  private def element(local: String): ElementNode =
    richWrapped.allNodes.collectFirst {
      case e: ElementNode if e.name.localName == local => e
    }.getOrElse(fail(s"missing element $local"))

  private def textNode(value: String): TextNode =
    richWrapped.allNodes.collectFirst {
      case t: TextNode if t.text == value => t
    }.getOrElse(fail(s"missing text $value"))

  private def commentNode(value: String): CommentNode =
    richWrapped.allNodes.collectFirst {
      case c: CommentNode if c.text == value => c
    }.getOrElse(fail(s"missing comment $value"))

  private def piNode(target: String): PiNode =
    richWrapped.allNodes.collectFirst {
      case p: PiNode if p.target == target => p
    }.getOrElse(fail(s"missing pi $target"))

  private def describe(n: XNode): String = n match {
    case e: ElementNode => s"E:${e.name.localName}@${e.order}"
    case a: AttributeNode => s"A:${a.name.localName}=${a.value}"
    case t: TextNode => s"T:${t.text}@${t.order}"
    case c: CommentNode => s"C:${c.text}@${c.order}"
    case p: PiNode => s"P:${p.target}@${p.order}"
    case _: Document => "D@0"
  }

  private def axis(axis: Axis, ctx: XNode): List[String] =
    XPathEval.walkAxis(axis, ctx).map(describe)

  private val allRichNodes = List(
    "E:r@1",
    "A:k=0",
    "E:a@3",
    "A:x=1",
    "T:t1@5",
    "C:c@6",
    "P:pi@7",
    "E:b@8",
    "A:z=3",
    "T:t2@10",
    "E:c@11",
    "A:w=4",
    "T:t3@13",
    "P:q@14"
  )

  test("descendant and descendant-or-self keep interval order over a mixed fixture") {
    val doc = richWrapped
    val root = element("r")
    val a = element("a")
    val b = element("b")
    val t1 = textNode("t1")

    assertEquals(axis(Axis.Descendant, doc), allRichNodes)
    assertEquals(axis(Axis.DescendantOrSelf, doc), "D@0" :: allRichNodes)

    assertEquals(
      axis(Axis.Descendant, root),
      List(
        "E:a@3",
        "A:x=1",
        "T:t1@5",
        "C:c@6",
        "P:pi@7",
        "E:b@8",
        "A:z=3",
        "T:t2@10",
        "E:c@11",
        "A:w=4",
        "T:t3@13",
        "P:q@14"
      )
    )
    assertEquals(axis(Axis.DescendantOrSelf, root), "E:r@1" :: axis(Axis.Descendant, root))

    assertEquals(
      axis(Axis.Descendant, a),
      List("T:t1@5", "C:c@6", "P:pi@7", "E:b@8", "A:z=3", "T:t2@10")
    )
    assertEquals(axis(Axis.DescendantOrSelf, a), "E:a@3" :: axis(Axis.Descendant, a))

    assertEquals(axis(Axis.Descendant, b), List("T:t2@10"))
    assertEquals(axis(Axis.DescendantOrSelf, b), List("E:b@8", "T:t2@10"))

    assertEquals(axis(Axis.Descendant, t1), List.empty)
    assertEquals(axis(Axis.DescendantOrSelf, t1), List("T:t1@5"))
  }

  test("following and preceding exclude ancestors and descendants at every context kind") {
    val doc = richWrapped
    val root = element("r")
    val a = element("a")
    val b = element("b")
    val t1 = textNode("t1")
    val cText = textNode("t3")
    val comment = commentNode("c")
    val pi = piNode("pi")
    val attrX = a.attributes.find(_.name.localName == "x").getOrElse(fail("missing attribute x"))

    assertEquals(axis(Axis.Following, doc), List.empty)
    assertEquals(axis(Axis.Preceding, doc), List.empty)
    assertEquals(axis(Axis.Following, root), List.empty)
    assertEquals(axis(Axis.Preceding, root), List.empty)

    assertEquals(axis(Axis.Following, a), List("E:c@11", "T:t3@13", "P:q@14"))
    assertEquals(axis(Axis.Preceding, a), List.empty)

    assertEquals(axis(Axis.Following, b), List("E:c@11", "T:t3@13", "P:q@14"))
    assertEquals(axis(Axis.Preceding, b), List("P:pi@7", "C:c@6", "T:t1@5"))

    assertEquals(
      axis(Axis.Following, t1),
      List("C:c@6", "P:pi@7", "E:b@8", "T:t2@10", "E:c@11", "T:t3@13", "P:q@14")
    )
    assertEquals(axis(Axis.Preceding, t1), List.empty)

    assertEquals(axis(Axis.Following, cText), List("P:q@14"))
    assertEquals(axis(Axis.Preceding, cText), List("T:t2@10", "E:b@8", "P:pi@7", "C:c@6", "T:t1@5", "E:a@3"))

    assertEquals(
      axis(Axis.Following, comment),
      List("P:pi@7", "E:b@8", "T:t2@10", "E:c@11", "T:t3@13", "P:q@14")
    )
    assertEquals(axis(Axis.Preceding, comment), List("T:t1@5"))

    assertEquals(
      axis(Axis.Following, pi),
      List("E:b@8", "T:t2@10", "E:c@11", "T:t3@13", "P:q@14")
    )
    assertEquals(axis(Axis.Preceding, pi), List("C:c@6", "T:t1@5"))

    // Attribute context: containment is false for non-element ancestors, and attribute candidates
    // stay excluded from both axes.
    assertEquals(axis(Axis.Descendant, attrX), List.empty)
    assertEquals(axis(Axis.DescendantOrSelf, attrX), List("A:x=1"))
    assertEquals(
      axis(Axis.Following, attrX),
      List("T:t1@5", "C:c@6", "P:pi@7", "E:b@8", "T:t2@10", "E:c@11", "T:t3@13", "P:q@14")
    )
    assertEquals(axis(Axis.Preceding, attrX), List.empty)
  }

  test("parent and ancestor navigation stays on the parent chain") {
    val doc = richWrapped
    assertEquals(axis(Axis.Parent, doc), List.empty)
    assertEquals(axis(Axis.Ancestor, doc), List.empty)
    assertEquals(axis(Axis.AncestorOrSelf, doc), List("D@0"))

    val root = element("r")
    assertEquals(axis(Axis.Parent, root), List("D@0"))
    assertEquals(axis(Axis.Ancestor, root), List("D@0"))
    assertEquals(axis(Axis.AncestorOrSelf, root), List("E:r@1", "D@0"))

    val a = element("a")
    assertEquals(axis(Axis.Parent, a), List("E:r@1"))
    assertEquals(axis(Axis.Ancestor, a), List("E:r@1", "D@0"))
    assertEquals(axis(Axis.AncestorOrSelf, a), List("E:a@3", "E:r@1", "D@0"))

    val b = element("b")
    assertEquals(axis(Axis.Parent, b), List("E:a@3"))
    assertEquals(axis(Axis.Ancestor, b), List("E:a@3", "E:r@1", "D@0"))
    assertEquals(axis(Axis.AncestorOrSelf, b), List("E:b@8", "E:a@3", "E:r@1", "D@0"))

    val t1 = textNode("t1")
    assertEquals(axis(Axis.Parent, t1), List("E:a@3"))
    assertEquals(axis(Axis.Ancestor, t1), List("E:a@3", "E:r@1", "D@0"))

    assertEquals(axis(Axis.Parent, commentNode("c")), List("E:a@3"))
    assertEquals(axis(Axis.Parent, piNode("pi")), List("E:a@3"))
  }

  test("walkAxis scales linearly with deep documents") {
    val lowDepth = 10000
    val highDepth = 40000
    val reps = 100

    def deepDocument(depth: Int): XmlDocument = {
      var node: XmlNode = XmlNode.Element(qname("leaf"), List.empty, List.empty)
      var i = 0
      while i < depth do {
        node = XmlNode.Element(qname("n"), List.empty, List(node))
        i += 1
      }
      (version = "1.0", encoding = Some("UTF-8"), standalone = None, root = node)
    }

    def axisWork(wrapped: Document, leaf: XNode): Int =
      XPathEval.walkAxis(Axis.Descendant, wrapped.root).length +
        XPathEval.walkAxis(Axis.DescendantOrSelf, wrapped.root).length +
        XPathEval.walkAxis(Axis.Following, wrapped.root).length +
        XPathEval.walkAxis(Axis.Preceding, leaf).length

    def checkChain(nodes: List[XNode], firstOrder: Int, count: Int, endOrder: Int): Unit = {
      assertEquals(nodes.length, count)
      val it = nodes.iterator
      var expected = firstOrder
      while it.hasNext do {
        it.next() match {
          case e: ElementNode =>
            assertEquals(e.order, expected)
            assertEquals(e.endOrder, endOrder)
          case other => fail(s"expected chain element at order $expected, got $other")
        }
        expected += 1
      }
    }

    def verifyDeepAxisResults(wrapped: Document, depth: Int): Unit = {
      val leaf = wrapped.allNodes.last
      checkChain(
        XPathEval.walkAxis(Axis.Descendant, wrapped.root),
        firstOrder = 2,
        count = depth,
        endOrder = depth + 2
      )
      checkChain(
        XPathEval.walkAxis(Axis.DescendantOrSelf, wrapped.root),
        firstOrder = 1,
        count = depth + 1,
        endOrder = depth + 2
      )
      assertEquals(XPathEval.walkAxis(Axis.Following, wrapped.root).length, 0)
      assertEquals(XPathEval.walkAxis(Axis.Preceding, leaf).length, 0)
    }

    def timedReps(wrapped: Document, leaf: XNode): Long = {
      val start = System.nanoTime()
      var i = 0
      var acc = 0
      while i < reps do {
        acc += axisWork(wrapped, leaf)
        i += 1
      }
      val elapsed = System.nanoTime() - start
      assert(acc >= 0)
      elapsed
    }

    def median3(values: Seq[Long]): Long = {
      val sorted = values.sorted
      sorted(1)
    }

    // Build and wrap every document outside the timed regions.
    val lowDoc = wrapDocument(deepDocument(lowDepth))
    val highDoc = wrapDocument(deepDocument(highDepth))
    val lowLeaf = lowDoc.allNodes.last
    val highLeaf = highDoc.allNodes.last
    val warmDoc = wrapDocument(deepDocument(2500))
    val warmLeaf = warmDoc.allNodes.last

    // Early single-call caps per affected axis: fail fast if the O(n*depth) parent walk returns,
    // before verification, warmup, or repeated measurements can spend minutes.
    def earlyCap(axis: Axis, ctx: XNode, label: String): Double = {
      val start = System.nanoTime()
      val _ = XPathEval.walkAxis(axis, ctx)
      val ms = (System.nanoTime() - start) / 1e6
      assert(
        ms <= 250.0,
        s"walkAxis $label at $lowDepth took $ms ms on the first single measurement, over the 250 ms " +
          "early cap; expected linear sub-millisecond to a few ms, old parent-walk measured about " +
          "2500-2900 ms at 10k (4x depth projected about 40 s at 40k)"
      )
      ms
    }

    val firstLowMs = List(
      earlyCap(Axis.Descendant, lowDoc.root, "Descendant"),
      earlyCap(Axis.DescendantOrSelf, lowDoc.root, "DescendantOrSelf"),
      earlyCap(Axis.Following, lowDoc.root, "Following"),
      earlyCap(Axis.Preceding, lowLeaf, "Preceding")
    )

    verifyDeepAxisResults(lowDoc, lowDepth)
    verifyDeepAxisResults(highDoc, highDepth)

    var warm = 0
    while warm < 300 do {
      val acc = axisWork(warmDoc, warmLeaf)
      assert(acc > 0)
      warm += 1
    }

    val lowTimes = new scala.collection.mutable.ArrayBuffer[Long]
    val highTimes = new scala.collection.mutable.ArrayBuffer[Long]
    var i = 0
    while i < 3 do {
      lowTimes += timedReps(lowDoc, lowLeaf)
      highTimes += timedReps(highDoc, highLeaf)
      i += 1
    }

    val lowMedian = median3(lowTimes.toSeq)
    val highMedian = median3(highTimes.toSeq)
    assert(
      lowMedian > 0L,
      s"walkAxis at $lowDepth measured a zero median ($lowTimes); cannot compute a scaling ratio"
    )
    val ratio = highMedian.toDouble / lowMedian.toDouble
    val lowMs = lowTimes.map(_ / 1e6).mkString(", ")
    val highMs = highTimes.map(_ / 1e6).mkString(", ")
    val firstMs = firstLowMs.map(ms => String.format(java.util.Locale.US, "%.3f", ms)).mkString(", ")
    println(
      s"[walkAxis] low($lowDepth) ms=[$lowMs] high($highDepth) ms=[$highMs] " +
        s"lowMedianMs=${lowMedian / 1e6} highMedianMs=${highMedian / 1e6} ratio=$ratio " +
        s"firstLowSingleMs=[$firstMs]"
    )
    assert(
      ratio < 10.0,
      s"walkAxis scaling ratio median($highDepth)/median($lowDepth) = $ratio " +
        s"(medians $highMedian ns / $lowMedian ns, $reps calls per repetition); " +
        s"low times ms [$lowMs], high times ms [$highMs], first low single calls ms [$firstMs]; " +
        "expected linear ratio about 4, old O(n*depth) ratio about 16 or worse, bound 10"
    )
  }
}
