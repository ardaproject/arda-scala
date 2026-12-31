package org.ardaproject.sarati.ast.json

import scala.collection.mutable.ArrayDeque
import scala.language.strictEquality

import org.ardaproject.sarati.StringSink

/** A parsed JSON value. Numbers are `Double` — JSON integers outside the exact-`Double` range
  * (2^53) lose precision once parsed; there is no integer variant.
  */
enum JsonValue {
  case Null
  case Bool(value: Boolean)

  /** A JSON number: `value` is the parsed double, `raw` the token exactly as it appeared in the
    * text (`Some("1.0")`, `Some("1e10")`, `Some("1E+5")` are distinct spellings of the same double)
    * — `None` when constructed programmatically, where no token exists. Equality includes `raw`;
    * consumers needing the original spelling fall back to the canonical form when `raw` is empty.
    */
  case Number(value: Double, raw: Option[String] = None)
  case Str(value: String)
  case Array(elements: List[JsonValue])
  case Object(fields: Map[String, JsonValue])
}

object JsonValue {
  given CanEqual[JsonValue, JsonValue] = CanEqual.derived
}

/** Formatter configuration: `indent` spaces per level, `newlines` between elements, and optional
  * key sorting ([[sortKeys]]). Object key order is the map's iteration order unless sorted.
  */
type JsonFormatConfig = (
  indent: Int,
  newlines: Boolean,
  sortKeys: Boolean
)

/** Single-line output, keys in iteration order. */
val compactFormat: JsonFormatConfig = (
  indent = 0,
  newlines = false,
  sortKeys = false
)

/** Two-space indented, one element per line, keys in iteration order. */
val prettyFormat: JsonFormatConfig = (
  indent = 2,
  newlines = true,
  sortKeys = false
)

/** Renders `value` as JSON text. Strings escape `\`, `"`, the C0 control characters, and the
  * standard short escapes; whole numbers within `Long` range print without a decimal point (`1` not
  * `1.0`), larger whole numbers print in exponent form (`1.0E20`), and non-finite doubles (`NaN`,
  * the infinities — unrepresentable in JSON) print as `null`. The formatter is canonical: a
  * [[JsonValue.Number]]'s preserved `raw` token is not consulted. The traversal uses an explicit
  * heap worklist, so host stack use is constant in nesting depth. Indented output is Θ(depth²)
  * bytes in the nesting depth; use [[formatJsonTo]] to stream it without retaining the result. The
  * stack-safety tests cover 50,000-depth compact output and 5,000-depth default-indent output under
  * `-Xss1m`.
  */
def formatJson(value: JsonValue, config: JsonFormatConfig = compactFormat): String = {
  val builder = new StringBuilder
  formatJsonTo(value, StringSink.forBuilder(builder), config)
  builder.toString
}

/** Streams `value` as JSON text to `sink` in emission order using an explicit heap worklist, so
  * host stack use is constant in nesting depth. Output matches [[formatJson]] for the same
  * `config`. Indented output is Θ(depth²) bytes in the nesting depth; streaming bounds retained
  * memory rather than emitted bytes.
  */
def formatJsonTo(value: JsonValue, sink: StringSink, config: JsonFormatConfig = compactFormat): Unit = {
  sealed trait JsonStep
  final case class ValueStep(value: JsonValue, depth: Int) extends JsonStep
  final case class TextStep(text: String) extends JsonStep

  val worklist = new ArrayDeque[JsonStep]
  worklist.append(ValueStep(value, 0))
  while worklist.nonEmpty do {
    worklist.removeLast() match {
      case TextStep(text) => sink.write(text)
      case ValueStep(current, depth) =>
        current match {
          case JsonValue.Null => sink.write("null")
          case JsonValue.Bool(b) => sink.write(b.toString)
          case JsonValue.Number(n, _) =>
            n match {
              case _ if n.isNaN || n.isInfinite => sink.write("null")
              case _ if n.isWhole && n.abs <= Long.MaxValue.toDouble => sink.write(n.toLong.toString)
              case _ => sink.write(n.toString)
            }
          case JsonValue.Str(s) => sink.write(formatJsonString(s))
          case JsonValue.Array(elements) =>
            elements match {
              case Nil => sink.write("[]")
              case _ =>
                config.newlines match {
                  case true =>
                    val pad = " " * (config.indent * (depth + 1))
                    val closePad = " " * (config.indent * depth)
                    sink.write("[\n")
                    worklist.append(TextStep(s"\n$closePad]"))
                    val it = elements.reverseIterator
                    while it.hasNext do {
                      val elem = it.next()
                      worklist.append(ValueStep(elem, depth + 1))
                      worklist.append(TextStep(pad))
                      if it.hasNext then worklist.append(TextStep(",\n"))
                    }
                  case false =>
                    sink.write("[")
                    worklist.append(TextStep("]"))
                    val it = elements.reverseIterator
                    while it.hasNext do {
                      val elem = it.next()
                      worklist.append(ValueStep(elem, depth + 1))
                      if it.hasNext then worklist.append(TextStep(","))
                    }
                }
            }
          case JsonValue.Object(fields) =>
            val pairs = fields.toList
            pairs match {
              case Nil => sink.write("{}")
              case _ =>
                val sorted = if config.sortKeys then pairs.sortBy(_._1) else pairs
                config.newlines match {
                  case true =>
                    val pad = " " * (config.indent * (depth + 1))
                    val closePad = " " * (config.indent * depth)
                    sink.write("{\n")
                    worklist.append(TextStep(s"\n$closePad}"))
                    val it = sorted.reverseIterator
                    while it.hasNext do {
                      val (k, v) = it.next()
                      worklist.append(ValueStep(v, depth + 1))
                      worklist.append(TextStep(":"))
                      worklist.append(TextStep(formatJsonString(k)))
                      worklist.append(TextStep(pad))
                      if it.hasNext then worklist.append(TextStep(",\n"))
                    }
                  case false =>
                    sink.write("{")
                    worklist.append(TextStep("}"))
                    val it = sorted.reverseIterator
                    while it.hasNext do {
                      val (k, v) = it.next()
                      worklist.append(ValueStep(v, depth + 1))
                      worklist.append(TextStep(":"))
                      worklist.append(TextStep(formatJsonString(k)))
                      if it.hasNext then worklist.append(TextStep(","))
                    }
                }
            }
        }
    }
  }
}

private def formatJsonString(s: String): String = {
  val escaped = s.flatMap {
    case '\\' => "\\\\"
    case '"' => "\\\""
    case '\n' => "\\n"
    case '\r' => "\\r"
    case '\t' => "\\t"
    case '\b' => "\\b"
    case '\f' => "\\f"
    case c if c < '\u0020' => f"\\u${c.toInt}%04x"
    case c => c.toString
  }
  s"\"$escaped\""
}
