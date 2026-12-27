# Migration guide

## Source repositories

The source repositories under the old `hakimjonas/` organization are:

- `hakimjonas/eru`
- `hakimjonas/sarati`
- `hakimjonas/valar`
- `hakimjonas/rumil`
- `hakimjonas/eru-http`
- `hakimjonas/vaire`
- `hakimjonas/melian`

These repositories are frozen. `eru`, `sarati`, `valar`, `rumil`, and `eru-http` are imported under `eru/`, `sarati/`, `valar/`, `rumil/`, and `eru-http/`. The remaining import order is:

```text
vaire, melian
```

## Release status

The monorepo has no release workflow yet. No `org.ardaproject` library artifacts are published at `1.1.0-alpha.2`; old `net.ghoula` artifacts remain the published releases until the first monorepo publication. Old repositories stay frozen and unarchived until then.

## Coordinates and packages

- Group: `org.ardaproject`.
- Unified version: `1.1.0-alpha.2`.
- Library artifact names stay stable.
- Rename `net.ghoula.*` packages to `org.ardaproject.*`.
- Rename `net.ghoula.sbt.*` to `org.ardaproject.sbt.*` where relevant.
- The sbt plugin artifact is `arda-sbt_sbt2_3`.
- Old `net.ghoula` artifacts remain historical.
- Dual publishing is prohibited. Each library has one active copy in `arda-scala` after its import.

## Build migration

- Remove `net.ghoula:sbt-ghoula`.
- Remove GitHub Packages resolvers and credentials.
- Use `org.ardaproject:arda-sbt:0.1.8`, resolved from Maven Central.
- Map old settings and override files as applicable:
  - `ghoulaScalacOptionsExtra` → `ardaScalacOptionsExtra`
  - `ghoulaScalafixStrict` → `ardaScalafixStrict`
  - `project/ghoula.scalafix.conf` → `project/arda.scalafix.conf`
  - `project/ghoula.scalafmt.conf` → `project/arda.scalafmt.conf`
- Keep `ardaScalacOptionsExtra` at library module scope when modules are imported. The root scaffold does not set it globally.
- The Eru import uses the plugin-generated configuration and does not copy the old override files.
- Use `ardaCheckVersions` for toolchain checks and `ardaConfigs` for generated files under `target/arda/`.
- Keep root `.scalafmt.conf` and `.scalafix.conf` absent because the plugin guard rejects them. Put overrides in `project/arda.*` files.

Remaining imports keep Scala 3.9.0 LTS and use the latest stable direct dependencies. Pending dependency updates:

- `vaire`: Spark 4.3.0, ujson 4.4.3; munit 1.3.7.
- `melian`: munit 1.3.7.

Sarati uses the shared root `Dependencies.scala` munit version 1.3.7. The root `project/plugins.sbt` includes sbt-assembly 2.5.0 for Sarati benchmarks.

Other remaining libraries already have the current dependency baseline.

## Imported Eru modules

The `eru` import defines `eruCore`, `eruRuntime`, `eruTestkit`, `eruIntegrationTest`, `eruDocs`, and `eruExamples` under `eru/`. The published artifact names are `eru-core`, `eru-runtime`, and `eru-testkit`; integration tests, docs, and examples have `publish / skip := true`.

The imported checks are:

```sh
sbt -batch "ardaCheckVersions; compile"
sbt -batch "ardaCheckVersions; scalafixAll --check; scalafmtCheckAll; scalafmtSbtCheck"
sbt -batch "eruCore/Test/test; eruTestkit/Test/test"
sbt -batch "eruIntegrationTest/Test/test"
sbt -batch "eruExamples/compile"
sbt -batch "eruDocs/mdoc"
```

## Imported Sarati module

The `sarati` import defines `sarati` and `saratiBenchmarks` under `sarati/`. The published module is `sarati`; benchmarks have `publish / skip := true` and are invoked explicitly.

```sh
sbt -batch "sarati/Test/test"
sbt -batch "saratiBenchmarks/Compile/compile; saratiBenchmarks/Jmh/compile; saratiBenchmarks/assembly"
```

## Imported Valar modules

The `valar` import defines `valarCore`, `valarMunit`, `valarTranslator`, and `valarBenchmarks` under `valar/`. The published artifact names are `valar-core`, `valar-munit`, and `valar-translator`; benchmarks have `publish / skip := true`.

The Valar license changes from MIT to LGPL-3.0-or-later. Its direct dependencies use scala-java-time and scala-java-time-tzdb 2.11.0, the shared munit 1.3.7, and JMH 1.37. There is no previous `org.ardaproject` artifact baseline for MiMa.

```sh
sbt -batch "valarCore/Test/test; valarMunit/Test/test; valarTranslator/Test/test"
sbt -batch "valarCore/mdoc --check; valarMunit/mdoc --check; valarTranslator/mdoc --check"
sbt -batch "valarBenchmarks/Jmh/compile"
```

## Imported eru-http modules

The `eru-http` import defines `eruHttpCore`, `eruHttpClient`, `eruHttpServer`, `eruHttpAcme`, `eruHttpExamples`, and `eruHttpDocs` under `eru-http/`. The published artifact names are `eru-http-core`, `eru-http-client`, `eru-http-server`, and `eru-http-acme`; `eru-http-examples` and `eru-http-docs` have `publish / skip := true`.

The packages `net.ghoula.eru.http` and `net.ghoula.eru` map to `org.ardaproject.eru.http` and `org.ardaproject.eru`, with standalone examples under `org.ardaproject.eru.http.examples`. Coordinates move from `net.ghoula` to `org.ardaproject`. The monorepo `eruCore` and `eruRuntime` projects replace the old external Eru dependency. The direct dependencies are brotli4j 1.24.0 in core, caffeine 3.3.1 in server, and the shared munit 1.3.7 in tests. eru-http uses LGPL-3.0-or-later. There is no previous `org.ardaproject` artifact baseline for MiMa.

Documentation is compiled by mdoc from `eru-http/docs-src` into `eru-http/eru-http-docs/target/mdoc`, then copied to `eru-http/` by `eruHttpDocs/docsCopyRoot`. The hostile suites are opt-in through `HOSTILE=true`. The retained scripts are `scripts/run-h2spec.sh`, `scripts/run-hpack-vectors.sh`, `scripts/run-h2-compliance.sh`, and `autobahn/run-autobahn-tests.sh`, all run from the monorepo root; the old documentation-consistency scripts and old CI workflows are excluded.

```sh
sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull; eruHttpAcme/Test/testFull; eruHttpExamples/Test/testFull"
HOSTILE=true sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull"
sbt -batch "eruHttpExamples/compile"
sbt -batch "eruHttpDocs/mdoc; eruHttpDocs/docsCopyRoot"
```

## Imported Rumil modules

The `rumil` import defines `rumilCore`, `rumilParsers`, `rumilInterop`, and `rumilBenchmarks` under `rumil/`. The published artifact names are `rumil-core`, `rumil-parsers`, and `rumil-interop`; benchmarks have `publish / skip := true`.

The `parser` and `parsers` packages map to `org.ardaproject.rumil` and `org.ardaproject.rumil.parsers`, with standalone examples under `org.ardaproject.rumil.examples`. Rumil uses LGPL-3.0-or-later. Shared munit 1.3.7 and the monorepo `sarati` project replace the old external Sarati dependency. The cats-parse, zio-parser, ScalaCheck, and JMH dependencies are retained. There is no previous `org.ardaproject` artifact baseline for MiMa and no Rumil coverage or mdoc gate.

```sh
sbt -batch "rumilCore/Test/testFull; rumilParsers/Test/testFull; rumilInterop/Test/testFull"
sbt -batch "rumilBenchmarks/Compile/compile; rumilBenchmarks/Jmh/compile; rumilBenchmarks/assembly"
```

## Per-library checklist

For each remaining library, in the import order above:

1. Rename packages, imports, configuration strings, reflection strings, and documentation to `org.ardaproject.*`, including `org.ardaproject.sbt.*` where relevant.
2. Update dependency coordinates to `org.ardaproject`, keep artifact names stable, and use version `1.1.0-alpha.2`.
3. Keep the imported library licensed under LGPL-3.0-or-later.
4. Run tests, formatting checks, refactoring checks, and the version check:

   ```sh
   sbt -batch test
   sbt -batch scalafmtCheckAll
   sbt -batch "scalafixAll --check"
   sbt -batch ardaCheckVersions
   ```

5. Publish the imported modules to Maven Central under `org.ardaproject`, verify that the published POMs and artifacts resolve, and only then archive the old repository.

## Repository format

Use SHA-1 repository format because sbt-scalafix/JGit cannot read SHA-256 object IDs. Revisit this policy when JGit supports SHA-256.
