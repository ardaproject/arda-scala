# Contributing

eru-http is developed by Hakim Jonas Ghoula and licensed under the [GNU Lesser General Public License v3.0 or later](https://www.gnu.org/licenses/lgpl-3.0.html).

## Build

eru-http is built from the `arda-scala` monorepo. Run the commands from the monorepo root;
they use sbt 2.1.4, Scala @SCALA_VERSION@, and JDK 25.

- `sbt -batch "ardaCheckVersions; scalafixAll --check; scalafmtCheckAll; scalafmtSbtCheck"` — toolchain, scalafix, and scalafmt checks
- `sbt -batch scalafmtAll` — apply formatting
- `sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull; eruHttpAcme/Test/testFull; eruHttpExamples/Test/testFull"` — run every test suite (sbt 2 caches test runs; `testFull` forces them)
- `sbt -batch "eruHttpDocs/mdoc; eruHttpDocs/docsCopyRoot"` — compile and run the documentation samples in `eru-http/docs-src/` with mdoc, then copy the generated files to `eru-http/`

## Documentation

`sbt -batch "eruHttpDocs/mdoc; eruHttpDocs/docsCopyRoot"` compiles the samples in
`eru-http/docs-src/` and copies the generated files to `eru-http/`. The version in the generated
dependency snippets comes from the monorepo `version` setting. Regenerating also rewrites the REPL
identity hashes and the ephemeral port in `README.md` and `QUICKSTART.md`; those hunks are noise.
Run the mdoc and copy commands before committing.

## Workflow

1. Branch from `main`.
2. Write the change with tests. Public API additions need a caller and a test.
3. Run the format and lint check, the eru-http test suites, and the documentation commands above
   before pushing.
4. CI runs the same checks on every push and pull request.

## Hostile test suite

The hostile specs send deliberately malformed traffic at the server. They are opt-in:

```
HOSTILE=true sbt -batch "eruHttpCore/Test/testFull; eruHttpClient/Test/testFull; eruHttpServer/Test/testFull"
```

See [HOSTILE_TESTING.md](HOSTILE_TESTING.md) for what the suite covers.

## Security review cadence

A weekly pass covers four checks:

1. Oracle Java SE advisories published in the window.
2. Dependabot alerts and OSV for the four dependencies.
3. OpenJDK and SunJSSE advisories published in the window.
4. The assumption table in `SECURITY.md` — any published result that breaks a row.

Record the pass in an issue from the security review template and link the charter when a check
raises work. A monthly deeper pass revisits the full assumption table and the hostile coverage
against it.

Review out of cycle when:

- an Oracle Critical Patch Update date falls;
- a SunJSSE advisory is published;
- a published result breaks a row in the assumption table;
- a CI run is red.

## Repository layout

- `eru-http-core` — the validated HTTP model, parser, writer, codecs
- `eru-http-client` — the client and connection pool
- `eru-http-server` — the server and middleware
- `eru-http-acme` — ACME certificate provisioning
- `examples` — compliance test servers (h2spec, Autobahn) and integration tests
- `docs-src` — the mdoc sources for the root documentation

## Releasing

The monorepo has no release workflow yet. Version numbers follow early-semver. Before tagging a
release, update the default `userAgent` in
`eru-http/eru-http-client/src/main/scala/org/ardaproject/eru/http/client/HttpClientConfig.scala` and
the assertion in `HttpClientConfigSpec` to `eru-http/<version>` so the default header matches the
released artifact; the build does not generate a runtime version constant.
