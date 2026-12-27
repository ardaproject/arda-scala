# arda-scala

`arda-scala` is the monorepo for Arda Project Scala libraries. It uses `org.ardaproject:arda-sbt:0.1.5` for toolchain checks and generated scalafmt and scalafix configuration.

## Status

This increment contains the root build, CI check, and migration documentation. Library sources and module builds are outside this increment.

## Toolchain and build

- sbt 2.1.2
- Scala 3.9.0
- JDK 25.0.5.1 or newer

The sbt plugin declaration is:

```scala
addSbtPlugin("org.ardaproject" % "arda-sbt" % "0.1.5")
```

Run the version check and compile with:

```sh
sbt -batch "ardaCheckVersions; compile"
```

Run `sbt -batch ardaConfigs` to write the generated configuration under `target/arda/`.

## Planned libraries

| Library | Import stage |
| --- | --- |
| `eru` | 1 |
| `sarati` | 1 |
| `valar` | 1 |
| `rumil` | 2 |
| `eru-http` | 2 |
| `vaire` | 3 |
| `melian` | 3 |

Import order: `eru`, `sarati`, `valar`; then `rumil`, `eru-http`; then `vaire`, `melian`.

See [the migration guide](docs/MIGRATION.md) for source repositories, coordinate changes, and per-library checks.

## License

`arda-scala` is licensed under LGPL-3.0-or-later. See [LICENSE](LICENSE).
