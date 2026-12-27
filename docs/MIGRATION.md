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

These repositories are frozen. The import order is:

```text
eru, sarati, valar → rumil, eru-http → vaire, melian
```

This increment records the plan and does not copy library sources.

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
- Use `org.ardaproject:arda-sbt:0.1.5`, resolved from Maven Central.
- Map old settings and override files as applicable:
  - `ghoulaScalacOptionsExtra` → `ardaScalacOptionsExtra`
  - `ghoulaScalafixStrict` → `ardaScalafixStrict`
  - `project/ghoula.scalafix.conf` → `project/arda.scalafix.conf`
  - `project/ghoula.scalafmt.conf` → `project/arda.scalafmt.conf`
- Keep `ardaScalacOptionsExtra` at library module scope when modules are imported. The root scaffold does not set it globally.
- Use `ardaCheckVersions` for toolchain checks and `ardaConfigs` for generated files under `target/arda/`.
- Keep root `.scalafmt.conf` and `.scalafix.conf` absent because the plugin guard rejects them. Put overrides in `project/arda.*` files.

## Per-library checklist

For each library, in the import order above:

1. Rename packages, imports, configuration strings, reflection strings, and documentation to `org.ardaproject.*`, including `org.ardaproject.sbt.*` where relevant.
2. Update dependency coordinates to `org.ardaproject`, keep artifact names stable, and use version `1.1.0-alpha.2`.
3. Change the `valar` license from MIT to LGPL-3.0-or-later.
4. Run tests, formatting checks, refactoring checks, and the version check:

   ```sh
   sbt -batch test
   sbt -batch scalafmtCheckAll
   sbt -batch "scalafixAll --check"
   sbt -batch ardaCheckVersions
   ```

5. Archive the old repository after the import and checks pass.

## Repository format

Use SHA-1 repository format because sbt-scalafix/JGit cannot read SHA-256 object IDs. Revisit this policy when JGit supports SHA-256.
