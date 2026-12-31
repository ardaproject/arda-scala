# Sarati

Sarati is a binary codec library and structural AST layer for Scala 3, with an XPath 1.0 evaluator over its XML AST. It has four parts:

1. **Binary codecs** (`org.ardaproject.sarati.SaratiCodec`): offset-based binary encoding and decoding for primitives, collections, and case classes/enums derived at compile time.
2. **Format ASTs** (`org.ardaproject.sarati.ast.*`): value trees for JSON, TOML, YAML, and XML, decoupled from text parsing, plus a formatter for each.
3. **Structural codec layer** (`org.ardaproject.sarati.codec`): `Decoder`/`Encoder` typeclasses that map the format ASTs to and from typed Scala data, with derivation for case classes.
4. **XPath** (`org.ardaproject.sarati.xpath`): an XPath 1.0 evaluator over the XML AST.

## Installation

Sarati is published to Maven Central:

```scala
libraryDependencies += "org.ardaproject" %% "sarati" % "1.1.0-alpha.2"
```

## Design

1. **Offset-based decoding.** `SaratiCodec.decode` takes an `IArray[Byte]`, an offset, and returns `Either[SaratiError, (A, Int)]` — the decoded value and the number of bytes consumed. Decoding a field out of a larger buffer leaves the caller at the next field.
2. **Compile-time derivation.** Product and sum codecs are derived from Mirrors by inline metaprogramming (`SaratiCodec.derived`): the expansion emits one Eval-mediated encode/decode call per field or per enum case and reports missing codecs at compile time, with the field names and the missing instance types. There is no runtime reflection.
3. **No runtime dependencies.** The main scope has no `libraryDependencies`; everything outside tests uses the Scala 3 standard library only.
4. **Explicit memory operations.** Wire assembly uses `System.arraycopy` and `Array` arithmetic (see `ByteOps`), with `IArray[Byte]` as the public byte type.

## Binary wire format

Products encode as the concatenation of their field encodings in declaration order; enums encode as the case ordinal followed by that case's payload. No field names, case names, or tags appear on the wire, so renaming or reordering fields or cases changes the format; appending new enum cases at the end keeps earlier ordinals stable.

| Type | Encoding |
|---|---|
| `Long`, `Int`, `Short` | ZigZag-mapped, then LEB128 varint |
| `Byte` | 1 raw byte |
| `Boolean` | 1 byte: `0x00` false, `0x01` true (any other value fails decode) |
| `Double`, `Float` | 8 / 4 bytes, IEEE 754 bits, big-endian (`doubleToLongBits`/`floatToIntBits`, so NaN values canonicalize) |
| `String` | LEB128 varint byte length, then UTF-8 bytes |
| `Option[A]` | 1 tag byte: `0x00` none, `0x01` then `A` |
| `List[A]` | LEB128 varint element count, then the elements |
| `IArray[Byte]` | LEB128 varint length, then the bytes |

Decode failures return `SaratiError`: `Eof` with the position reached, `VarintOverflow` past 64 bits, or `ParseError` for invalid tags and ordinals.

```scala
import org.ardaproject.sarati.*

case class DomainState(etag: String, nextFetch: Long) derives SaratiCodec

val state = DomainState("abc-123", 1709420400000L)

// Encodes to an IArray[Byte]
val bytes: IArray[Byte] = summon[SaratiCodec[DomainState]].encode(state)

// Decodes at an offset, returning the value and the bytes consumed
val decoded = summon[SaratiCodec[DomainState]].decode(bytes, offset = 0)
// Right((DomainState("abc-123", 1709420400000L), 14))
```

(The 14 bytes are the 1-byte length prefix plus 7 UTF-8 bytes for `abc-123`, and 6 ZigZag-varint bytes for the `Long`.)

### Enum derivation

Enum codecs derive from `Mirror.SumOf`. The ordinal encodes with the `Int` codec (ZigZag varint), then the case payload encodes like a product. A decode whose ordinal is out of range fails with `SaratiError.ParseError`.

```scala
enum LogicalPlan:
  case Filter(predicate: String)
  case Limit(n: Int)
  case Union(left: LogicalPlan, right: LogicalPlan)

object LogicalPlan:
  given SaratiCodec[LogicalPlan.Filter] = SaratiCodec.derived
  given SaratiCodec[LogicalPlan.Limit] = SaratiCodec.derived
  given SaratiCodec[LogicalPlan.Union] = SaratiCodec.derived
  given SaratiCodec[LogicalPlan] = SaratiCodec.derived

val plan = LogicalPlan.Union(LogicalPlan.Limit(100), LogicalPlan.Filter("age > 18"))
val payload: IArray[Byte] = summon[SaratiCodec[LogicalPlan]].encode(plan)
```

### Stack safety

Derived product and sum codecs and the built-in `Option` and `List` codecs suspend recursive encode and decode steps on the `org.ardaproject.sarati.codec.Eval` trampoline. Recursion depth through those codecs is bounded by heap; the JVM call stack depth stays constant. The test suite covers encode and decode at 50,000 depth for Option-recursive, List-recursive, and recursive-sum derived types under a forked `-Xss1m` JVM. A stack-invariance probe ladder passed 50,000, 100,000, 500,000, and 1,000,000 depth at `-Xss1m` under `-Xmx2g` with no stack ceiling (Temurin JDK 25.0.5.1+2, Linux x86_64, single machine). Binary encode time is Θ(depth²) because each recursion level copies the encoded child bytes; single-machine probe timings measured Option/List encode at about 0.54 s/0.60 s at 50,000, about 53 s at 500,000, and about 214 s at 1,000,000, and recursive-sum encode at about 0.33 s at 50,000 and about 94 s at 1,000,000. Decode is not Θ(depth²). These probe timings are not CI benchmarks.

Leaf codecs are invoked as leaves. A custom composite `SaratiCodec` that overrides only `encodeToArray` and `decode` keeps the trait defaults `encodeEval = Eval.now(encodeToArray(a))` and `decodeEval = Eval.now(decode(bytes, offset))`, which wrap the custom calls in `Eval.now` and are host-recursive; to suspend recursive calls the implementation must override `encodeEval` and `decodeEval` and defer recursive child calls on `Eval`. The trampoline does not change the binary wire format.

## The AST layer

Sarati defines the value trees that text parsers produce and codecs consume:

* `org.ardaproject.sarati.ast.json.JsonValue`
* `org.ardaproject.sarati.ast.toml.TomlValue` (+ `TomlTable`/`TomlDocument` for table structure)
* `org.ardaproject.sarati.ast.yaml.YamlValue`
* `org.ardaproject.sarati.ast.xml.XmlNode` (+ `XmlDocument`, `XmlConfig` presets)

Each package provides a formatter (`formatJson`, `formatToml`, `formatYaml`, `formatXml`/`formatXmlDocument`); text parsing itself is out of sarati's scope, which keeps the trees decoupled from any one parser. The formatters and TOML `toInlineValue` traversal use explicit heap worklists instead of host-stack recursion. Each formatter also has a streaming `*To` variant (`formatJsonTo`, `formatXmlTo`, `formatYamlTo`, `formatTomlValueTo`, `formatTomlTo`) that writes text in emission order to an `org.ardaproject.sarati.StringSink`. Indented output is Θ(depth²) bytes in the nesting depth; streaming bounds retained memory and does not bound the emitted byte count. The formatter tests cover 50,000-depth compact/indent-0 output (including TOML `toInlineValue`) and 5,000-depth default-indent pretty output under a forked `-Xss1m` JVM.

Default `equals`, `hashCode`, and `toString` on the AST enums and case classes are host-recursive over nested values (the register measured `jsonToString` overflowing at 1,000 depth under `-Xss1m`; structural equality and hashing use the same recursion path). Use an explicit traversal for deep trees.

## The structural codec layer

`Decoder[From, To]` maps an AST node to a typed value; `Encoder[A, To]` maps typed data back. `AstStruct` instances tell the derivation how to read fields out of each AST (JSON objects, TOML inline tables, YAML mappings, XML elements), and `AstBuilder` instances how to construct them — this is what `Decoder.derived`/`Encoder.derived` build on.

Details worth knowing before use:

* Derived product and sum encoders and decoders and the built-in composite `Option`, `List`, `Seq`, `Vector`, and `Map` encoders and decoders suspend recursive steps on `Eval`, so nesting depth through those built-in shapes is bounded by heap. The stack-safety tests cover 50,000-depth value-layer decode for the JSON Option-recursive product and 50,000-depth encode for List-, Seq-, Vector-, Map-, Option-recursive, and recursive-sum shapes across JSON, YAML, TOML, and XML (where the AST shape supports them), plus 100,000-element width cases. The 10,000-deep value-layer decode benchmark runs without `StackOverflowError` (see `benchmarks/results`). A custom composite `Encoder` or `Decoder` that overrides only `encode`/`decode` keeps the trait's host-recursive `Eval.now(encode(value))`/`Eval.now(decode(value))` default and must override `encodeEval`/`decodeEval` to suspend recursive calls.
* `FieldTransformer` renames or excludes fields at the AST boundary; the module ships `SnakeCase`, `KebabCase`, and `ScreamingSnakeCase`. An excluded field decodes exactly like a missing key: `None` for an `Option` field, `MissingField` error for a required one.
* Numeric decoding is strict: a `JsonValue.Number` decodes to `Int`/`Long`/`Byte`/`Short` only when it is whole and in range; otherwise the decode fails with `TypeMismatch`. (`Long` *encoding* to JSON goes through `Double` and loses precision past 2^53.)

## XPath

`org.ardaproject.sarati.xpath` evaluates XPath 1.0 expressions over `XmlNode` documents: all 13 axes, predicates with proximity positions, the full operator ladder, and the 27-function core library. `wrapDocument` builds the immutable node model (document-order indices, parent/ancestor navigation) from a parsed document in time linear in the node count; the scaling guard measures a 10k/40k median timing ratio of about 3.1 (expected linear ratio about 4, bound below 10) and a 50k-depth functional check. `xpathXmlConfig` is the `XmlConfig` preset XPath evaluation needs (whitespace preserved, comments/PIs/entities on). Evaluation runs on the `codec.Eval` trampoline, so expression depth is heap-bounded; the stack-invariance ladder passed 50k-1M depth at `-Xss1m` under `-Xmx2g` with no stack ceiling. `descendantText`/`stringValue` traverse with an explicit heap worklist; traversal time is linear in the visited nodes, and operations over node-sets retain their sorting and merging costs. Tests cover 50,000-depth documents and expression ASTs (negation, mixed binary chains, union, filters, function calls, and deep steps) under a forked `-Xss1m` JVM. Axis evaluation in `walkAxis` tests `Descendant`, `Following`, `Preceding`, and `DescendantOrSelf` containment in O(1) per node with the element subtree interval `[order, endOrder)` and `Document.order`, so an axis scan is linear in the visited node count; `Parent`, `Ancestor`, and `AncestorOrSelf` still navigate through the parent chain. `Document.parentOf` binary-searches interval starts and scans backward over ended intervals (O(depth) per call on nested shapes, more when many preceding siblings or subtrees have ended), and the loops are stack-safe.

Documented divergences: `id()` and `namespace-uri()` return empty results, the namespace axis is empty, and variable references evaluate to `Unsupported` errors. Evaluation errors are values (`Either[XPathError, XPathValue]`), not exceptions.
