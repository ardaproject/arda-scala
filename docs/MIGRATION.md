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

These repositories are frozen. `eru`, `sarati`, `valar`, `rumil`, `eru-http`, `vaire`, and `melian` are imported under `eru/`, `sarati/`, `valar/`, `rumil/`, `eru-http/`, `vaire/`, and `melian/`. No library imports remain.

## Release status

The first monorepo publication at `1.1.0-alpha.2` was released on 2026-12-28 from tag `v1.1.0-alpha.2` on commit `16f2af4c33078593e574fa19c933364862765ba0` via release workflow run `52309182561`. All 21 expected artifacts are published on Maven Central and passed the POM, signature, and consumer resolution checks in [First release verification](#first-release-verification). Old `net.ghoula` artifacts remain historical, and dual publishing remains prohibited. The old `hakimjonas/*` repositories are archived.

## Release workflow

The release workflow runs on `v*` tags. The tag format is `v<version>`; the first release tag was `v1.1.0-alpha.2`.

1. The `preflight` job checks that the tag version matches `ThisBuild / version` in `build.sbt`. A mismatch fails the workflow before publication.
2. The `ci` job calls `.github/workflows/ci.yml` and runs the full CI gates on the tag commit.
3. The `publish` job runs in the protected `maven-release` environment, which requires approval. It uses the environment secrets `PGP_SECRET`, `PGP_PASSPHRASE`, `SONATYPE_USERNAME`, and `SONATYPE_PASSWORD`.

Before publishing, the `publish` job checks the Maven Central POMs for the tag version. The expected 21 artifacts are:

- `eru-core_3`, `eru-runtime_3`, `eru-testkit_3`
- `sarati_3`
- `valar-core_3`, `valar-munit_3`, `valar-translator_3`
- `rumil-core_3`, `rumil-parsers_3`, `rumil-interop_3`
- `eru-http-core_3`, `eru-http-client_3`, `eru-http-server_3`, `eru-http-acme_3`
- `vaire-core_3`, `vaire-spark_3`
- `melian-core_3`, `melian-router_3`, `melian-openapi_3`, `melian-server_3`, `melian-test_3`

If all 21 POMs exist, the job reports that the version is already published and skips publication. If some but not all POMs exist, the job fails with the missing artifact list and does not republish. If none exist, the job runs `sbt -batch "+publishSigned; sonaRelease"`.

Check the published POMs and artifacts after a release with:

```sh
version=1.1.0-alpha.2
artifacts="eru-core_3 eru-runtime_3 eru-testkit_3 \
  sarati_3 \
  valar-core_3 valar-munit_3 valar-translator_3 \
  rumil-core_3 rumil-parsers_3 rumil-interop_3 \
  eru-http-core_3 eru-http-client_3 eru-http-server_3 eru-http-acme_3 \
  vaire-core_3 vaire-spark_3 \
  melian-core_3 melian-router_3 melian-openapi_3 melian-server_3 melian-test_3"
for artifact in $artifacts; do
  for ext in pom jar; do
    url="https://repo1.maven.org/maven2/org/ardaproject/${artifact}/${version}/${artifact}-${version}.${ext}"
    code=$(curl -s -o /dev/null -w '%{http_code}' "$url")
    echo "$code $url"
  done
done
```

Each POM and jar should return `200`. Using the same `version` and `artifacts` variables, verify that POM dependencies on monorepo modules use `org.ardaproject` coordinates and that every test-only dependency declares `<scope>test</scope>`:

```sh
for artifact in $artifacts; do
  echo "== ${artifact} =="
  curl -fsS "https://repo1.maven.org/maven2/org/ardaproject/${artifact}/${version}/${artifact}-${version}.pom" \
    | grep -E '<groupId>|<artifactId>|<version>|<scope>'
done
```

The old repositories are archived following the first monorepo publication and these verification checks.

### First release verification

- Tag `v1.1.0-alpha.2` is annotated tag object `9efd3c00f85097244d3ec2a648abebbdb22a3679`, targeting commit `16f2af4c33078593e574fa19c933364862765ba0`.
- Release workflow run `52309182561` succeeded. It was created `2026-12-28T13:53:36Z` and finished `2026-12-28T15:15:03Z`. The `preflight` and `ci / build` jobs succeeded, and the `publish` job succeeded in the `maven-release` environment with approval by `hakimjonas`.
- The 21 POMs, 21 jars, and 42 POM and jar `.asc` files returned HTTP 200 on `repo1.maven.org`.
- The POM audit found group `org.ardaproject` and version `1.1.0-alpha.2` on all 21 POMs, no `net.ghoula` coordinates, monorepo dependencies at `1.1.0-alpha.2`, and only `compile`, `test`, and `provided` scopes.
- 42/42 POM and jar `.asc` signatures verified with key `3B39BD6B15B5CFB2` (fingerprint `9102FFBB909BAF2B058409DD3B39BD6B15B5CFB2`).
- A Central-only consumer resolution test with an empty coursier cache resolved `org.ardaproject:melian-router_3:1.1.0-alpha.2` and its transitive graph, including `melian-core_3`, `sarati_3`, `rumil-parsers_3`, `valar-core_3`, the `eru-http-*` modules, and `eru-core_3`. The same test resolved `org.ardaproject:eru-testkit_3:1.1.0-alpha.2` and `org.ardaproject:eru-http-client_3:1.1.0-alpha.2`.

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

No library imports remain and no pending dependency updates remain. Sarati uses the shared root `Dependencies.scala` munit version 1.3.7. The root `project/plugins.sbt` includes sbt-assembly 2.5.0 for Sarati benchmarks.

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

## Imported vaire modules

The `vaire` import defines `vaireCore`, `vaireSpark`, and `vaireDocTool` under `vaire/`. The published artifact names are `vaire-core` and `vaire-spark`; `vaire-doc-tool` has `publish / skip := true`.

The package `net.ghoula.vaire` maps to `org.ardaproject.vaire`, and coordinates move from `net.ghoula` to `org.ardaproject`. The monorepo `rumilParsers` and `sarati` projects replace the external Sarati and Rumil dependencies. Direct dependencies are Spark SQL 4.3.0 in `vaireSpark`, ujson 4.4.3 in `vaireDocTool`, ScalaTest 3.2.20, ScalaCheck 1.20.0, and scalameta 4.17.4. Vaire has no munit dependency. The three Vaire projects use the strict scalafix configuration at `target/arda/.scalafix-strict.conf` while `ThisBuild / ardaScalafixStrict` stays false. Vaire uses LGPL-3.0-or-later. There is no previous `org.ardaproject` artifact baseline for MiMa.

The doc gates are `vaireDocCoverage`, `vaireReferenceCheck`, and `vaireClaimLedger`; the docTool runs with its working directory set to `vaire/`. `doc-coverage.json` keys use `org/ardaproject/vaire` paths. The retained Comet/Docker harness stays pinned to Spark 4.2.0 and its Comet snapshot, is documented in `vaire/docs/ci.md`, and is not part of root CI. The root CI runs the Vaire test suites with `FAST_TESTS=1` from a fresh sbt server.

```sh
sbt -batch vaireTestAll
sbt -batch "vaireDocCoverage; vaireReferenceCheck; vaireClaimLedger"
sbt -batch vaireTestSlow
sbt -batch vaireSpark/assembly
```

## Imported Melian modules

The `melian` import defines `melianCore`, `melianRouter`, `melianOpenapi`, `melianServer`, `melianTest`, and `melianDocTool` under `melian/`. The published artifact names are `melian-core`, `melian-router`, `melian-openapi`, `melian-server`, and `melian-test`; `melian-doc-tool` has `publish / skip := true`.

The package `net.ghoula.melian` maps to `org.ardaproject.melian`, and coordinates move from `net.ghoula` to `org.ardaproject`. The monorepo `eruHttpCore`, `eruHttpServer`, `eruHttpAcme`, `eruHttpClient` (Test), `sarati`, `rumilParsers`, and `valarCore` projects replace the external Arda dependencies. The shared munit 1.3.7 replaces munit 1.3.6; `melianDocTool` retains scalameta 4.17.4 and ScalaTest 3.2.20. The server middleware uses eru-http's validated `Cookie.of` and `ETag.of` APIs. All six Melian projects use the strict scalafix configuration at `target/arda/.scalafix-strict.conf` while `ThisBuild / ardaScalafixStrict` stays false. Melian uses LGPL-3.0-or-later. There is no previous `org.ardaproject` artifact baseline for MiMa.

The doc gate is `melianDocCoverage`; `melianDocTool` runs with its working directory set to `melian/`, and `doc-coverage.json` keys use `org/ardaproject/melian` paths. The five published library modules test with the shared munit version and `Test / fork := true`; `melianDocTool` tests with ScalaTest 3.2.20 and `Test / fork := true`, with `publish / skip := true`.

```sh
sbt -batch melianTestAll
sbt -batch melianDocCoverage
sbt -batch "melianRouter/Test/runMain org.ardaproject.melian.router.RouterBenchmark"
```

## Imported Rumil modules

The `rumil` import defines `rumilCore`, `rumilParsers`, `rumilInterop`, and `rumilBenchmarks` under `rumil/`. The published artifact names are `rumil-core`, `rumil-parsers`, and `rumil-interop`; benchmarks have `publish / skip := true`.

The `parser` and `parsers` packages map to `org.ardaproject.rumil` and `org.ardaproject.rumil.parsers`, with standalone examples under `org.ardaproject.rumil.examples`. Rumil uses LGPL-3.0-or-later. Shared munit 1.3.7 and the monorepo `sarati` project replace the old external Sarati dependency. The cats-parse, zio-parser, ScalaCheck, and JMH dependencies are retained. There is no previous `org.ardaproject` artifact baseline for MiMa and no Rumil coverage or mdoc gate.

```sh
sbt -batch "rumilCore/Test/testFull; rumilParsers/Test/testFull; rumilInterop/Test/testFull"
sbt -batch "rumilBenchmarks/Compile/compile; rumilBenchmarks/Jmh/compile; rumilBenchmarks/assembly"
```

## Per-library checklist

For any future library import:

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
