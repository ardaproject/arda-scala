package org.ardaproject.sarati.codec

import munit.FunSuite

import org.ardaproject.sarati.ast.json.JsonValue
import org.ardaproject.sarati.ast.toml.TomlValue
import org.ardaproject.sarati.ast.xml.XmlNode
import org.ardaproject.sarati.ast.yaml.YamlValue

/** Deep-recursion regression tests for the derived product and composite encoders. The Sarati test
  * JVM forks with `-Xss1m` (`build.sbt`), so these tests fail if encoder construction recurses on
  * the host stack. Input construction and AST descent are iterative, and assertions never inspect
  * the whole AST through `toString` or structural equality.
  */
class EncoderStackSafetyTests extends FunSuite {

  private val depth: Int = 50000

  private case class LNode(value: Int, children: List[LNode])
  private case class SNode(value: Int, children: Seq[SNode])
  private case class VNode(value: Int, children: Vector[VNode])
  private case class MNode(value: Int, children: Map[String, MNode])
  private case class ONode(value: Int, next: Option[ONode])

  private def tag(value: Any): String = value.getClass.getSimpleName

  private def deepList(): LNode = {
    var node: LNode = LNode(0, Nil)
    var i = 1
    while i < depth do {
      node = LNode(i, List(node))
      i += 1
    }
    node
  }

  private def deepSeq(): SNode = {
    var node: SNode = SNode(0, Seq.empty)
    var i = 1
    while i < depth do {
      node = SNode(i, Seq(node))
      i += 1
    }
    node
  }

  private def deepVector(): VNode = {
    var node: VNode = VNode(0, Vector.empty)
    var i = 1
    while i < depth do {
      node = VNode(i, Vector(node))
      i += 1
    }
    node
  }

  private def deepMap(): MNode = {
    var node: MNode = MNode(0, Map.empty)
    var i = 1
    while i < depth do {
      node = MNode(i, Map("a" -> node))
      i += 1
    }
    node
  }

  private def deepOption(): ONode = {
    var node: ONode = ONode(0, None)
    var i = 1
    while i < depth do {
      node = ONode(i, Some(node))
      i += 1
    }
    node
  }

  private def verifyJson(root: JsonValue, field: String)(next: JsonValue => Option[JsonValue]): Unit = {
    var current: JsonValue = root
    var level = 0
    var done = false
    while !done do {
      val fields = current match {
        case JsonValue.Object(fs) => fs
        case other => fail(s"JSON level $level: expected Object, got ${tag(other)}")
      }
      fields.get("value") match {
        case Some(JsonValue.Number(v, _)) =>
          val expected = (depth - 1 - level).toDouble
          if v != expected then fail(s"JSON level $level: expected value $expected, got $v")
        case Some(other) => fail(s"JSON level $level: expected Number, got ${tag(other)}")
        case None => fail(s"JSON level $level: missing value field")
      }
      val child = fields.getOrElse(field, fail(s"JSON level $level: missing $field field"))
      next(child) match {
        case None =>
          if level != depth - 1 then fail(s"JSON: leaf at level $level, expected ${depth - 1}")
          done = true
        case Some(nextNode) =>
          if level >= depth - 1 then fail(s"JSON: expected leaf at level $level")
          current = nextNode
          level += 1
      }
    }
  }

  private def jsonArrayStep(node: JsonValue): Option[JsonValue] = node match {
    case JsonValue.Array(Nil) => None
    case JsonValue.Array(next :: Nil) => Some(next)
    case other => fail(s"JSON: expected Array of zero or one element, got ${tag(other)}")
  }

  private def jsonMapStep(node: JsonValue): Option[JsonValue] = node match {
    case JsonValue.Object(entries) =>
      if entries.isEmpty then None
      else if entries.size == 1 then
        entries.get("a") match {
          case Some(next) => Some(next)
          case None => fail("JSON: expected map key a")
        }
      else fail(s"JSON: expected one map entry, got ${entries.size}")
    case other => fail(s"JSON: expected Object, got ${tag(other)}")
  }

  private def verifyYaml(root: YamlValue, field: String)(next: YamlValue => Option[YamlValue]): Unit = {
    var current: YamlValue = root
    var level = 0
    var done = false
    while !done do {
      val pairs = current match {
        case YamlValue.Mapping(ps) => ps
        case other => fail(s"YAML level $level: expected Mapping, got ${tag(other)}")
      }
      pairs.get("value") match {
        case Some(YamlValue.Integer(v)) =>
          val expected = (depth - 1 - level).toLong
          if v != expected then fail(s"YAML level $level: expected value $expected, got $v")
        case Some(other) => fail(s"YAML level $level: expected Integer, got ${tag(other)}")
        case None => fail(s"YAML level $level: missing value field")
      }
      val child = pairs.getOrElse(field, fail(s"YAML level $level: missing $field field"))
      next(child) match {
        case None =>
          if level != depth - 1 then fail(s"YAML: leaf at level $level, expected ${depth - 1}")
          done = true
        case Some(nextNode) =>
          if level >= depth - 1 then fail(s"YAML: expected leaf at level $level")
          current = nextNode
          level += 1
      }
    }
  }

  private def yamlSequenceStep(node: YamlValue): Option[YamlValue] = node match {
    case YamlValue.Sequence(Nil) => None
    case YamlValue.Sequence(next :: Nil) => Some(next)
    case other => fail(s"YAML: expected Sequence of zero or one element, got ${tag(other)}")
  }

  private def yamlMapEntryStep(node: YamlValue): Option[YamlValue] = node match {
    case YamlValue.Mapping(entries) =>
      if entries.isEmpty then None
      else if entries.size == 1 then
        entries.get("a") match {
          case Some(next) => Some(next)
          case None => fail("YAML: expected map key a")
        }
      else fail(s"YAML: expected one map entry, got ${entries.size}")
    case other => fail(s"YAML: expected Mapping, got ${tag(other)}")
  }

  private def yamlOptionStep(node: YamlValue): Option[YamlValue] = node match {
    case YamlValue.Null => None
    case YamlValue.Mapping(_) => Some(node)
    case other => fail(s"YAML: expected Null or Mapping, got ${tag(other)}")
  }

  private def verifyToml(root: TomlValue, field: String)(next: TomlValue => Option[TomlValue]): Unit = {
    var current: TomlValue = root
    var level = 0
    var done = false
    while !done do {
      val pairs = current match {
        case TomlValue.InlineTable(ps) => ps
        case other => fail(s"TOML level $level: expected InlineTable, got ${tag(other)}")
      }
      pairs.get("value") match {
        case Some(TomlValue.Integer(v)) =>
          val expected = (depth - 1 - level).toLong
          if v != expected then fail(s"TOML level $level: expected value $expected, got $v")
        case Some(other) => fail(s"TOML level $level: expected Integer, got ${tag(other)}")
        case None => fail(s"TOML level $level: missing value field")
      }
      val child = pairs.getOrElse(field, fail(s"TOML level $level: missing $field field"))
      next(child) match {
        case None =>
          if level != depth - 1 then fail(s"TOML: leaf at level $level, expected ${depth - 1}")
          done = true
        case Some(nextNode) =>
          if level >= depth - 1 then fail(s"TOML: expected leaf at level $level")
          current = nextNode
          level += 1
      }
    }
  }

  private def tomlArrayStep(node: TomlValue): Option[TomlValue] = node match {
    case TomlValue.Array(Nil) => None
    case TomlValue.Array(next :: Nil) => Some(next)
    case other => fail(s"TOML: expected Array of zero or one element, got ${tag(other)}")
  }

  private def tomlMapEntryStep(node: TomlValue): Option[TomlValue] = node match {
    case TomlValue.InlineTable(entries) =>
      if entries.isEmpty then None
      else if entries.size == 1 then
        entries.get("a") match {
          case Some(next) => Some(next)
          case None => fail("TOML: expected map key a")
        }
      else fail(s"TOML: expected one map entry, got ${entries.size}")
    case other => fail(s"TOML: expected InlineTable, got ${tag(other)}")
  }

  private def tomlOptionStep(node: TomlValue): Option[TomlValue] = node match {
    case TomlValue.String(s) if s.isEmpty => None
    case TomlValue.String(_) => fail("TOML: expected empty String for None")
    case TomlValue.InlineTable(_) => Some(node)
    case other => fail(s"TOML: expected empty String or InlineTable, got ${tag(other)}")
  }

  private def xmlElementParts(node: XmlNode, context: String): (String, List[XmlNode]) = node match {
    case XmlNode.Element((_, local), _, children) => (local, children)
    case other => fail(s"XML $context: expected Element, got ${tag(other)}")
  }

  private def xmlFieldValue(product: XmlNode, fieldName: String, level: Int): XmlNode = {
    val (local, children) = xmlElementParts(product, s"level $level")
    if local != "object" then fail(s"XML level $level: expected <object>, got <$local>")
    val field = children.collectFirst { case child @ XmlNode.Element((_, name), _, _) if name == fieldName => child }
      .getOrElse(fail(s"XML level $level: missing <$fieldName> field"))
    field match {
      case XmlNode.Element(_, _, List(value)) => value
      case XmlNode.Element(_, _, other) => fail(s"XML level $level: field <$fieldName> has ${other.size} children")
    }
  }

  private def verifyXml(root: XmlNode, field: String)(next: XmlNode => Option[XmlNode]): Unit = {
    var current: XmlNode = root
    var level = 0
    var done = false
    while !done do {
      xmlFieldValue(current, "value", level) match {
        case XmlNode.Text(content) =>
          val expected = (depth - 1 - level).toString
          if content != expected then fail(s"XML level $level: expected value $expected, got $content")
        case other => fail(s"XML level $level: expected Text for value, got ${tag(other)}")
      }
      val child = xmlFieldValue(current, field, level)
      next(child) match {
        case None =>
          if level != depth - 1 then fail(s"XML: leaf at level $level, expected ${depth - 1}")
          done = true
        case Some(nextNode) =>
          if level >= depth - 1 then fail(s"XML: expected leaf at level $level")
          current = nextNode
          level += 1
      }
    }
  }

  private def xmlArrayStep(node: XmlNode): Option[XmlNode] = node match {
    case XmlNode.Element((_, local), _, children) if local == "array" =>
      children match {
        case Nil => None
        case List(next) => Some(next)
        case other => fail(s"XML: expected <array> with zero or one child, got ${other.size}")
      }
    case other => fail(s"XML: expected <array>, got ${tag(other)}")
  }

  private def xmlMapEntryStep(node: XmlNode): Option[XmlNode] = node match {
    case XmlNode.Element((_, local), _, children) if local == "object" =>
      children match {
        case Nil => None
        case List(entry) =>
          entry match {
            case XmlNode.Element((_, name), _, List(next)) if name == "a" => Some(next)
            case other => fail(s"XML: expected <a> entry with one child, got ${tag(other)}")
          }
        case other => fail(s"XML: expected <object> with zero or one child, got ${other.size}")
      }
    case other => fail(s"XML: expected <object>, got ${tag(other)}")
  }

  private def xmlOptionStep(node: XmlNode): Option[XmlNode] = node match {
    case XmlNode.Text("") => None
    case XmlNode.Text(other) => fail(s"XML: expected empty Text for None, got length ${other.length}")
    case XmlNode.Element((_, local), _, _) if local == "object" => Some(node)
    case other => fail(s"XML: expected empty Text or <object>, got ${tag(other)}")
  }

  // JSON

  test("JSON encodes List-recursive product at 50,000 depth") {
    import JsonEncoders.given
    given Encoder[LNode, JsonValue] = Encoder.derived
    verifyJson(Encoder[LNode, JsonValue].encode(deepList()), "children")(jsonArrayStep)
  }

  test("JSON encodes Seq-recursive product at 50,000 depth") {
    import JsonEncoders.given
    given Encoder[SNode, JsonValue] = Encoder.derived
    verifyJson(Encoder[SNode, JsonValue].encode(deepSeq()), "children")(jsonArrayStep)
  }

  test("JSON encodes Vector-recursive product at 50,000 depth") {
    import JsonEncoders.given
    given Encoder[VNode, JsonValue] = Encoder.derived
    verifyJson(Encoder[VNode, JsonValue].encode(deepVector()), "children")(jsonArrayStep)
  }

  test("JSON encodes Map-recursive product at 50,000 depth") {
    import JsonEncoders.given
    given Encoder[MNode, JsonValue] = Encoder.derived
    verifyJson(Encoder[MNode, JsonValue].encode(deepMap()), "children")(jsonMapStep)
  }

  // YAML

  test("YAML encodes List-recursive product at 50,000 depth") {
    import YamlEncoders.given
    given Encoder[LNode, YamlValue] = Encoder.derived
    verifyYaml(Encoder[LNode, YamlValue].encode(deepList()), "children")(yamlSequenceStep)
  }

  test("YAML encodes Seq-recursive product at 50,000 depth") {
    import YamlEncoders.given
    given Encoder[SNode, YamlValue] = Encoder.derived
    verifyYaml(Encoder[SNode, YamlValue].encode(deepSeq()), "children")(yamlSequenceStep)
  }

  test("YAML encodes Vector-recursive product at 50,000 depth") {
    import YamlEncoders.given
    given Encoder[VNode, YamlValue] = Encoder.derived
    verifyYaml(Encoder[VNode, YamlValue].encode(deepVector()), "children")(yamlSequenceStep)
  }

  test("YAML encodes Map-recursive product at 50,000 depth") {
    import YamlEncoders.given
    given Encoder[MNode, YamlValue] = Encoder.derived
    verifyYaml(Encoder[MNode, YamlValue].encode(deepMap()), "children")(yamlMapEntryStep)
  }

  test("YAML encodes Option-recursive product at 50,000 depth") {
    import YamlEncoders.given
    given Encoder[ONode, YamlValue] = Encoder.derived
    verifyYaml(Encoder[ONode, YamlValue].encode(deepOption()), "next")(yamlOptionStep)
  }

  // TOML

  test("TOML encodes List-recursive product at 50,000 depth") {
    import TomlEncoders.given
    given Encoder[LNode, TomlValue] = Encoder.derived
    verifyToml(Encoder[LNode, TomlValue].encode(deepList()), "children")(tomlArrayStep)
  }

  test("TOML encodes Seq-recursive product at 50,000 depth") {
    import TomlEncoders.given
    given Encoder[SNode, TomlValue] = Encoder.derived
    verifyToml(Encoder[SNode, TomlValue].encode(deepSeq()), "children")(tomlArrayStep)
  }

  test("TOML encodes Vector-recursive product at 50,000 depth") {
    import TomlEncoders.given
    given Encoder[VNode, TomlValue] = Encoder.derived
    verifyToml(Encoder[VNode, TomlValue].encode(deepVector()), "children")(tomlArrayStep)
  }

  test("TOML encodes Map-recursive product at 50,000 depth") {
    import TomlEncoders.given
    given Encoder[MNode, TomlValue] = Encoder.derived
    verifyToml(Encoder[MNode, TomlValue].encode(deepMap()), "children")(tomlMapEntryStep)
  }

  test("TOML encodes Option-recursive product at 50,000 depth") {
    import TomlEncoders.given
    given Encoder[ONode, TomlValue] = Encoder.derived
    verifyToml(Encoder[ONode, TomlValue].encode(deepOption()), "next")(tomlOptionStep)
  }

  // XML

  test("XML encodes List-recursive product at 50,000 depth") {
    import XmlEncoders.given
    given Encoder[LNode, XmlNode] = Encoder.derived
    verifyXml(Encoder[LNode, XmlNode].encode(deepList()), "children")(xmlArrayStep)
  }

  test("XML encodes Seq-recursive product at 50,000 depth") {
    import XmlEncoders.given
    given Encoder[SNode, XmlNode] = Encoder.derived
    verifyXml(Encoder[SNode, XmlNode].encode(deepSeq()), "children")(xmlArrayStep)
  }

  test("XML encodes Vector-recursive product at 50,000 depth") {
    import XmlEncoders.given
    given Encoder[VNode, XmlNode] = Encoder.derived
    verifyXml(Encoder[VNode, XmlNode].encode(deepVector()), "children")(xmlArrayStep)
  }

  test("XML encodes Map-recursive product at 50,000 depth") {
    import XmlEncoders.given
    given Encoder[MNode, XmlNode] = Encoder.derived
    verifyXml(Encoder[MNode, XmlNode].encode(deepMap()), "children")(xmlMapEntryStep)
  }

  test("XML encodes Option-recursive product at 50,000 depth") {
    import XmlEncoders.given
    given Encoder[ONode, XmlNode] = Encoder.derived
    verifyXml(Encoder[ONode, XmlNode].encode(deepOption()), "next")(xmlOptionStep)
  }
}
