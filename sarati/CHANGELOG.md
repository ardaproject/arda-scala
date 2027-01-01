# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- `SaratiCodec.encodeEval` and `SaratiCodec.decodeEval` expose each binary codec as an `Eval`
  program so derived and composite codecs can suspend recursive steps on the heap trampoline.
  Existing `encodeToArray` and `decode` signatures and defaults are unchanged; the trait methods
  default to `Eval.now` wrappers around `encodeToArray` and `decode`.
- `StringSink` and streaming formatter entry points `formatJsonTo`, `formatXmlTo`,
  `formatYamlTo`, `formatTomlValueTo`, and `formatTomlTo`. The sink receives formatter text
  in emission order and the caller controls retention; streaming bounds retained memory, not
  the emitted byte count.

### Changed

- **License** — moved from GPL-3.0-or-later to LGPL-3.0-or-later across the LICENSE file
  and build metadata. LGPL keeps the copyleft protection of the source while permitting
  applications to link and use the library without license obligations on application code.

### Fixed

- XPath attribute nodes now keep their owning element's source attribute order and receive
  consecutive document-order slots directly after the element and before its children.
  `Document.parentOf(attribute.order)` and `AttributeNode.parent` return the owning element instead
  of that element's parent or the document, and `wrapDocument` no longer assigns the owning
  element's order to every attribute. `Axis.Descendant` and `Axis.DescendantOrSelf` exclude the
  context element's own attributes, keeping the pinned axis outputs unchanged, and
  `Axis.FollowingSibling` and `Axis.PrecedingSibling` return empty for attribute contexts.
- Derived product and sum binary codecs and the built-in binary `Option` and `List` codecs
  suspend recursive encode and decode through the `Eval` trampoline, so deeply nested recursive
  values encode and decode without `StackOverflowError` under `-Xss1m`. The binary wire format
  is unchanged; leaf and user-defined codec implementations remain caller-managed.
- XPath `descendantText` and `stringValue` traverse with an explicit heap worklist instead of
  host-stack recursion, and the XPath evaluator suspends recursive expression branches (`Or`, `And`,
  `Comparison`, `Arithmetic`, `Negation`, `Union`, `Filter`, and `FunctionCall`) and its internal
  re-entry points on the `Eval` trampoline, so deeply nested documents and expression ASTs evaluate
  without `StackOverflowError` under `-Xss1m`.
- `formatJson`, `formatXml`, `formatYaml`, `formatToml`, `formatTomlValue`, and TOML
  `toInlineValue` now use explicit heap worklists instead of host-stack recursion, so deeply
  nested values render and convert without `StackOverflowError` under `-Xss1m`. Indented
  formatter output remains Θ(depth²) bytes in the nesting depth because each level repeats its
  indentation.
- `org.ardaproject.sarati.xpath.wrapDocument` computes its parent-to-child entry map once
  instead of rebuilding it for each element, so wrapping a document takes linear rather than
  quadratic time in its node count.
- Derived product encoders and the `List`, `Seq`, `Vector`, and `Map` encoders suspend recursive
  construction with `Eval.defer`, so deeply nested recursive values encode without
  `StackOverflowError` under `-Xss1m` across JSON, YAML, TOML, and XML.
- XPath axis evaluation for `Descendant`, `DescendantOrSelf`, `Following`, and `Preceding` now tests
  containment with the element `[order, endOrder)` interval and `Document.order` in O(1) per
  candidate instead of walking the parent chain, so axis scans over deep documents are linear in
  the visited node count. Axis ordering and outputs are unchanged; `Document.parentOf` keeps its
  O(depth) backward-scan cost.

## [1.0.0-alpha] - 2026-09

Initial public release.

### Added

- `SaratiCodec`: offset-based binary encoding and decoding for primitives, collections, and case classes and enums derived at compile time.
- Format ASTs for JSON, TOML, YAML, and XML, decoupled from text parsing, with a formatter for each.
- `Decoder`/`Encoder` typeclasses that map the format ASTs to and from typed Scala data, with derivation for case classes.
- An XPath 1.0 evaluator over the XML AST: all 13 axes, predicates with proximity positions, the full operator ladder, and the 27-function core library.
