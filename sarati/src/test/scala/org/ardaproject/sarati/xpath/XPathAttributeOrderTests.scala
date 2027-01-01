package org.ardaproject.sarati.xpath

import munit.FunSuite

import org.ardaproject.sarati.ast.xml.*

class XPathAttributeOrderTests extends FunSuite {

  private def attr(local: String, value: String): (QName, String) = (qname(local), value)

  private def xmlDoc(root: XmlNode): XmlDocument =
    (version = "1.0", encoding = Some("UTF-8"), standalone = None, root = root)

  private def step(axis: Axis, test: NodeTest, preds: XPathExpr*): Step =
    Step(axis, test, preds.toList)

  private def named(local: String): NodeTest =
    NodeTest.Name(NameTest.Named(None, local))

  private def element(doc: Document, localName: String): ElementNode =
    doc.allNodes.collectFirst {
      case e: ElementNode if e.name.localName == localName => e
    }.getOrElse(fail(s"missing element $localName"))

  private def describe(n: XNode): String = n match {
    case e: ElementNode => s"E:${e.name.localName}@${e.order}"
    case a: AttributeNode => s"A:${a.name.localName}=${a.value}@${a.order}"
    case t: TextNode => s"T:${t.text}@${t.order}"
    case c: CommentNode => s"C:${c.text}@${c.order}"
    case p: PiNode => s"P:${p.target}@${p.order}"
    case _: Document => "D@0"
  }

  private def axis(axis: Axis, ctx: XNode): List[String] =
    XPathEval.walkAxis(axis, ctx).map(describe)

  private def evalAttrValues(doc: XmlDocument, expr: XPathExpr): List[String] =
    XPathEval.eval(expr, doc) match {
      case Right(XPathValue.NodeSet(ns)) =>
        ns.map {
          case a: AttributeNode => a.value
          case other => fail(s"expected attribute node, got $other")
        }
      case Left(err) => fail(s"expected node-set, got error $err")
      case Right(other) => fail(s"expected node-set, got $other")
    }

  private def evalOrders(doc: XmlDocument, expr: XPathExpr): List[Int] =
    XPathEval.eval(expr, doc) match {
      case Right(XPathValue.NodeSet(ns)) => ns.map(_.order)
      case Left(err) => fail(s"expected node-set, got error $err")
      case Right(other) => fail(s"expected node-set, got $other")
    }

  private lazy val reproRaw: XmlDocument =
    xmlDoc(
      XmlNode.Element(
        qname("r"),
        List(attr("k", "0")),
        List(XmlNode.Element(qname("a"), List(attr("x", "1")), List.empty))
      )
    )

  private lazy val multiRaw: XmlDocument =
    xmlDoc(
      XmlNode.Element(
        qname("r"),
        List(attr("a", "1"), attr("b", "2")),
        List(XmlNode.Element(qname("e"), List(attr("x", "1"), attr("y", "2")), List.empty))
      )
    )

  private lazy val withChildrenRaw: XmlDocument =
    xmlDoc(
      XmlNode.Element(
        qname("r"),
        List(attr("a", "1"), attr("b", "2")),
        List(
          XmlNode.Text("t"),
          XmlNode.Element(qname("e"), List(attr("x", "1"), attr("y", "2")), List(XmlNode.Text("u")))
        )
      )
    )

  private lazy val siblingRaw: XmlDocument =
    xmlDoc(
      XmlNode.Element(
        qname("r"),
        List(attr("k", "0")),
        List(
          XmlNode.Element(qname("a"), List(attr("x", "1")), List.empty),
          XmlNode.Element(qname("b"), List(attr("y", "2")), List.empty)
        )
      )
    )

  test("reproducer attributes receive consecutive document-order slots after their owner") {
    val doc = wrapDocument(reproRaw)
    val root = doc.root
    val a = element(doc, "a")
    val k = root.attributes.headOption.getOrElse(fail("missing attribute k"))
    val x = a.attributes.headOption.getOrElse(fail("missing attribute x"))

    assertEquals(doc.allNodes.map(_.order).toList, List(1, 2, 3, 4))
    assert(
      doc.allNodes.zipWithIndex.forall { case (n, i) => n.order == i + 1 },
      s"allNodes order/index mismatch: ${doc.allNodes.zipWithIndex.map((n, i) => (n.order, i))}"
    )
    assertEquals(root.order, 1)
    assertEquals(root.attributes.map(a => (a.name.localName, a.order)), List(("k", 2)))
    assertEquals(a.order, 3)
    assertEquals(a.attributes.map(a => (a.name.localName, a.order)), List(("x", 4)))

    assertEquals(k.parent, Some(root))
    assertEquals(doc.parentOf(k.order), Some(root))
    assertEquals(x.parent, Some(a))
    assertEquals(doc.parentOf(x.order), Some(a))

    assertEquals(root.endOrder, 5)
    assertEquals(a.endOrder, 5)
    assert(root.order < k.order && k.order < root.endOrder)
    assert(root.order < a.order && a.order < root.endOrder)
    assert(a.order < x.order && x.order < a.endOrder)
  }

  test("multi-attribute elements keep source attribute order and owning-element parents") {
    val doc = wrapDocument(multiRaw)
    val root = doc.root
    val e = element(doc, "e")

    assertEquals(doc.allNodes.map(_.order).toList, List(1, 2, 3, 4, 5, 6))
    assert(
      doc.allNodes.zipWithIndex.forall { case (n, i) => n.order == i + 1 },
      s"allNodes order/index mismatch: ${doc.allNodes.zipWithIndex.map((n, i) => (n.order, i))}"
    )
    assertEquals(root.order, 1)
    assertEquals(root.attributes.map(_.name.localName), List("a", "b"))
    assertEquals(root.attributes.map(_.order), List(2, 3))
    assertEquals(e.order, 4)
    assertEquals(e.attributes.map(_.name.localName), List("x", "y"))
    assertEquals(e.attributes.map(_.order), List(5, 6))

    root.attributes.foreach { a =>
      assertEquals(a.parent, Some(root))
      assertEquals(doc.parentOf(a.order), Some(root))
    }
    e.attributes.foreach { a =>
      assertEquals(a.parent, Some(e))
      assertEquals(doc.parentOf(a.order), Some(e))
    }
  }

  test("attribute slots fall inside the owner interval before its children") {
    val doc = wrapDocument(withChildrenRaw)
    val root = doc.root
    val e = element(doc, "e")
    val textT = root.children.headOption.getOrElse(fail("missing text child of r"))
    val textU = e.children.headOption.getOrElse(fail("missing text child of e"))

    assertEquals(doc.allNodes.map(_.order).toList, List(1, 2, 3, 4, 5, 6, 7, 8))
    assert(
      doc.allNodes.zipWithIndex.forall { case (n, i) => n.order == i + 1 },
      s"allNodes order/index mismatch: ${doc.allNodes.zipWithIndex.map((n, i) => (n.order, i))}"
    )
    assertEquals(root.endOrder, 9)
    assertEquals(e.endOrder, 9)
    assertEquals(root.attributes.map(_.order), List(2, 3))
    assertEquals(root.children.map(_.order), List(4, 5))
    assertEquals(e.attributes.map(_.order), List(6, 7))
    assertEquals(e.children.map(_.order), List(8))

    val rootAttrs = root.attributes
    val eAttrs = e.attributes
    rootAttrs.foreach { a =>
      assert(root.order < a.order && a.order < root.endOrder)
      assert(a.order < textT.order)
      assertEquals(doc.parentOf(a.order), Some(root))
    }
    eAttrs.foreach { a =>
      assert(e.order < a.order && a.order < e.endOrder)
      assert(a.order < textU.order)
      assertEquals(doc.parentOf(a.order), Some(e))
    }
  }

  test("XPath axes over reproducer attributes use the fixed order and parent chain") {
    val doc = wrapDocument(reproRaw)
    val root = doc.root
    val a = element(doc, "a")
    val k = root.attributes.headOption.getOrElse(fail("missing attribute k"))
    val x = a.attributes.headOption.getOrElse(fail("missing attribute x"))

    assertEquals(axis(Axis.Attribute, root), List("A:k=0@2"))
    assertEquals(axis(Axis.Attribute, a), List("A:x=1@4"))
    assertEquals(axis(Axis.Attribute, doc), List.empty)

    assertEquals(axis(Axis.Parent, k), List("E:r@1"))
    assertEquals(axis(Axis.Parent, x), List("E:a@3"))
    assertEquals(axis(Axis.Ancestor, k), List("E:r@1", "D@0"))
    assertEquals(axis(Axis.Ancestor, x), List("E:a@3", "E:r@1", "D@0"))
    assertEquals(axis(Axis.AncestorOrSelf, k), List("A:k=0@2", "E:r@1", "D@0"))
    assertEquals(axis(Axis.AncestorOrSelf, x), List("A:x=1@4", "E:a@3", "E:r@1", "D@0"))

    assertEquals(axis(Axis.Descendant, root), List("E:a@3", "A:x=1@4"))
    assertEquals(axis(Axis.Descendant, a), List.empty)
    assertEquals(axis(Axis.Descendant, doc), List("E:r@1", "A:k=0@2", "E:a@3", "A:x=1@4"))
    assertEquals(axis(Axis.DescendantOrSelf, root), List("E:r@1", "E:a@3", "A:x=1@4"))
    assertEquals(axis(Axis.DescendantOrSelf, a), List("E:a@3"))
    assertEquals(
      axis(Axis.DescendantOrSelf, doc),
      List("D@0", "E:r@1", "A:k=0@2", "E:a@3", "A:x=1@4")
    )

    assertEquals(axis(Axis.Following, root), List.empty)
    assertEquals(axis(Axis.Preceding, root), List.empty)
    assertEquals(axis(Axis.Following, k), List("E:a@3"))
    assertEquals(axis(Axis.Preceding, k), List.empty)
    assertEquals(axis(Axis.Following, x), List.empty)
    assertEquals(axis(Axis.Preceding, x), List.empty)
  }

  test("wildcard attribute steps preserve source order and attribute slot orders") {
    val rootAttrs = XPathExpr.Path(
      isAbsolute = true,
      List(step(Axis.Child, named("r")), step(Axis.Attribute, NodeTest.Name(NameTest.Any)))
    )
    val nestedAttrs = XPathExpr.Path(
      isAbsolute = true,
      List(
        step(Axis.Child, named("r")),
        step(Axis.Child, named("a")),
        step(Axis.Attribute, NodeTest.Name(NameTest.Any))
      )
    )

    assertEquals(evalAttrValues(reproRaw, rootAttrs), List("0"))
    assertEquals(evalOrders(reproRaw, rootAttrs), List(2))
    assertEquals(evalAttrValues(reproRaw, nestedAttrs), List("1"))
    assertEquals(evalOrders(reproRaw, nestedAttrs), List(4))

    val multiRootAttrs = XPathExpr.Path(
      isAbsolute = true,
      List(step(Axis.Child, named("r")), step(Axis.Attribute, NodeTest.Name(NameTest.Any)))
    )
    val multiChildAttrs = XPathExpr.Path(
      isAbsolute = true,
      List(
        step(Axis.Child, named("r")),
        step(Axis.Child, named("e")),
        step(Axis.Attribute, NodeTest.Name(NameTest.Any))
      )
    )
    assertEquals(evalAttrValues(multiRaw, multiRootAttrs), List("1", "2"))
    assertEquals(evalOrders(multiRaw, multiRootAttrs), List(2, 3))
    assertEquals(evalAttrValues(multiRaw, multiChildAttrs), List("1", "2"))
    assertEquals(evalOrders(multiRaw, multiChildAttrs), List(5, 6))
  }

  test("following-sibling and preceding-sibling are empty for attribute contexts") {
    val doc = wrapDocument(withChildrenRaw)
    val root = doc.root
    val e = element(doc, "e")

    (root.attributes ++ e.attributes).foreach { a =>
      assertEquals(axis(Axis.FollowingSibling, a), List.empty)
      assertEquals(axis(Axis.PrecedingSibling, a), List.empty)
    }

    val textT = root.children.headOption.getOrElse(fail("missing text child of r"))
    val childE = root.children.drop(1).headOption.getOrElse(fail("missing element child of r"))
    assertEquals(axis(Axis.FollowingSibling, textT), List("E:e@5"))
    assertEquals(axis(Axis.PrecedingSibling, childE), List("T:t@4"))
    assertEquals(axis(Axis.FollowingSibling, childE), List.empty)
    assertEquals(axis(Axis.PrecedingSibling, textT), List.empty)
  }

  test("following and preceding over attribute contexts exclude attribute candidates") {
    val doc = wrapDocument(siblingRaw)
    val root = doc.root
    val a = element(doc, "a")
    val b = element(doc, "b")
    val k = root.attributes.headOption.getOrElse(fail("missing attribute k"))
    val x = a.attributes.headOption.getOrElse(fail("missing attribute x"))
    val y = b.attributes.headOption.getOrElse(fail("missing attribute y"))

    assertEquals(axis(Axis.Following, k), List("E:a@3", "E:b@5"))
    assertEquals(axis(Axis.Preceding, k), List.empty)
    assertEquals(axis(Axis.Following, x), List("E:b@5"))
    assertEquals(axis(Axis.Preceding, x), List.empty)
    assertEquals(axis(Axis.Following, y), List.empty)
    assertEquals(axis(Axis.Preceding, y), List("E:a@3"))
  }
}
