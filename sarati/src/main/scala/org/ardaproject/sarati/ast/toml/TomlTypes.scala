package org.ardaproject.sarati.ast.toml

import java.time.{LocalDate, LocalDateTime, LocalTime, OffsetDateTime}
import scala.collection.mutable.ArrayDeque
import scala.language.strictEquality

import org.ardaproject.sarati.StringSink

/** A parsed TOML value. Inline tables are the only table representation in a `TomlValue`;
  * document-level table structure uses [[TomlTable]] and flattens to a `TomlValue` via
  * [[toInlineValue]].
  */
enum TomlValue {
  case String(value: scala.Predef.String)
  case Integer(value: Long)
  case Float(value: Double)
  case Boolean(value: scala.Boolean)
  case DateTime(value: OffsetDateTime)
  case LocalDateTime(value: java.time.LocalDateTime)
  case LocalDate(value: java.time.LocalDate)
  case LocalTime(value: java.time.LocalTime)
  case Array(elements: List[TomlValue])
  case InlineTable(pairs: Map[scala.Predef.String, TomlValue])
}

object TomlValue {
  given CanEqual[TomlValue, TomlValue] = CanEqual.derived
}

/** A TOML table's key/value pairs and subtables, preserving whether it was declared as an array
  * table. [[TomlDocument]] is the root table.
  */
type TomlTable = (
  isArrayTable: scala.Boolean,
  pairs: Map[scala.Predef.String, TomlValue],
  subtables: Map[scala.Predef.String, List[TomlTable]]
)

type TomlDocument = TomlTable

/** An empty regular table. */
def emptyTable: TomlTable = (
  isArrayTable = false,
  pairs = Map.empty,
  subtables = Map.empty
)

/** A table declared with `[[name]]`. */
def arrayTable(
  pairs: Map[scala.Predef.String, TomlValue] = Map.empty,
  subtables: Map[scala.Predef.String, List[TomlTable]] = Map.empty
): TomlTable = (
  isArrayTable = true,
  pairs = pairs,
  subtables = subtables
)

/** Splits a dotted key into its path segments; empty segments are dropped. No quoting or whitespace
  * handling — `"a.b"` and `"a . b"` both split at the dot.
  */
type KeyPath = List[scala.Predef.String]

def parseKeyPath(key: scala.Predef.String): KeyPath =
  key.split('.').toList.filter(_.nonEmpty)

/** Renders a single TOML value: strings with the short escapes, floats as TOML `nan`/`inf`
  * spellings, datetimes in their `java.time` `toString` form. Keys inside inline tables quote when
  * they are not bare keys (bare: `A-Za-z0-9_-`); the same rule applies to table keys and headers in
  * [[formatToml]]. The traversal uses an explicit heap worklist, so host stack use is constant in
  * nesting depth; use [[formatTomlValueTo]] to stream the output without retaining the result. The
  * stack-safety tests cover 50,000-depth inline tables under `-Xss1m`.
  */
def formatTomlValue(value: TomlValue): scala.Predef.String = {
  val builder = new StringBuilder
  formatTomlValueTo(value, StringSink.forBuilder(builder))
  builder.toString
}

/** Streams a single TOML value to `sink` in emission order using an explicit heap worklist, so host
  * stack use is constant in nesting depth. Output matches [[formatTomlValue]]. Streaming bounds
  * retained memory rather than emitted bytes.
  */
def formatTomlValueTo(value: TomlValue, sink: StringSink): Unit = {
  sealed trait TomlValueStep
  final case class ValueStep(value: TomlValue) extends TomlValueStep
  final case class TextStep(text: scala.Predef.String) extends TomlValueStep

  val worklist = new ArrayDeque[TomlValueStep]
  worklist.append(ValueStep(value))
  while worklist.nonEmpty do {
    worklist.removeLast() match {
      case TextStep(text) => sink.write(text)
      case ValueStep(current) =>
        current match {
          case TomlValue.String(s) => sink.write(formatTomlString(s))
          case TomlValue.Integer(n) => sink.write(n.toString)
          case TomlValue.Float(d) =>
            if d.isNaN then sink.write("nan")
            else if d.isPosInfinity then sink.write("inf")
            else if d.isNegInfinity then sink.write("-inf")
            else sink.write(d.toString)
          case TomlValue.Boolean(b) => sink.write(if b then "true" else "false")
          case TomlValue.DateTime(dt) => sink.write(dt.toString)
          case TomlValue.LocalDateTime(dt) => sink.write(dt.toString)
          case TomlValue.LocalDate(d) => sink.write(d.toString)
          case TomlValue.LocalTime(t) => sink.write(t.toString)
          case TomlValue.Array(elements) =>
            sink.write("[")
            worklist.append(TextStep("]"))
            val it = elements.reverseIterator
            while it.hasNext do {
              val elem = it.next()
              worklist.append(ValueStep(elem))
              if it.hasNext then worklist.append(TextStep(", "))
            }
          case TomlValue.InlineTable(pairs) =>
            sink.write("{ ")
            worklist.append(TextStep(" }"))
            val it = pairs.toList.reverseIterator
            while it.hasNext do {
              val (k, v) = it.next()
              worklist.append(ValueStep(v))
              worklist.append(TextStep(" = "))
              worklist.append(TextStep(formatTomlKey(k)))
              if it.hasNext then worklist.append(TextStep(", "))
            }
        }
    }
  }
}

/** Quotes a TOML key unless it is a bare key (nonempty, `A-Za-z0-9_-` only). */
private def formatTomlKey(key: scala.Predef.String): scala.Predef.String =
  if key.nonEmpty && key.forall(c => c.isLetterOrDigit || c == '_' || c == '-') then key
  else formatTomlString(key)

private def formatTomlString(s: scala.Predef.String): scala.Predef.String = {
  val escaped = s
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
    .replace("\n", "\\n")
    .replace("\r", "\\r")
    .replace("\t", "\\t")
  s"\"$escaped\""
}

/** Converts a parsed [[TomlTable]] (e.g. a whole `TomlDocument` from `parseToml`) into an
  * inline-table [[TomlValue]] so codec derivation can decode it: subtables become nested
  * `InlineTable`s, and array-of-tables become `Array`s of `InlineTable`s. A single regular subtable
  * stays a bare `InlineTable` (not wrapped in an array). If a pair and a subtable share a name
  * (invalid TOML), the subtable wins. The conversion walks the subtable tree with an explicit heap
  * stack and computes tables bottom-up, so host stack use is constant in nesting depth.
  */
def toInlineValue(table: TomlTable): TomlValue.InlineTable = {
  val order = scala.collection.mutable.ArrayBuffer.empty[TomlTable]
  val stack = new ArrayDeque[TomlTable]
  stack.append(table)
  while stack.nonEmpty do {
    val current = stack.removeLast()
    order += current
    val it = current.subtables.valuesIterator
    while it.hasNext do {
      val tables = it.next()
      val tableIt = tables.iterator
      while tableIt.hasNext do stack.append(tableIt.next())
    }
  }
  val converted = new java.util.IdentityHashMap[TomlTable, TomlValue.InlineTable]()
  var i = order.length - 1
  while i >= 0 do {
    val current = order(i)
    val subFields: Map[scala.Predef.String, TomlValue] = current.subtables.view.mapValues { tables =>
      val values = tables.map(sub => converted.get(sub).nn)
      if tables.length == 1 && !tables.head.isArrayTable then values.head
      else TomlValue.Array(values)
    }.toMap
    converted.put(current, TomlValue.InlineTable(current.pairs ++ subFields))
    i -= 1
  }
  converted.get(table).nn
}

/** Renders a [[TomlDocument]] in table form: top-level `key = value` lines, then each subtable
  * under a `[name]` header (array tables as one `[[name]]` header per element), with nested
  * subtables traversed by an explicit heap worklist so host stack use is constant in nesting depth.
  * Keys and header names quote when they are not bare keys. A pair and a subtable sharing a name
  * render both — producing invalid TOML; parsers cannot produce such tables (a header name
  * displaces a same-named key). Nested headers carry the full dotted path, so output is Θ(depth²)
  * bytes in the nesting depth; use [[formatTomlTo]] to stream it without retaining the result. The
  * stack-safety tests stream a 50,000-depth subtable chain with a counting sink and render a
  * 1,000-deep subtable chain to a string.
  */
def formatToml(doc: TomlDocument): scala.Predef.String = {
  val builder = new StringBuilder
  formatTomlTo(doc, StringSink.forBuilder(builder))
  builder.toString
}

/** Streams a [[TomlDocument]] in table form to `sink` in emission order using an explicit heap
  * worklist, so host stack use is constant in nesting depth. Output matches [[formatToml]]. Nested
  * headers carry the full dotted path, so output is Θ(depth²) bytes in the nesting depth; streaming
  * bounds retained memory rather than emitted bytes.
  */
def formatTomlTo(doc: TomlDocument, sink: StringSink): Unit = {
  sealed trait TomlDocStep
  final case class TableStep(table: TomlTable, headerPath: scala.Predef.String) extends TomlDocStep
  final case class PairLineStep(key: scala.Predef.String, value: TomlValue) extends TomlDocStep
  final case class HeaderLineStep(headerPath: scala.Predef.String, isArrayTable: scala.Boolean) extends TomlDocStep
  final case class BlankLineStep() extends TomlDocStep

  val worklist = new ArrayDeque[TomlDocStep]
  worklist.append(TableStep(doc, ""))
  var firstLine = true

  def beginLine(): Unit =
    if firstLine then firstLine = false
    else sink.write("\n")

  while worklist.nonEmpty do {
    worklist.removeLast() match {
      case TableStep(table, headerPath) =>
        val subtableEntries = table.subtables.toList
        val subIt = subtableEntries.reverseIterator
        while subIt.hasNext do {
          val (name, tables) = subIt.next()
          val formattedName = formatTomlKey(name)
          val childPath = if headerPath.isEmpty then formattedName else s"$headerPath.$formattedName"
          val tableIt = tables.reverseIterator
          while tableIt.hasNext do {
            val subtable = tableIt.next()
            worklist.append(TableStep(subtable, childPath))
            worklist.append(HeaderLineStep(childPath, subtable.isArrayTable))
            worklist.append(BlankLineStep())
          }
        }
        val pairIt = table.pairs.toList.reverseIterator
        while pairIt.hasNext do {
          val (k, v) = pairIt.next()
          worklist.append(PairLineStep(k, v))
        }
      case PairLineStep(key, value) =>
        beginLine()
        sink.write(formatTomlKey(key))
        sink.write(" = ")
        formatTomlValueTo(value, sink)
      case HeaderLineStep(path, isArrayTable) =>
        beginLine()
        if isArrayTable then sink.write("[[") else sink.write("[")
        sink.write(path)
        if isArrayTable then sink.write("]]") else sink.write("]")
      case BlankLineStep() =>
        if firstLine then () // drop the leading empty line, matching stripPrefix("\n")
        else sink.write("\n")
    }
  }
}
