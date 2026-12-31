package org.ardaproject.sarati

class BinaryWireFormatTests extends munit.FunSuite {

  private def b(values: Int*): Seq[Byte] = values.map(_.toByte).toSeq

  private def assertEncoding[A](value: A, expected: Seq[Byte])(using codec: SaratiCodec[A]): Unit = {
    assertEquals(codec.encode(value).toSeq, expected)
    assertEquals(codec.encodeToArray(value).toSeq, expected)
    val Right((decoded, consumed)) = codec.decode(IArray.unsafeFromArray(expected.toArray)): @unchecked
    assertEquals(decoded, value)
    assertEquals(consumed, expected.length)
  }

  test("Option wire bytes for None and Some") {
    assertEncoding(Option.empty[Int], b(0x00))
    assertEncoding(Option(42), b(0x01, 0x54))
    assertEncoding(Option("hi"), b(0x01, 0x02, 0x68, 0x69))
    assertEncoding(Option(Option(1)), b(0x01, 0x01, 0x02))
  }

  test("List wire bytes for empty and multi-element lists") {
    assertEncoding(List.empty[Int], b(0x00))
    assertEncoding(List(1, 2, 3), b(0x03, 0x02, 0x04, 0x06))
    assertEncoding(List("a", "bb"), b(0x02, 0x01, 0x61, 0x02, 0x62, 0x62))
    assertEncoding(List(100, -1), b(0x02, 0xc8, 0x01, 0x01))
  }

  test("nested product wire bytes") {
    case class Empty() derives SaratiCodec
    case class Inner(n: Int) derives SaratiCodec
    case class Outer(label: String, inner: Inner) derives SaratiCodec

    assertEncoding(Empty(), b())
    assertEquals(summon[SaratiCodec[Empty]].encode(Empty()).toSeq, b())
    assertEncoding(Inner(42), b(0x54))
    assertEncoding(Outer("test", Inner(42)), b(0x04, 0x74, 0x65, 0x73, 0x74, 0x54))
  }

  test("sum wire bytes for parameterized and parameterless cases") {
    enum Shape {
      case Circle(radius: Double)
      case Rectangle(width: Double, height: Double)
      case Point
    }
    object Shape {
      given SaratiCodec[Shape.Circle] = SaratiCodec.derived
      given SaratiCodec[Shape.Rectangle] = SaratiCodec.derived
      given SaratiCodec[Shape.Point.type] = SaratiCodec.derived
      given SaratiCodec[Shape] = SaratiCodec.derived
    }

    val shapeCodec = summon[SaratiCodec[Shape]]
    assertEncoding(
      Shape.Circle(1.0),
      b(0x00, 0x3f, 0xf0, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
    )(using shapeCodec)
    assertEncoding(
      Shape.Rectangle(2.0, 4.0),
      b(0x02, 0x40, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x40, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
    )(using shapeCodec)
    assertEncoding(Shape.Point, b(0x04))(using shapeCodec)
  }

  test("shallow recursive product and sum wire bytes") {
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

    var opt: OptNode = OptNode(0, None)
    var list: LNode = LNode(0, Nil)
    var tree: Tree = Tree.Leaf
    var i = 1
    while i < 3 do {
      opt = OptNode(i, Some(opt))
      list = LNode(i, List(list))
      tree = Tree.Branch(tree, Tree.Leaf)
      i += 1
    }

    assertEncoding(opt, b(0x04, 0x01, 0x02, 0x01, 0x00, 0x00))(using OptNode.given_SaratiCodec_OptNode)
    assertEncoding(list, b(0x04, 0x01, 0x02, 0x01, 0x00, 0x00))(using LNode.given_SaratiCodec_LNode)
    assertEncoding(tree, b(0x02, 0x02, 0x00, 0x00, 0x00))(using Tree.given_SaratiCodec_Tree)
  }

  test("decode preserves offset, consumed count, and trailing bytes") {
    val value = List(1, -1)
    val codec = summon[SaratiCodec[List[Int]]]
    val payload = codec.encode(value)
    val prefix = IArray[Byte](0xaa.toByte, 0xbb.toByte, 0xcc.toByte)
    val trailing = IArray[Byte](0xdd.toByte, 0xee.toByte)
    val combined = IArray.unsafeFromArray(
      Array.concat(prefix.toSeq.toArray, payload.toSeq.toArray, trailing.toSeq.toArray)
    )

    codec.decode(combined, offset = prefix.length) match {
      case Right((decoded, consumed)) =>
        assertEquals(decoded, value)
        assertEquals(consumed, payload.length)
      case other => fail(s"expected Right, got $other")
    }
  }

  test("wire-format error positions and messages are unchanged") {
    val optionCodec = summon[SaratiCodec[Option[Int]]]
    assertEquals(optionCodec.decode(IArray(0x01.toByte)), Left(SaratiError.Eof(1)))
    assertEquals(
      optionCodec.decode(IArray(0x02.toByte)),
      Left(SaratiError.ParseError("Invalid option tag: 2"))
    )

    val listCodec = summon[SaratiCodec[List[Int]]]
    assertEquals(listCodec.decode(IArray.empty[Byte]), Left(SaratiError.Eof(0)))
    assertEquals(listCodec.decode(IArray(0x01.toByte)), Left(SaratiError.Eof(1)))

    enum Tiny {
      case A
    }
    object Tiny {
      given SaratiCodec[Tiny.A.type] = SaratiCodec.derived
      given SaratiCodec[Tiny] = SaratiCodec.derived
    }
    val tinyCodec = summon[SaratiCodec[Tiny]]
    assertEquals(
      tinyCodec.decode(IArray(0xc6.toByte, 0x01.toByte)),
      Left(SaratiError.ParseError("Invalid ordinal: 99"))
    )
  }
}
