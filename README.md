# arda-scala

`arda-scala` is the monorepo for Arda Project Scala libraries. It uses `org.ardaproject:arda-sbt:0.1.8` for toolchain checks and generated scalafmt and scalafix configuration.

## Status

`eru`, `sarati`, and `valar` are imported under `eru/`, `sarati/`, and `valar/`. Eru's published modules are `eru-core`, `eru-runtime`, and `eru-testkit`; Sarati's published module is `sarati`. Valar's published modules are `valar-core`, `valar-munit`, and `valar-translator`; Valar benchmarks are included without publishing. Integration tests, documentation, benchmarks, and examples are included in the build without publishing.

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

## Imported library

| Library | Location | Modules |
| --- | --- | --- |
| `eru` | `eru/` | `eru-core`, `eru-runtime`, `eru-testkit` |
| `sarati` | `sarati/` | `sarati` |
| `valar` | `valar/` | `valar-core`, `valar-munit`, `valar-translator` |

## Planned libraries

| Library | Import stage |
| --- | --- |
| `rumil` | 1 |
| `eru-http` | 1 |
| `vaire` | 2 |
| `melian` | 2 |

Remaining import order: `rumil`, `eru-http`; then `vaire`, `melian`.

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

See [the migration guide](docs/MIGRATION.md) for source repositories, coordinate changes, and per-library checks.

## License

`arda-scala` is licensed under LGPL-3.0-or-later. See [LICENSE](LICENSE).
