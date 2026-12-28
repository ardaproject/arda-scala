# arda-scala

`arda-scala` is the monorepo for the Arda Project Scala libraries. It collects a Scala 3 stack targeting JDK 25: effects on Java virtual threads, codecs and format ASTs, validation, parser combinators, HTTP client and server, columnar datasets, and a compile-time web framework.

Each library lives in its own directory and keeps its own README, documentation, and tests.

## Ecosystem

| Library | Directory | Purpose | Published modules |
| --- | --- | --- | --- |
| [Eru](eru/README.md) | `eru/` | Effect system on Java virtual threads with typed error channels and scoped resource handling. | `eru-core`, `eru-runtime`, `eru-testkit` |
| [Sarati](sarati/README.md) | `sarati/` | Binary codecs and structural ASTs for JSON, TOML, YAML, and XML, with structural codec derivation and an XPath 1.0 evaluator. | `sarati` |
| [Valar](valar/README.md) | `valar/` | Type-safe validation derived from Scala 3 types, with accumulated validation errors. | `valar-core`, `valar-munit`, `valar-translator` |
| [Rumil](rumil/README.md) | `rumil/` | Parser combinators with lossless syntax trees, error recovery, and left-recursion support. | `rumil-core`, `rumil-parsers`, `rumil-interop` |
| [eru-http](eru-http/README.md) | `eru-http/` | HTTP/1.1 and HTTP/2 client and server built on Eru, with typed requests, responses, headers, URIs, and bodies, plus TLS, WebSocket, and ACME modules. | `eru-http-core`, `eru-http-client`, `eru-http-server`, `eru-http-acme` |
| [Vairë](vaire/README.md) | `vaire/` | Type-safe columnar datasets that run on an in-memory columnar engine or Apache Spark. | `vaire-core`, `vaire-spark` |
| [Melian](melian/README.md) | `melian/` | Web framework with compile-time routing, request extraction, validation, response encoding, and OpenAPI 3.1 generation. | `melian-core`, `melian-router`, `melian-openapi`, `melian-server`, `melian-test` |

Eru provides the effect foundation used by eru-http. Vairë builds on Sarati and Rumil parsers. Melian combines Eru, eru-http, Sarati, Rumil, and Valar.

Benchmarks, examples, documentation modules, integration tests, and documentation tools live in the monorepo and are built without being published.

## Releases

Published artifacts use group `org.ardaproject` and version `1.1.0-alpha.2` and resolve from Maven Central. For example:

```scala
libraryDependencies += "org.ardaproject" %% "eru-core" % "1.1.0-alpha.2"
```

The release workflow in `.github/workflows/release.yml` runs on `v*` tags. It verifies that the tag version matches `ThisBuild / version`, runs the full CI gates, and publishes the library artifacts from the protected `maven-release` environment. The first release, `v1.1.0-alpha.2`, was published on 2026-12-28.

## Toolchain and build

- sbt 2.1.4
- Scala 3.9.0
- JDK 25.0.5.1 or newer

The build uses `org.ardaproject:arda-sbt:0.1.8` for toolchain checks and generated scalafmt and scalafix configuration:

```scala
addSbtPlugin("org.ardaproject" % "arda-sbt" % "0.1.8")
```

Run the version check and compile with:

```sh
sbt -batch "ardaCheckVersions; compile"
```

Run `sbt -batch ardaConfigs` to write the generated configuration under `target/arda/`.

## Build and test commands

### Eru

```sh
sbt -batch "ardaCheckVersions; compile"
sbt -batch "ardaCheckVersions; scalafixAll --check; scalafmtCheckAll; scalafmtSbtCheck"
sbt -batch "eruCore/Test/test; eruTestkit/Test/test"
sbt -batch "eruIntegrationTest/Test/test"
sbt -batch "eruExamples/compile"
sbt -batch "eruDocs/mdoc"
```

### Sarati

```sh
sbt -batch "sarati/Test/test"
sbt -batch "saratiBenchmarks/Compile/compile; saratiBenchmarks/Jmh/compile; saratiBenchmarks/assembly"
```

### Valar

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

### Rumil

```sh
sbt -batch "rumilCore/Test/testFull; rumilParsers/Test/testFull; rumilInterop/Test/testFull"
sbt -batch "rumilBenchmarks/Compile/compile; rumilBenchmarks/Jmh/compile; rumilBenchmarks/assembly"
```

### eru-http

```sh
sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull; eruHttpAcme/Test/testFull; eruHttpExamples/Test/testFull"
HOSTILE=true sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull"
sbt -batch "eruHttpExamples/compile"
sbt -batch "eruHttpDocs/mdoc; eruHttpDocs/docsCopyRoot"
```

### Vairë

```sh
sbt -batch vaireTestAll
sbt -batch "vaireDocCoverage; vaireReferenceCheck; vaireClaimLedger"
sbt -batch vaireTestSlow
sbt -batch vaireSpark/assembly
```

### Melian

```sh
sbt -batch melianTestAll
sbt -batch melianDocCoverage
sbt -batch "melianRouter/Test/runMain org.ardaproject.melian.router.RouterBenchmark"
```

## License

`arda-scala` is licensed under LGPL-3.0-or-later. See [LICENSE](LICENSE).
