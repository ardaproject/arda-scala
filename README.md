# arda-scala

`arda-scala` is the monorepo for Arda Project Scala libraries. It uses `org.ardaproject:arda-sbt:0.1.7` for toolchain checks and generated scalafmt and scalafix configuration.

## Status

`eru` is imported under `eru/`. Its published modules are `eru-core`, `eru-runtime`, and `eru-testkit`. Integration tests, documentation, and examples are included in the build without publishing.

## Toolchain and build

- sbt 2.1.4
- Scala 3.9.0
- JDK 25.0.5.1 or newer

The sbt plugin declaration is:

```scala
addSbtPlugin("org.ardaproject" % "arda-sbt" % "0.1.7")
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

## Planned libraries

| Library | Import stage |
| --- | --- |
| `sarati` | 1 |
| `valar` | 1 |
| `rumil` | 2 |
| `eru-http` | 2 |
| `vaire` | 3 |
| `melian` | 3 |

Remaining import order: `sarati`, `valar`; then `rumil`, `eru-http`; then `vaire`, `melian`.

## Eru build and test commands

```sh
sbt -batch "ardaCheckVersions; compile"
sbt -batch "ardaCheckVersions; scalafixAll --check; scalafmtCheckAll; scalafmtSbtCheck"
sbt -batch "eruCore/Test/test; eruTestkit/Test/test"
sbt -batch "eruIntegrationTest/Test/test"
sbt -batch "eruExamples/compile"
sbt -batch "eruDocs/mdoc"
```

See [the migration guide](docs/MIGRATION.md) for source repositories, coordinate changes, and per-library checks.

## License

`arda-scala` is licensed under LGPL-3.0-or-later. See [LICENSE](LICENSE).
