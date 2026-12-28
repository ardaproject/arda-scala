# arda-scala

`arda-scala` is the monorepo for Arda Project Scala libraries. It uses `org.ardaproject:arda-sbt:0.1.8` for toolchain checks and generated scalafmt and scalafix configuration.

## Status

`eru`, `sarati`, `valar`, `rumil`, `eru-http`, `vaire`, and `melian` are imported under `eru/`, `sarati/`, `valar/`, `rumil/`, `eru-http/`, `vaire/`, and `melian/`. Eru's published modules are `eru-core`, `eru-runtime`, and `eru-testkit`; Sarati's published module is `sarati`. Valar's published modules are `valar-core`, `valar-munit`, and `valar-translator`; Valar benchmarks are included without publishing. Rumil's published modules are `rumil-core`, `rumil-parsers`, and `rumil-interop`; Rumil benchmarks are included without publishing. Eru-http's published modules are `eru-http-core`, `eru-http-client`, `eru-http-server`, and `eru-http-acme`; `eru-http-examples` and `eru-http-docs` are included without publishing. Vaire's published modules are `vaire-core` and `vaire-spark`; `vaire-doc-tool` is included without publishing. Melian's published modules are `melian-core`, `melian-router`, `melian-openapi`, `melian-server`, and `melian-test`; `melian-doc-tool` is included without publishing. Integration tests, documentation, benchmarks, and examples are included in the build without publishing.

## Toolchain and build

- sbt 2.1.4
- Scala 3.9.0
- JDK 25.0.5.1 or newer

The sbt plugin declaration is:

```scala
addSbtPlugin("org.ardaproject" % "arda-sbt" % "0.1.8")
```

Run the version check and compile with:

```sh
sbt -batch "ardaCheckVersions; compile"
```

Run `sbt -batch ardaConfigs` to write the generated configuration under `target/arda/`.

## Release

The release workflow in `.github/workflows/release.yml` runs on `v*` tags. It verifies that the tag version matches `ThisBuild / version`, runs the full CI gates, and publishes the 21 library artifacts to Maven Central from the `maven-release` environment, which requires approval. The first release, `v1.1.0-alpha.2`, was published on 2026-12-28; the 21 expected artifacts are published on Maven Central. Old repositories remain frozen and unarchived, and archiving them is the remaining human step. See [the migration guide](docs/MIGRATION.md#release-workflow) for the artifact list and post-publication checks.

## Imported library

| Library | Location | Modules |
| --- | --- | --- |
| `eru` | `eru/` | `eru-core`, `eru-runtime`, `eru-testkit` |
| `sarati` | `sarati/` | `sarati` |
| `valar` | `valar/` | `valar-core`, `valar-munit`, `valar-translator` |
| `rumil` | `rumil/` | `rumil-core`, `rumil-parsers`, `rumil-interop` |
| `eru-http` | `eru-http/` | `eru-http-core`, `eru-http-client`, `eru-http-server`, `eru-http-acme` |
| `vaire` | `vaire/` | `vaire-core`, `vaire-spark` |
| `melian` | `melian/` | `melian-core`, `melian-router`, `melian-openapi`, `melian-server`, `melian-test` |

Eru-http `eru-http-examples` and `eru-http-docs` are non-publishing. Vaire `vaire-doc-tool` is non-publishing. Melian `melian-doc-tool` is non-publishing.

## Planned libraries

No library imports remain.

## Eru build and test commands

```sh
sbt -batch "ardaCheckVersions; compile"
sbt -batch "ardaCheckVersions; scalafixAll --check; scalafmtCheckAll; scalafmtSbtCheck"
sbt -batch "eruCore/Test/test; eruTestkit/Test/test"
sbt -batch "eruIntegrationTest/Test/test"
sbt -batch "eruExamples/compile"
sbt -batch "eruDocs/mdoc"
```

## Sarati build and test commands

```sh
sbt -batch "sarati/Test/test"
sbt -batch "saratiBenchmarks/Compile/compile; saratiBenchmarks/Jmh/compile; saratiBenchmarks/assembly"
```

## Valar build and test commands

```sh
sbt -batch "valarCore/Test/test; valarMunit/Test/test; valarTranslator/Test/test"
sbt -batch "valarCore/mdoc --check; valarMunit/mdoc --check; valarTranslator/mdoc --check"
sbt -batch "valarBenchmarks/Jmh/compile"

scala_version=$(sed -n 's/.*scalaVersion := "\(.*\)"/\1/p' build.sbt | head -1)
for module in valar-core valar-munit valar-translator; do
  mkdir -p "target/out/jvm/scala-${scala_version}/${module}/scoverage-data"
done
sbt shutdown
XDG_CACHE_HOME=$(mktemp -d) sbt -batch \
  "coverage; valarCore/test; valarMunit/test; valarTranslator/test; coverageReport"
```

## Rumil build and test commands

```sh
sbt -batch "rumilCore/Test/testFull; rumilParsers/Test/testFull; rumilInterop/Test/testFull"
sbt -batch "rumilBenchmarks/Compile/compile; rumilBenchmarks/Jmh/compile; rumilBenchmarks/assembly"
```

## Eru-http build and test commands

```sh
sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull; eruHttpAcme/Test/testFull; eruHttpExamples/Test/testFull"
HOSTILE=true sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull"
sbt -batch "eruHttpExamples/compile"
sbt -batch "eruHttpDocs/mdoc; eruHttpDocs/docsCopyRoot"
```

## Vaire build and test commands

```sh
sbt -batch vaireTestAll
sbt -batch "vaireDocCoverage; vaireReferenceCheck; vaireClaimLedger"
sbt -batch vaireTestSlow
sbt -batch vaireSpark/assembly
```

## Melian build and test commands

```sh
sbt -batch melianTestAll
sbt -batch melianDocCoverage
sbt -batch "melianRouter/Test/runMain org.ardaproject.melian.router.RouterBenchmark"
```

See [the migration guide](docs/MIGRATION.md) for source repositories, coordinate changes, and per-library checks.

## License

`arda-scala` is licensed under LGPL-3.0-or-later. See [LICENSE](LICENSE).
