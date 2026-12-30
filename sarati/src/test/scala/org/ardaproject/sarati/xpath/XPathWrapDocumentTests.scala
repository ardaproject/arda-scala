package org.ardaproject.sarati.xpath

import munit.FunSuite

import org.ardaproject.sarati.ast.xml.*

class XPathWrapDocumentTests extends FunSuite {

  private def deepDocument(depth: Int): XmlDocument = {
    var node: XmlNode = XmlNode.Element(qname("leaf"), List.empty, List.empty)
    for _ <- 0 until depth do node = XmlNode.Element(qname("n"), List.empty, List(node))
    (version = "1.0", encoding = Some("UTF-8"), standalone = None, root = node)
  }

  private def assertDeepWrap(depth: Int): Unit = {
    val wrapped = wrapDocument(deepDocument(depth))
    val nodes = wrapped.allNodes
    assertEquals(nodes.length, depth + 1)

    val leaf = nodes.last match {
      case e: ElementNode => e
      case other => fail(s"expected deepest node to be an element, got $other")
    }
    val parent = nodes(nodes.length - 2) match {
      case e: ElementNode => e
      case other => fail(s"expected deepest parent to be an element, got $other")
    }

    assertEquals(leaf.name, qname("leaf"))
    assertEquals(leaf.order, depth + 1)
    assertEquals(parent.order, depth)
    assertEquals(leaf.parent, Some(parent))
    assertEquals(wrapped.root.parent, Some(wrapped))
  }

  test("wrapDocument wraps a 10,000-deep document with parent navigation") {
    assertDeepWrap(10000)
  }
}
