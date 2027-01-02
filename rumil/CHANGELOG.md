# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Changed

- **License** — moved from GPL-3.0-or-later to LGPL-3.0-or-later across the LICENSE file,
  build metadata, and documentation. LGPL keeps the copyleft protection of the source while
  permitting applications to link and use the libraries without license obligations on
  application code.
- **Dependency** — `sarati` moved to 1.0.0-alpha.3 (license-metadata-only upstream release;
  no API change).

### Removed

- **Sarati re-exports** — `parsers.{json,xml,toml,yaml,xpath}` no longer re-export Sarati's
  formatters and XPath AST types (`formatJson`, `formatXml`, `formatToml*`, `formatYaml*`,
  `compactFormat`, `prettyFormat`, `JsonFormatConfig`, `toInlineValue`, `XPathExpr`, `Step`,
  `Axis`, `NodeTest`, `NameTest`, `BinaryOp`, `ArithOp`). Import them from Sarati directly
  (`org.ardaproject.sarati.ast.json.*`, `org.ardaproject.sarati.ast.xml.*`, `org.ardaproject.sarati.ast.toml.*`,
  `org.ardaproject.sarati.ast.yaml.*`, `org.ardaproject.sarati.xpath.*`): every consumer already
  declares `sarati` (the AST types appear throughout Rumil's public signatures), and each
  library's compatibility surface should be exactly its own. Rumil's own API — the parsers
  and combinators — is unchanged.

### Fixed

- **Pratt null-`opTable` `getOp`** — `pratt` grammars whose operator symbols cannot compile into
  the character `opTable` now evaluate `getOp` on a `TrampolineOpt` continuation frame
  (`PrattGetOp`) instead of calling `interpretI` synchronously, so deeply wrapped `getOp` parsers
  parse without `StackOverflowError` under `-Xss1m`. Results, consumed counts, partial/error
  outcomes, postfix/infix handling, and the compiled `opTable` fast path are unchanged.
- **Trampoline wrappers and memoization** — `rule`, `memoize`, `trace`, `debug`, `internToken`, and
  `internTree` now run through `TrampolineOpt` continuation frames, so deep nesting parses without
  `StackOverflowError` under `-Xss1m`.
- **XPath printer** — `printXPath` now traverses the expression AST iteratively with an explicit
  heap worklist, so deep expressions no longer overflow the JVM stack. Output is unchanged.
- **TOML table freeze** — `parseToml` now freezes nested tables with an explicit heap stack, so deep
  table headers parse without `StackOverflowError`. Table shape and array flags are unchanged.
- **XML DTD entity helpers** — `parseXml` now detects entity cycles and expands replacement text with
  explicit heap worklists, so deep internal entity chains parse without `StackOverflowError`. Cycle,
  strictness, external/unparsed entity, and attribute rules are unchanged; expanded output remains
  uncapped.
- **Consumed accounting in `TrampolineOpt`** — `Attempt` reifies its inner `Result` with outer
  consumed `0` relative to entry and full inner consumption in the result; `memoize` and `rule`
  cache-hit and left-recursion consumed counts now match `runRecursive`. Differential tests compare
  `run` against `runRecursive` for `Attempt`, `Memo`, and the wrapper frames with composite inner
  parsers.

## [1.0.0-alpha] - 2026-09

Initial public release.

### Added

- Core parser combinators with a structural-first design: lossless, resilient parsing with `Result.Partial` for error recovery, `GreenNode` syntax trees preserving all source information, and position tracking for every failure.
- Format parsers for JSON, XML, TOML, CSV, YAML, Protobuf, and XPath 1.0 (producing sarati's `XPathExpr` AST, with `printXPath`).
- Left recursion via the `rule` combinator (seed-growth algorithm) and memoization with cycle detection.
- Fast alternation: `orElse`/`|` flatten nested chains into a single `Choice` (and a radix `StringChoice` for pure-string alternatives); skip fusion for `<*`/`*>`; `firstCharChoice`; and a `cFamilyPrecedence` pratt preset.
- `recover(p, fallback)` for parser-level error recovery with error tracking.

### Deprecated

- The `rumil-interop` module (`org.ardaproject.rumil.interop`) — a pre-Sarati twin of the codec layer — is deprecated and scheduled for removal in 1.0. Use `org.ardaproject:sarati` codec derivation instead.

### Changed

- Toolchain: sbt 2.0.7, Scala 3.8.4, sarati 1.0.0-alpha, munit 1.3.5.
