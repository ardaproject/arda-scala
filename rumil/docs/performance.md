# Performance

Performance characteristics, in brief:

- **Failure paths are cheap**: error construction is deferred (`LazyFailure`/`LazyPartial`),
  so backtracking branches that fail allocate no error objects until an error surfaces.
- **Alternation dispatches once**: orElse chains flatten into a single choice with radix
  string matching, instead of walking nested alternatives.
- **Heap-trampolined `run` path**: `run` runs sequential chains, deep repetition, structural
  recursion, and the `Memo`, `Trace`, `Debug`, and `InternedGreen` wrapper frames on the
  `TrampolineOpt` heap trampoline. The test suite covers a 5,000,000-parser `~` chain, 100,000
  `flatMap` parsers, 1,000,000 `many` repetitions, 200,000-deep structural nesting, and
  50,000-deep `rule`/`memoize`/`trace`/`debug`/`internToken`/`internTree` nesting
  (`TrampolineStackSafetyTest`, `StructuralNestingStackSafety`,
  `TrampolineWrapperMemoStackSafety`). `runRecursive` and `interpret` call the recursive
  `interpretI` interpreter and are not stack-safe; `TrampolineOpt` calls `interpretI` for
  `Pratt` operator dispatch (`getOp`) and leaf parser cases.
- **Comparison**: competitive with cats-parse and zio-parser on most workloads, with wins on
  number parsing and first-match choice; repetition and sequential shapes are where
  cats-parse is ahead.

The benchmark sources live under `benchmarks/`, with a CI smoke step (fat jar runnable, no
measurement) keeping them executable.