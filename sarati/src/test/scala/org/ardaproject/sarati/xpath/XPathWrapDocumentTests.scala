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

  private def measureWrap(doc: XmlDocument): (Long, Int) = {
    val start = System.nanoTime()
    val wrapped = wrapDocument(doc)
    val elapsed = System.nanoTime() - start
    (elapsed, wrapped.allNodes.length)
  }

  private def median3(values: Seq[Long]): Long = {
    val sorted = values.sorted
    sorted(1)
  }

  test("wrapDocument wraps a 10,000-deep document with parent navigation") {
    assertDeepWrap(10000)
  }

  test("wrapDocument scales linearly with deep documents and wraps 50,000 depth") {
    val lowDepth = 10000
    val highDepth = 40000
    val lowDoc = deepDocument(lowDepth)
    val highDoc = deepDocument(highDepth)

    // Warm up on a smaller prebuilt document so JIT compilation does not dominate the first
    // measured size. Input construction stays outside every timed region.
    val warmup = wrapDocument(deepDocument(2500))
    assertEquals(warmup.allNodes.length, 2501)

    val lowTimes = new scala.collection.mutable.ArrayBuffer[Long]
    var i = 0
    while i < 3 do {
      val (nanos, nodeCount) = measureWrap(lowDoc)
      assertEquals(nodeCount, lowDepth + 1)
      val ms = nanos / 1e6
      if i == 0 then
        assert(
          ms <= 5000.0,
          s"wrapDocument at $lowDepth took $ms ms on the first measurement, over the 5000 ms early cap; " +
            "expected O(n) tens of ms (old per-element parent-map rebuild measured about 12600 ms at 10k)"
        )
      lowTimes += nanos
      i += 1
    }

    val highTimes = new scala.collection.mutable.ArrayBuffer[Long]
    i = 0
    while i < 3 do {
      val (nanos, nodeCount) = measureWrap(highDoc)
      assertEquals(nodeCount, highDepth + 1)
      highTimes += nanos
      i += 1
    }

    val lowMedian = median3(lowTimes.toSeq)
    val highMedian = median3(highTimes.toSeq)
    assert(
      lowMedian > 0L,
      s"wrapDocument at $lowDepth measured a zero median ($lowTimes); cannot compute a scaling ratio"
    )
    val ratio = highMedian.toDouble / lowMedian.toDouble
    val lowMs = lowTimes.map(_ / 1e6).mkString(", ")
    val highMs = highTimes.map(_ / 1e6).mkString(", ")
    println(
      s"[wrapDocument] low($lowDepth) ms=[$lowMs] high($highDepth) ms=[$highMs] " +
        s"lowMedianMs=${lowMedian / 1e6} highMedianMs=${highMedian / 1e6} ratio=$ratio"
    )
    assert(
      ratio < 10.0,
      s"wrapDocument scaling ratio median($highDepth)/median($lowDepth) = $ratio " +
        s"(medians $highMedian ns / $lowMedian ns); low times ms [$lowMs], high times ms [$highMs]; " +
        "expected linear ratio about 4, old O(n^2) ratio about 16, bound 10"
    )

    // 50,000 depth functional check. The early cap above fails before this runs if the quadratic
    // parent-map rebuild returns, so a regression does not spend minutes here.
    assertDeepWrap(50000)
  }
}
