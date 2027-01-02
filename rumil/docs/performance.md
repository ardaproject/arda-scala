# Performance

Performance characteristics, in brief:

- **Failure paths are cheap**: error construction is deferred (`LazyFailure`/`LazyPartial`),
  so backtracking branches that fail allocate no error objects until an error surfaces.
- **Alternation dispatches once**: orElse chains flatten into a single choice with radix
  string matching, instead of walking nested alternatives.
- **Heap-trampolined `run` path**: `run` runs sequential chains, deep repetition, structural
  recursion, the `Pratt` null-`opTable` `getOp` slow path (`PrattGetOp`), and the `Memo`, `Trace`,
  `Debug`, and `InternedGreen` wrapper frames on the `TrampolineOpt` heap trampoline; `stepEval` is
  an exhaustive match over the `Parser` constructors. The test suite covers a 5,000,000-parser `~`
  chain, 100,000 `flatMap` parsers, 1,000,000 `many` repetitions, 200,000-deep structural nesting,
  50,000-deep `rule`/`memoize`/`trace`/`debug`/`internToken`/`internTree` nesting, and
  50,000-deep null-`opTable` `Pratt` `getOp` nesting (`TrampolineStackSafetyTest`,
  `StructuralNestingStackSafety`, `TrampolineWrapperMemoStackSafety`,
  `PrattNullOpTableSlowPathTests`). The stack-invariance ladder passed 50k, 100k, 500k, and 1M
  depth at `-Xss1m` under `-Xmx2g` with no ceiling at 1M, including the null-`opTable` `Pratt`
  `getOp` construction, and three-repetition `-Xss256k` versus `-Xss1m` comparisons at 50k, 100k,
  and 500k showed no stack-dependent pass depth (probe ladder; Temurin JDK 25.0.5.1+2, Linux
  x86_64, 186 GiB RAM, single machine; single-machine measurements, not a CI benchmark). Remaining
  limits: `runRecursive` and `interpret` call the recursive `interpretI` interpreter and are not
  stack-safe; leaf terminal parsers (`Succeed`, `Fail`, `FailWith`, `GetOffset`, `Satisfy`,
  `StringMatch`, `StringChoice`, `Eof`) are the only `interpretI` calls from `run` and return
  without evaluating a child; nested `Capture` copies captured substrings at each level, Θ(d²)
  bytes copied (measured about 204 ms at 50k and 43.4 s at 1M); default AST
  `equals`/`hashCode`/`toString` are host-recursive (`jsonToString` SOE measured at 1,000 under
  `-Xss1m`). `Attempt` reifies full inner consumption relative to entry with outer consumed `0`,
  and `Memo`/`rule` cache-hit and left-recursion consumed counts match `runRecursive`. The ladder
  covers the tested shapes and fixed entry points, not untested arbitrary grammar shapes.
- **Comparison**: competitive with cats-parse and zio-parser on most workloads, with wins on
  number parsing and first-match choice; repetition and sequential shapes are where
  cats-parse is ahead.

The benchmark sources live under `benchmarks/`, with a CI smoke step (fat jar runnable, no
measurement) keeping them executable.