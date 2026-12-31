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

    // XML: each non-leaf element (depth k, 0 <= k < depth - 1) emits 2k pad + "<a>\n" plus
    // "\n" + 2k close pad + "</a>" = 4k + 9 chars; the leaf emits 2(depth - 1) pad + "<a/>".
    // Sum = 2*d^2 + 5*d - 3. A missing newline changes the length by -1 per level; a wrong indent
    // width changes the pad contribution at every level. Child ordering is pinned by the literal
    // tests and the depth-3 exact output below (a single-child chain has no sibling order).
    val xmlSink = new CountingSink
    formatXmlTo(deepXml(depth), xmlSink)
    assertEquals(xmlSink.length, 2L * depth * depth + 5L * depth - 3L)

    // YAML: each outer mapping line (0 <= k < depth - 1) emits 2k pad + "a:\n" = 2k + 3 chars;
    // the innermost line emits 2(depth - 1) pad + "a: null". Sum = d^2 + 2*d + 4. A missing
    // newline or wrong indent changes the length; sibling/child order is pinned by the literals.
    val yamlSink = new CountingSink
    formatYamlTo(deepYamlMapping(depth), yamlSink)
    assertEquals(yamlSink.length, 1L * depth * depth + 2L * depth + 4L)

    // JSON pretty: each object level (0 <= k < depth) emits 2k pad + "\"a\":" ... "{\n" and
    // "\n" + 2k close pad + "}" = 4k + 10 chars, ending in "null" (4). Sum = 2*d^2 + 8*d + 4.
    // A missing newline or wrong indent changes the length; key/child order is pinned by literals.
    val jsonSink = new CountingSink
    formatJsonTo(deepJsonObject(depth), jsonSink, prettyFormat)
    assertEquals(jsonSink.length, 2L * depth * depth + 8L * depth + 4L)
  }

  test("default-indent XML, YAML, and JSON pretty output at depth 3 matches exact literals") {
    // Sanity values that validate the closed-form length formulas in the 5,000-depth test above.
    val depth = 3
    assertEquals(formatXml(deepXml(depth)), "<a>\n  <a>\n    <a/>\n  </a>\n</a>")
    assertEquals(formatYaml(deepYamlMapping(depth)), "a:\n  a:\n    a: null")
    assertEquals(
      formatJson(deepJsonObject(depth), prettyFormat),
      "{\n  \"a\":{\n    \"a\":{\n      \"a\":null\n    }\n  }\n}"
    )
    assertEquals(formatXml(deepXml(depth)).length, 2 * depth * depth + 5 * depth - 3)
    assertEquals(formatYaml(deepYamlMapping(depth)).length, depth * depth + 2 * depth + 4)
    assertEquals(formatJson(deepJsonObject(depth), prettyFormat).length, 2 * depth * depth + 8 * depth + 4)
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
    // Each literal is derived from the JSON formatter rules and verified against the pre-#43
    // golden output at f8c826b^: key order, array order, escaping of '\n' and '"', and indentation
    // are all pinned independently of the formatter call.
    val configs: List[(JsonFormatConfig, String)] = List(
      (
        compactFormat,
        "{\"a\":[null,true,42,\"x\\n\\\"y\",[],{}],\"nested\":{\"b\":3.5,\"c\":{}}}"
      ),
      (
        prettyFormat,
        "{\n  \"a\":[\n    null,\n    true,\n    42,\n    \"x\\n\\\"y\",\n    [],\n    {}\n  ],\n  \"nested\":{\n    \"b\":3.5,\n    \"c\":{}\n  }\n}"
      ),
      (
        (indent = 0, newlines = false, sortKeys = true),
        "{\"a\":[null,true,42,\"x\\n\\\"y\",[],{}],\"nested\":{\"b\":3.5,\"c\":{}}}"
      ),
      (
        (indent = 2, newlines = true, sortKeys = true),
        "{\n  \"a\":[\n    null,\n    true,\n    42,\n    \"x\\n\\\"y\",\n    [],\n    {}\n  ],\n  \"nested\":{\n    \"b\":3.5,\n    \"c\":{}\n  }\n}"
      ),
      (
        (indent = 1, newlines = true, sortKeys = false),
        "{\n \"a\":[\n  null,\n  true,\n  42,\n  \"x\\n\\\"y\",\n  [],\n  {}\n ],\n \"nested\":{\n  \"b\":3.5,\n  \"c\":{}\n }\n}"
      )
    )
    for (config, expected) <- configs do {
      val builder = new StringBuilder
      formatJsonTo(value, StringSink.forBuilder(builder), config)
      assertEquals(builder.toString, expected)
      assertEquals(formatJson(value, config), expected)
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
    // Expected text pins attribute escaping (&, <, >, ", '), child order, per-line indentation
    // for the starting depth, and the inline single-text-child form. Derived from the XML
    // formatter rules and verified against the pre-#43 golden output at f8c826b^.
    val configs: List[((Int, Int), String)] = List(
      (
        (0, 0),
        "<ns:root id=\"a&amp;b&lt;&quot;c&quot;&gt;&apos;\">\n<!--note-->\n<empty/>\n<inline>x&amp;y&lt;z&gt;</inline>\n<nested>\ntext\n<![CDATA[raw<&]]>\n<?pi data?>\n</nested>\n</ns:root>"
      ),
      (
        (2, 0),
        "<ns:root id=\"a&amp;b&lt;&quot;c&quot;&gt;&apos;\">\n  <!--note-->\n  <empty/>\n  <inline>x&amp;y&lt;z&gt;</inline>\n  <nested>\n    text\n    <![CDATA[raw<&]]>\n    <?pi data?>\n  </nested>\n</ns:root>"
      ),
      (
        (3, 2),
        "      <ns:root id=\"a&amp;b&lt;&quot;c&quot;&gt;&apos;\">\n         <!--note-->\n         <empty/>\n         <inline>x&amp;y&lt;z&gt;</inline>\n         <nested>\n            text\n            <![CDATA[raw<&]]>\n            <?pi data?>\n         </nested>\n      </ns:root>"
      ),
      (
        (2, 1),
        "  <ns:root id=\"a&amp;b&lt;&quot;c&quot;&gt;&apos;\">\n    <!--note-->\n    <empty/>\n    <inline>x&amp;y&lt;z&gt;</inline>\n    <nested>\n      text\n      <![CDATA[raw<&]]>\n      <?pi data?>\n    </nested>\n  </ns:root>"
      )
    )
    for ((indent, depth), expected) <- configs do {
      val builder = new StringBuilder
      formatXmlTo(node, StringSink.forBuilder(builder), indent, depth)
      assertEquals(builder.toString, expected)
      assertEquals(formatXml(node, indent, depth), expected)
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
    // Expected text pins map iteration order, sequence order, quote-triggering values (a:b,
    // key with space), NaN spelling, empty collection forms, leading-whitespace stripping, and
    // indentation at the starting depth. Derived from the YAML formatter rules and verified
    // against the pre-#43 golden output at f8c826b^.
    val configs: List[((Int, Int), String)] = List(
      (
        (0, 0),
        "float: .nan\nemptyMap:\n{}\nscalar: padded\nseq:\n- leading\n- trailing  \n- - 1\n- \"a:b\"\n- k: v\nnested:\nz: null\n\"key with space\": true\nemptySeq:\n[]"
      ),
      (
        (2, 0),
        "float: .nan\nemptyMap:\n  {}\nscalar: padded\nseq:\n  - leading\n  - trailing  \n  - - 1\n    - \"a:b\"\n  - k: v\n    nested:\n      z: null\n\"key with space\": true\nemptySeq:\n  []"
      ),
      (
        (2, 2),
        "    float: .nan\n    emptyMap:\n      {}\n    scalar: padded\n    seq:\n      - leading\n      - trailing  \n      - - 1\n        - \"a:b\"\n      - k: v\n        nested:\n          z: null\n    \"key with space\": true\n    emptySeq:\n      []"
      ),
      (
        (3, 1),
        "   float: .nan\n   emptyMap:\n      {}\n   scalar: padded\n   seq:\n      - leading\n      - trailing  \n      - - 1\n         - \"a:b\"\n      - k: v\n         nested:\n            z: null\n   \"key with space\": true\n   emptySeq:\n      []"
      ),
      (
        (0, 2),
        "float: .nan\nemptyMap:\n{}\nscalar: padded\nseq:\n- leading\n- trailing  \n- - 1\n- \"a:b\"\n- k: v\nnested:\nz: null\n\"key with space\": true\nemptySeq:\n[]"
      )
    )
    for ((indent, depth), expected) <- configs do {
      val builder = new StringBuilder
      formatYamlTo(value, StringSink.forBuilder(builder), indent, depth)
      assertEquals(builder.toString, expected)
      assertEquals(formatYaml(value, indent, depth), expected)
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
    // Expected text pins inline-table key quoting, empty-table spacing "{  }", array separators,
    // string escape output, and key order. Derived from the TOML formatter rules and verified
    // against the pre-#43 golden output at f8c826b^.
    val expectedValue = "{ arr = [1, [], {  }, \"a\\\"b\\n\"], s = \"x\", \"bad key\" = false }"
    val valueBuilder = new StringBuilder
    formatTomlValueTo(value, StringSink.forBuilder(valueBuilder))
    assertEquals(valueBuilder.toString, expectedValue)
    assertEquals(formatTomlValue(value), expectedValue)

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
    // Expected text pins header order, blank-line placement, array-table double brackets, quoted
    // header names, nested header paths, and pair order.
    val expectedDoc =
      "top = 1\n\"has space\" = \"x\"\n\n[regular]\nx = 2\n\n[[repeated]]\nn = 1\n\n[[repeated]]\nn = 2\n\n[nested]\n\n[nested.child]\nk = 3"
    val docBuilder = new StringBuilder
    formatTomlTo(doc, StringSink.forBuilder(docBuilder))
    assertEquals(docBuilder.toString, expectedDoc)
    assertEquals(formatToml(doc), expectedDoc)

    val emptyBuilder = new StringBuilder
    formatTomlTo(emptyTable, StringSink.forBuilder(emptyBuilder))
    assertEquals(emptyBuilder.toString, "")
    assertEquals(formatToml(emptyTable), "")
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
