package org.ardaproject.sarati.ast.yaml

import scala.collection.mutable.ArrayDeque
import scala.language.strictEquality

import org.ardaproject.sarati.StringSink

/** A parsed YAML value. Scalars carry their inferred types: `Integer`/`Float`/`Boolean`/`Null`
  * reflect what the text layer recognized, and quoted or unresolvable scalars become `String`.
  */
enum YamlValue {
  case Null
  case Boolean(value: scala.Boolean)
  case Integer(value: Long)
  case Float(value: Double)
  case String(value: scala.Predef.String)
  case Sequence(elements: List[YamlValue])
  case Mapping(pairs: Map[scala.Predef.String, YamlValue])
}

object YamlValue {
  given CanEqual[YamlValue, YamlValue] = CanEqual.derived
}

/** A document's root value plus any verbatim directive lines (`%YAML`, `%TAG`). */
type YamlDocument = (
  root: YamlValue,
  directives: List[scala.Predef.String]
)

/** Renders `value` as YAML text at the given indent width. Strings and keys quote when required —
  * colliding with `true`/`false`/`null`/`~`/empty, or containing `:`, `#`, quotes, backslashes,
  * braces, brackets, commas, or newlines (keys additionally when they contain spaces) — with
  * `\`-escapes inside double quotes. Floats print as `.nan`/`.inf`/`-.inf` spellings where
  * applicable; block sequences and mappings nest under their key. The traversal uses an explicit
  * heap worklist, so host stack use is constant in nesting depth. Indented output is Θ(depth²)
  * bytes in the nesting depth; use [[formatYamlTo]] to stream it without retaining the result. The
  * stack-safety tests cover 50,000-depth indent-0 output and 5,000-depth default-indent output
  * under `-Xss1m`.
  */
def formatYaml(value: YamlValue, indent: Int = 2, depth: Int = 0): scala.Predef.String = {
  val builder = new StringBuilder
  formatYamlTo(value, StringSink.forBuilder(builder), indent, depth)
  builder.toString
}

/** Streams `value` as YAML text to `sink` in emission order using an explicit heap worklist, so
  * host stack use is constant in nesting depth. Output matches [[formatYaml]] for the same `indent`
  * and `depth`. Indented output is Θ(depth²) bytes in the nesting depth; streaming bounds retained
  * memory rather than emitted bytes.
  */
def formatYamlTo(value: YamlValue, sink: StringSink, indent: Int = 2, depth: Int = 0): Unit = {
  sealed trait YamlStep
  final case class ValueStep(value: YamlValue, depth: Int, stripLeading: scala.Boolean) extends YamlStep
  final case class MappingEntryStep(
    key: scala.Predef.String,
    value: YamlValue,
    depth: Int,
    stripLeading: scala.Boolean
  ) extends YamlStep
  final case class TextStep(text: scala.Predef.String) extends YamlStep

  def writeMaybeStripped(text: scala.Predef.String, strip: scala.Boolean): Unit =
    if strip then sink.write(text.stripLeading().nn) else sink.write(text)

  val worklist = new ArrayDeque[YamlStep]
  worklist.append(ValueStep(value, depth, stripLeading = false))
  while worklist.nonEmpty do {
    worklist.removeLast() match {
      case TextStep(text) => sink.write(text)
      case ValueStep(current, currentDepth, strip) =>
        val pad = " " * (indent * currentDepth)
        current match {
          case YamlValue.Sequence(elements) =>
            elements match {
              case Nil => writeMaybeStripped(s"$pad[]", strip)
              case head :: tail =>
                writeMaybeStripped(s"$pad- ", strip)
                val it = tail.reverseIterator
                while it.hasNext do {
                  val elem = it.next()
                  worklist.append(ValueStep(elem, currentDepth + 1, stripLeading = true))
                  worklist.append(TextStep(s"$pad- "))
                  worklist.append(TextStep("\n"))
                }
                worklist.append(ValueStep(head, currentDepth + 1, stripLeading = true))
            }
          case YamlValue.Mapping(pairs) =>
            pairs.toList match {
              case Nil => writeMaybeStripped(s"$pad{}", strip)
              case entries =>
                val it = entries.reverseIterator
                while it.hasNext do {
                  val (k, v) = it.next()
                  val entryStrip = if !it.hasNext then strip else false
                  worklist.append(MappingEntryStep(k, v, currentDepth, entryStrip))
                  if it.hasNext then worklist.append(TextStep("\n"))
                }
            }
          case scalar => writeMaybeStripped(pad + yamlScalarText(scalar), strip)
        }
      case MappingEntryStep(key, entryValue, entryDepth, strip) =>
        val pad = " " * (indent * entryDepth)
        entryValue match {
          case _: YamlValue.Mapping | _: YamlValue.Sequence =>
            writeMaybeStripped(s"$pad${quoteYamlKey(key)}:\n", strip)
            worklist.append(ValueStep(entryValue, entryDepth + 1, stripLeading = false))
          case scalar =>
            val formatted = yamlScalarText(scalar).stripLeading().nn
            writeMaybeStripped(s"$pad${quoteYamlKey(key)}: $formatted", strip)
        }
    }
  }
}

/** Renders directives (if any), the `---` document start marker, and the root value. */
def formatYamlDocument(doc: YamlDocument): scala.Predef.String = {
  val directives = doc.directives match {
    case Nil => ""
    case ds => ds.mkString("", "\n", "\n")
  }
  val builder = new StringBuilder
  val sink = StringSink.forBuilder(builder)
  sink.write(directives)
  sink.write("---\n")
  formatYamlTo(doc.root, sink)
  builder.toString
}

private def yamlScalarText(value: YamlValue): scala.Predef.String =
  value match {
    case YamlValue.Null => "null"
    case YamlValue.Boolean(b) => b.toString
    case YamlValue.Integer(n) => n.toString
    case YamlValue.Float(d) =>
      d match {
        case _ if d.isNaN => ".nan"
        case _ if d.isPosInfinity => ".inf"
        case _ if d.isNegInfinity => "-.inf"
        case _ => d.toString
      }
    case YamlValue.String(s) => quoteYamlString(s)
    case _: YamlValue.Sequence | _: YamlValue.Mapping => ""
  }

private def quoteYamlString(s: scala.Predef.String): scala.Predef.String =
  s match {
    case "true" | "false" | "null" | "~" | "" => s"\"$s\""
    case _ if needsYamlQuoting(s) => s"\"${escapeYaml(s)}\""
    case _ => s
  }

private def needsYamlQuoting(s: scala.Predef.String): Boolean =
  s.exists(c =>
    c == ':' || c == '#' || c == '\n' || c == '"' || c == '\'' || c == '{' || c == '}' || c == '[' ||
      c == ']' || c == ',' || c == '\\'
  )

private def escapeYaml(s: scala.Predef.String): scala.Predef.String =
  s.replace("\\", "\\\\")
    .replace("\"", "\\\"")
    .replace("\n", "\\n")
    .replace("\r", "\\r")
    .replace("\t", "\\t")

private def quoteYamlKey(key: scala.Predef.String): scala.Predef.String =
  key match {
    case "true" | "false" | "null" | "~" | "" => s"\"$key\""
    case _ if needsYamlQuoting(key) || key.contains(' ') => s"\"${escapeYaml(key)}\""
    case _ => key
  }
