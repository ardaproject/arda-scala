package org.ardaproject.sarati

object BinaryCodecStackSafetyTests {
  case class OptNode(value: Int, next: Option[OptNode])
  object OptNode {
    given SaratiCodec[OptNode] = SaratiCodec.derived
  }

  case class LNode(value: Int, children: List[LNode])
  object LNode {
    given SaratiCodec[LNode] = SaratiCodec.derived
  }

  enum Tree {
    case Leaf
    case Branch(left: Tree, right: Tree)
  }
  object Tree {
    given SaratiCodec[Tree.Leaf.type] = SaratiCodec.derived
    given SaratiCodec[Tree.Branch] = SaratiCodec.derived
    given SaratiCodec[Tree] = SaratiCodec.derived
  }
}

/** Deep-recursion regression tests for the binary `SaratiCodec` layer. The Sarati test JVM forks
  * with `-Xss1m` (`build.sbt`), so these tests fail if derived product/sum or composite Option/List
  * encode or decode recurses on the host stack. Values and manual wire bytes are built iteratively,
  * and assertions traverse deep values iteratively without structural equality or `toString`.
  */
class BinaryCodecStackSafetyTests extends munit.FunSuite {

  import BinaryCodecStackSafetyTests.*

  private val depth: Int = 50000

  private def zigzag(value: Int): Long = {
    val n = value.toLong
    (n << 1) ^ (n >> 63)
  }

  private def varintLen(value: Long): Int = {
    var v = value
    var len = 1
    while v >= 0x80L do {
      v >>>= 7
      len += 1
    }
    len
  }

  private def writeVarint(target: Array[Byte], start: Int, value: Long): Int = {
    var v = value
    var pos = start
    var continue = true
    while continue do {
      val low = (v & 0x7fL).toByte
      v >>>= 7
      if v == 0L then {
        target(pos) = low
        pos += 1
        continue = false
      } else {
        target(pos) = (low | 0x80).toByte
        pos += 1
      }
    }
    pos
  }

  private def expectedOptionOrListLength(depthValue: Int): Int = {
    var total = depthValue
    var i = 0
    while i < depthValue do {
      total += varintLen(zigzag(i))
      i += 1
    }
    total
  }

  private def expectedTreeLength(depthValue: Int): Int = 2 * depthValue - 1

  private def deepOpt(expectedDepth: Int): OptNode = {
    var node: OptNode = OptNode(0, None)
    var i = 1
    while i < expectedDepth do {
      node = OptNode(i, Some(node))
      i += 1
    }
    node
  }

  private def deepList(expectedDepth: Int): LNode = {
    var node: LNode = LNode(0, Nil)
    var i = 1
    while i < expectedDepth do {
      node = LNode(i, List(node))
      i += 1
    }
    node
  }

  private def deepTree(expectedDepth: Int): Tree = {
    var tree: Tree = Tree.Leaf
    var i = 1
    while i < expectedDepth do {
      tree = Tree.Branch(tree, Tree.Leaf)
      i += 1
    }
    tree
  }

  private def manualOptBytes(expectedDepth: Int): Array[Byte] = {
    val out = new Array[Byte](expectedOptionOrListLength(expectedDepth))
    var pos = 0
    var i = expectedDepth - 1
    while i >= 0 do {
      pos = writeVarint(out, pos, zigzag(i))
      out(pos) = (if i > 0 then 0x01 else 0x00).toByte
      pos += 1
      i -= 1
    }
    if pos != out.length then fail(s"OptNode manual bytes: wrote $pos of ${out.length}")
    out
  }

  private def manualListBytes(expectedDepth: Int): Array[Byte] = {
    val out = new Array[Byte](expectedOptionOrListLength(expectedDepth))
    var pos = 0
    var i = expectedDepth - 1
    while i >= 0 do {
      pos = writeVarint(out, pos, zigzag(i))
      out(pos) = (if i > 0 then 0x01 else 0x00).toByte
      pos += 1
      i -= 1
    }
    if pos != out.length then fail(s"LNode manual bytes: wrote $pos of ${out.length}")
    out
  }

  private def manualTreeBytes(expectedDepth: Int): Array[Byte] = {
    val out = new Array[Byte](expectedTreeLength(expectedDepth))
    var pos = 0
    var i = 0
    while i < expectedDepth - 1 do {
      out(pos) = 0x02.toByte
      pos += 1
      i += 1
    }
    i = 0
    while i < expectedDepth do {
      out(pos) = 0x00.toByte
      pos += 1
      i += 1
    }
    if pos != out.length then fail(s"Tree manual bytes: wrote $pos of ${out.length}")
    out
  }

  private def verifyOpt(root: OptNode, expectedDepth: Int): Unit = {
    var current: OptNode = root
    var level = 0
    var done = false
    while !done do {
      val expectedValue = expectedDepth - 1 - level
      if current.value != expectedValue then
        fail(s"OptNode level $level: expected value $expectedValue, got ${current.value}")
      current.next match {
        case None =>
          if level != expectedDepth - 1 then fail(s"OptNode leaf at level $level, expected ${expectedDepth - 1}")
          done = true
        case Some(child) =>
          if level >= expectedDepth - 1 then fail(s"OptNode: expected leaf at level $level")
          current = child
          level += 1
      }
    }
  }

  private def verifyList(root: LNode, expectedDepth: Int): Unit = {
    var current: LNode = root
    var level = 0
    var done = false
    while !done do {
      val expectedValue = expectedDepth - 1 - level
      if current.value != expectedValue then
        fail(s"LNode level $level: expected value $expectedValue, got ${current.value}")
      current.children match {
        case Nil =>
          if level != expectedDepth - 1 then fail(s"LNode leaf at level $level, expected ${expectedDepth - 1}")
          done = true
        case child :: Nil =>
          if level >= expectedDepth - 1 then fail(s"LNode: expected leaf at level $level")
          current = child
          level += 1
        case _ => fail(s"LNode level $level: expected zero or one child")
      }
    }
  }

  private def verifyTree(root: Tree, expectedDepth: Int): Unit = {
    var current: Tree = root
    var branches = 0
    var done = false
    while !done do {
      current match {
        case branch: Tree.Branch =>
          branch.right match {
            case _: Tree.Leaf.type => ()
            case _: Tree.Branch =>
              fail(s"Tree branch $branches: expected right child Leaf")
          }
          branches += 1
          current = branch.left
        case _: Tree.Leaf.type => done = true
      }
    }
    if branches != expectedDepth - 1 then fail(s"Tree: expected ${expectedDepth - 1} branches, got $branches")
  }

  test("shallow encoded lengths and manual wire bytes match") {
    val shallow = 10
    val expected = expectedOptionOrListLength(shallow)

    val optBytes = summon[SaratiCodec[OptNode]].encode(deepOpt(shallow))
    assertEquals(optBytes.length, expected)
    assertEquals(optBytes.toSeq, manualOptBytes(shallow).toSeq)

    val listBytes = summon[SaratiCodec[LNode]].encode(deepList(shallow))
    assertEquals(listBytes.length, expected)
    assertEquals(listBytes.toSeq, manualListBytes(shallow).toSeq)

    val treeBytes = summon[SaratiCodec[Tree]].encode(deepTree(shallow))
    assertEquals(treeBytes.length, expectedTreeLength(shallow))
    assertEquals(treeBytes.toSeq, manualTreeBytes(shallow).toSeq)
  }

  test("Option-recursive encode, decode, and expected length at 50,000 depth") {
    val codec = summon[SaratiCodec[OptNode]]
    val value = deepOpt(depth)

    val encodeStart = System.nanoTime()
    val encoded = codec.encode(value)
    val encodeMs = (System.nanoTime() - encodeStart) / 1000000L
    assertEquals(encoded.length, expectedOptionOrListLength(depth))

    val decodeStart = System.nanoTime()
    val decoded = codec.decode(encoded)
    val decodeMs = (System.nanoTime() - decodeStart) / 1000000L
    decoded match {
      case Right((root, consumed)) =>
        assertEquals(consumed, encoded.length)
        verifyOpt(root, depth)
      case Left(err) => fail(s"OptNode decode failed: ${err.message}")
    }
    println(
      s"BinaryCodecStackSafetyTests OptNode depth=$depth bytes=${encoded.length} encodeMs=$encodeMs decodeMs=$decodeMs"
    )
  }

  test("Option-recursive manual 50,000-depth bytes decode") {
    val codec = summon[SaratiCodec[OptNode]]
    val bytes = manualOptBytes(depth)
    assertEquals(bytes.length, expectedOptionOrListLength(depth))

    val decodeStart = System.nanoTime()
    val decoded = codec.decode(IArray.unsafeFromArray(bytes))
    val decodeMs = (System.nanoTime() - decodeStart) / 1000000L
    decoded match {
      case Right((root, consumed)) =>
        assertEquals(consumed, bytes.length)
        verifyOpt(root, depth)
      case Left(err) => fail(s"OptNode manual decode failed: ${err.message}")
    }
    println(
      s"BinaryCodecStackSafetyTests OptNodeManual depth=$depth bytes=${bytes.length} decodeMs=$decodeMs"
    )
  }

  test("List-recursive encode, decode, and expected length at 50,000 depth") {
    val codec = summon[SaratiCodec[LNode]]
    val value = deepList(depth)

    val encodeStart = System.nanoTime()
    val encoded = codec.encode(value)
    val encodeMs = (System.nanoTime() - encodeStart) / 1000000L
    assertEquals(encoded.length, expectedOptionOrListLength(depth))

    val decodeStart = System.nanoTime()
    val decoded = codec.decode(encoded)
    val decodeMs = (System.nanoTime() - decodeStart) / 1000000L
    decoded match {
      case Right((root, consumed)) =>
        assertEquals(consumed, encoded.length)
        verifyList(root, depth)
      case Left(err) => fail(s"LNode decode failed: ${err.message}")
    }
    println(
      s"BinaryCodecStackSafetyTests LNode depth=$depth bytes=${encoded.length} encodeMs=$encodeMs decodeMs=$decodeMs"
    )
  }

  test("List-recursive manual 50,000-depth bytes decode") {
    val codec = summon[SaratiCodec[LNode]]
    val bytes = manualListBytes(depth)
    assertEquals(bytes.length, expectedOptionOrListLength(depth))

    val decodeStart = System.nanoTime()
    val decoded = codec.decode(IArray.unsafeFromArray(bytes))
    val decodeMs = (System.nanoTime() - decodeStart) / 1000000L
    decoded match {
      case Right((root, consumed)) =>
        assertEquals(consumed, bytes.length)
        verifyList(root, depth)
      case Left(err) => fail(s"LNode manual decode failed: ${err.message}")
    }
    println(
      s"BinaryCodecStackSafetyTests LNodeManual depth=$depth bytes=${bytes.length} decodeMs=$decodeMs"
    )
  }

  test("recursive-sum encode, decode, and expected length at 50,000 depth") {
    val codec = summon[SaratiCodec[Tree]]
    val value = deepTree(depth)

    val encodeStart = System.nanoTime()
    val encoded = codec.encode(value)
    val encodeMs = (System.nanoTime() - encodeStart) / 1000000L
    assertEquals(encoded.length, expectedTreeLength(depth))

    val decodeStart = System.nanoTime()
    val decoded = codec.decode(encoded)
    val decodeMs = (System.nanoTime() - decodeStart) / 1000000L
    decoded match {
      case Right((root, consumed)) =>
        assertEquals(consumed, encoded.length)
        verifyTree(root, depth)
      case Left(err) => fail(s"Tree decode failed: ${err.message}")
    }
    println(
      s"BinaryCodecStackSafetyTests Tree depth=$depth bytes=${encoded.length} encodeMs=$encodeMs decodeMs=$decodeMs"
    )
  }

  test("recursive-sum manual 50,000-depth bytes decode") {
    val codec = summon[SaratiCodec[Tree]]
    val bytes = manualTreeBytes(depth)
    assertEquals(bytes.length, expectedTreeLength(depth))

    val decodeStart = System.nanoTime()
    val decoded = codec.decode(IArray.unsafeFromArray(bytes))
    val decodeMs = (System.nanoTime() - decodeStart) / 1000000L
    decoded match {
      case Right((root, consumed)) =>
        assertEquals(consumed, bytes.length)
        verifyTree(root, depth)
      case Left(err) => fail(s"Tree manual decode failed: ${err.message}")
    }
    println(
      s"BinaryCodecStackSafetyTests TreeManual depth=$depth bytes=${bytes.length} decodeMs=$decodeMs"
    )
  }

  test("deep Option decode rejects an invalid option tag at 50,000 depth") {
    val valid = manualOptBytes(depth)
    val bytes = valid.clone()
    bytes(bytes.length - 1) = 0x02.toByte
    summon[SaratiCodec[OptNode]].decode(IArray.unsafeFromArray(bytes)) match {
      case Left(SaratiError.ParseError(message)) =>
        assertEquals(message, "Invalid option tag: 2")
      case Right(_) => fail("expected ParseError, got Right")
      case Left(err) => fail(s"expected ParseError, got ${err.message}")
    }
  }

  test("deep list decode reports truncated input at 50,000 depth") {
    val valid = manualListBytes(depth)
    val bytes = java.util.Arrays.copyOf(valid, valid.length - 1)
    summon[SaratiCodec[LNode]].decode(IArray.unsafeFromArray(bytes)) match {
      case Left(SaratiError.Eof(position)) =>
        assertEquals(position, bytes.length)
      case Right(_) => fail("expected Eof, got Right")
      case Left(err) => fail(s"expected Eof, got ${err.message}")
    }
  }

  test("deep sum decode rejects an invalid ordinal at 50,000 depth") {
    val valid = manualTreeBytes(depth)
    val bytes = valid.clone()
    bytes(bytes.length - 1) = 0x0a.toByte
    summon[SaratiCodec[Tree]].decode(IArray.unsafeFromArray(bytes)) match {
      case Left(SaratiError.ParseError(message)) =>
        assertEquals(message, "Invalid ordinal: 5")
      case Right(_) => fail("expected ParseError, got Right")
      case Left(err) => fail(s"expected ParseError, got ${err.message}")
    }
  }
}
