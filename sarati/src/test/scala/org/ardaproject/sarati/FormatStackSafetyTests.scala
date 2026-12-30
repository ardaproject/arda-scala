package org.ardaproject.sarati

import munit.FunSuite

import org.ardaproject.sarati.ast.json.*
import org.ardaproject.sarati.ast.toml.*
import org.ardaproject.sarati.ast.xml.*
import org.ardaproject.sarati.ast.yaml.*

/** Formatter and TOML-table-conversion stack-safety tests. The Sarati test JVM runs forked with
  * `-Xss1m`; these inputs are deep enough to overflow the old recursive implementations.
  */
class FormatStackSafetyTests extends FunSuite {

  private final class CountingSink extends StringSink {
    var length: Long = 0L
    def write(text: String): Unit = {
      length += text.length.toLong
      ()
    }
  }

  private def deepJsonObject(depth: Int): JsonValue = {
    var value: JsonValue = JsonValue.Null
    for _ <- 0 until depth do value = JsonValue.Object(Map("a" -> value))
    value
  }

  private def deepXml(depth: Int): XmlNode = {
    var node: XmlNode = XmlNode.Element(qname("a"), List.empty, List.empty)
    for _ <- 1 until depth do node = XmlNode.Element(qname("a"), List.empty, List(node))
    node
  }

  private def deepYamlMapping(depth: Int): YamlValue = {
    var value: YamlValue = YamlValue.Null
    for _ <- 0 until depth do value = YamlValue.Mapping(Map("a" -> value))
    value
  }

  private def deepYamlSequence(depth: Int): YamlValue = {
    var value: YamlValue = YamlValue.Null
    for _ <- 0 until depth do value = YamlValue.Sequence(List(value))
    value
  }

  private def deepTomlValue(depth: Int): TomlValue = {
    var value: TomlValue = TomlValue.InlineTable(Map.empty)
    for _ <- 0 until depth do value = TomlValue.InlineTable(Map("a" -> value))
    value
  }

  private def deepTomlDocument(depth: Int): TomlDocument = {
    var table: TomlTable = emptyTable
    for _ <- 0 until depth do table = (isArrayTable = false, pairs = Map.empty, subtables = Map("a" -> List(table)))
    table
  }

  // ==== RS1: O(depth) output configurations at 50,000 depth ====

  test("JSON compact formats a 50,000-deep object through String and sink") {
    val depth = 50000
    val value = deepJsonObject(depth)
    val rendered = formatJson(value)
    assertEquals(rendered.length, 6 * depth + 4)
    val sink = new CountingSink
    formatJsonTo(value, sink)
    assertEquals(sink.length, (6L * depth + 4L))
  }

  test("XML indent 0 formats a 50,000-deep element tree through String and sink") {
    val depth = 50000
    val node = deepXml(depth)
    val rendered = formatXml(node, indent = 0)
    assertEquals(rendered.length, 9 * (depth - 1) + 4)
    val sink = new CountingSink
    formatXmlTo(node, sink, indent = 0)
    assertEquals(sink.length, (9L * (depth - 1) + 4L))
  }

  test("YAML indent 0 formats a 50,000-deep mapping through String and sink") {
    val depth = 50000
    val value = deepYamlMapping(depth)
    val rendered = formatYaml(value, indent = 0)
    assertEquals(rendered.length, 3 * depth + 4)
    val sink = new CountingSink
    formatYamlTo(value, sink, indent = 0)
    assertEquals(sink.length, (3L * depth + 4L))
  }

  test("YAML indent 0 formats a 50,000-deep sequence through String and sink") {
    val depth = 50000
    val value = deepYamlSequence(depth)
    val rendered = formatYaml(value, indent = 0)
    assertEquals(rendered.length, 2 * depth + 4)
    val sink = new CountingSink
    formatYamlTo(value, sink, indent = 0)
    assertEquals(sink.length, (2L * depth + 4L))
  }

  test("TOML inline tables format at 50,000 depth through String and sink") {
    val depth = 50000
    val value = deepTomlValue(depth)
    val rendered = formatTomlValue(value)
    assertEquals(rendered.length, 8 * depth + 4)
    val sink = new CountingSink
    formatTomlValueTo(value, sink)
    assertEquals(sink.length, (8L * depth + 4L))
  }

  test("TOML document streams at 50,000 nested subtable depth with a counting sink") {
    val depth = 50000
    val sink = new CountingSink
    formatTomlTo(deepTomlDocument(depth), sink)
    assertEquals(sink.length, depth.toLong * depth.toLong + 4L * depth.toLong - 2L)
  }

  test("TOML document renders a 1,000-deep subtable chain to a String") {
    val depth = 1000
    val rendered = formatToml(deepTomlDocument(depth))
    assertEquals(rendered.length, depth * depth + 4 * depth - 2)
    assert(rendered.startsWith("[a]\n\n[a.a]"))
  }

  test("default-indent XML, YAML, and JSON pretty stream at 5,000 depth") {
    val depth = 5000
    val xmlSink = new CountingSink
    formatXmlTo(deepXml(depth), xmlSink)
    assert(xmlSink.length > 0L)

    val yamlSink = new CountingSink
    formatYamlTo(deepYamlMapping(depth), yamlSink)
    assert(yamlSink.length > 0L)

    val jsonSink = new CountingSink
    formatJsonTo(deepJsonObject(depth), jsonSink, prettyFormat)
    assert(jsonSink.length > 0L)
  }

  // ==== RS2: iterative toInlineValue ====

  test("toInlineValue converts 50,000 nested subtables without recursion") {
    val depth = 50000
    val inlined = toInlineValue(deepTomlDocument(depth))
    var current: TomlValue = inlined
    var levels = 0
    var done = false
    while !done do {
      current match {
        case TomlValue.InlineTable(pairs) =>
          pairs.get("a") match {
            case Some(next) =>
              levels += 1
              current = next
            case None => done = true
          }
        case _ => fail("expected nested InlineTable chain")
      }
    }
    assertEquals(levels, depth)
  }

  test("toInlineValue preserves single-subtable, array-table, and overwrite rules") {
    val single: TomlTable = (isArrayTable = false, pairs = Map("k" -> TomlValue.Integer(1)), subtables = Map.empty)
    val arrayLeaf = arrayTable(pairs = Map("k" -> TomlValue.Integer(2)))
    val root: TomlTable = (
      isArrayTable = false,
      pairs = Map("k" -> TomlValue.String("shadowed")),
      subtables = Map(
        "single" -> List(single),
        "array" -> List(arrayLeaf),
        "multi" -> List(single, single),
        "k" -> List(single)
      )
    )
    val pairs = toInlineValue(root).pairs
    assert(
      pairs("single") match {
        case _: TomlValue.InlineTable => true
        case _ => false
      }
    )
    assert(
      pairs("array") match {
        case _: TomlValue.Array => true
        case _ => false
      }
    )
    assert(
      pairs("multi") match {
        case _: TomlValue.Array => true
        case _ => false
      }
    )
    assert(
      pairs("k") match {
        case _: TomlValue.InlineTable => true
        case _ => false
      }
    )
  }

  // ==== String wrapper and builder sink equivalence ====

  test("JSON String wrapper matches the builder-backed sink for each config") {
    val value = JsonValue.Object(
      Map(
        "a" -> JsonValue.Array(
          List(
            JsonValue.Null,
            JsonValue.Bool(true),
            JsonValue.Number(42.0),
            JsonValue.Str("x\n\"y"),
            JsonValue.Array(List.empty),
            JsonValue.Object(Map.empty)
          )
        ),
        "nested" -> JsonValue.Object(Map("b" -> JsonValue.Number(3.5), "c" -> JsonValue.Object(Map.empty)))
      )
    )
    val configs: List[JsonFormatConfig] = List(
      compactFormat,
      prettyFormat,
      (indent = 0, newlines = false, sortKeys = true),
      (indent = 2, newlines = true, sortKeys = true),
      (indent = 1, newlines = true, sortKeys = false)
    )
    for config <- configs do {
      val builder = new StringBuilder
      formatJsonTo(value, StringSink.forBuilder(builder), config)
      assertEquals(builder.toString, formatJson(value, config))
    }
  }

  test("XML String wrapper matches the builder-backed sink for default and non-zero depth") {
    val node = XmlNode.Element(
      qnameWith("ns", "root"),
      List((qname("id"), "a&b<\"c\">'")),
      List(
        XmlNode.Comment("note"),
        XmlNode.Element(qname("empty"), List.empty, List.empty),
        XmlNode.Element(qname("inline"), List.empty, List(XmlNode.Text("x&y<z>"))),
        XmlNode.Element(
          qname("nested"),
          List.empty,
          List(
            XmlNode.Text("text"),
            XmlNode.CData("raw<&"),
            XmlNode.ProcessingInstruction("pi", "data")
          )
        )
      )
    )
    val configs = List((0, 0), (2, 0), (3, 2), (2, 1))
    for (indent, depth) <- configs do {
      val builder = new StringBuilder
      formatXmlTo(node, StringSink.forBuilder(builder), indent, depth)
      assertEquals(builder.toString, formatXml(node, indent, depth))
    }
  }

  test("YAML String wrapper matches the builder-backed sink for default and non-zero depth") {
    val value = YamlValue.Mapping(
      Map(
        "seq" -> YamlValue.Sequence(
          List(
            YamlValue.String("  leading"),
            YamlValue.String("trailing  "),
            YamlValue.Sequence(List(YamlValue.Integer(1), YamlValue.String("a:b"))),
            YamlValue.Mapping(
              Map("k" -> YamlValue.String(" v"), "nested" -> YamlValue.Mapping(Map("z" -> YamlValue.Null)))
            )
          )
        ),
        "scalar" -> YamlValue.String("  padded"),
        "emptySeq" -> YamlValue.Sequence(Nil),
        "emptyMap" -> YamlValue.Mapping(Map.empty),
        "key with space" -> YamlValue.Boolean(true),
        "float" -> YamlValue.Float(Double.NaN)
      )
    )
    val configs = List((0, 0), (2, 0), (2, 2), (3, 1), (0, 2))
    for (indent, depth) <- configs do {
      val builder = new StringBuilder
      formatYamlTo(value, StringSink.forBuilder(builder), indent, depth)
      assertEquals(builder.toString, formatYaml(value, indent, depth))
    }
  }

  test("YAML stripLeading behavior is preserved for leading-whitespace scalars") {
    assertEquals(formatYaml(YamlValue.Sequence(List(YamlValue.String("  x")))), "- x")
    assertEquals(formatYaml(YamlValue.Mapping(Map("k" -> YamlValue.String("  x")))), "k: x")
  }

  test("TOML String wrappers match the builder-backed sinks") {
    val value = TomlValue.InlineTable(
      Map(
        "arr" -> TomlValue.Array(
          List(
            TomlValue.Integer(1),
            TomlValue.Array(Nil),
            TomlValue.InlineTable(Map.empty),
            TomlValue.String("a\"b\n")
          )
        ),
        "s" -> TomlValue.String("x"),
        "bad key" -> TomlValue.Boolean(false)
      )
    )
    val valueBuilder = new StringBuilder
    formatTomlValueTo(value, StringSink.forBuilder(valueBuilder))
    assertEquals(valueBuilder.toString, formatTomlValue(value))

    val doc: TomlDocument = (
      isArrayTable = false,
      pairs = Map("top" -> TomlValue.Integer(1), "has space" -> TomlValue.String("x")),
      subtables = Map(
        "regular" -> List((isArrayTable = false, pairs = Map("x" -> TomlValue.Integer(2)), subtables = Map.empty)),
        "repeated" -> List(
          arrayTable(pairs = Map("n" -> TomlValue.Integer(1))),
          arrayTable(pairs = Map("n" -> TomlValue.Integer(2)))
        ),
        "nested" -> List(
          (
            isArrayTable = false,
            pairs = Map.empty,
            subtables = Map(
              "child" -> List((isArrayTable = false, pairs = Map("k" -> TomlValue.Integer(3)), subtables = Map.empty))
            )
          )
        )
      )
    )
    val docBuilder = new StringBuilder
    formatTomlTo(doc, StringSink.forBuilder(docBuilder))
    assertEquals(docBuilder.toString, formatToml(doc))

    val emptyBuilder = new StringBuilder
    formatTomlTo(emptyTable, StringSink.forBuilder(emptyBuilder))
    assertEquals(emptyBuilder.toString, formatToml(emptyTable))
    assertEquals(emptyBuilder.toString, "")
  }

  test("XML and YAML document formatters keep their existing output") {
    val xmlDoc = (
      version = "1.0",
      encoding = Some("UTF-8"),
      standalone = None,
      root = XmlNode.Element(qname("root"), List.empty, List.empty)
    )
    assertEquals(formatXmlDocument(xmlDoc), "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<root/>")

    val yamlDoc = (
      root = YamlValue.Mapping(Map("a" -> YamlValue.Integer(1))),
      directives = List("%YAML 1.2")
    )
    assertEquals(formatYamlDocument(yamlDoc), "%YAML 1.2\n---\na: 1")
  }
}
