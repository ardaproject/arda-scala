import _root_.mdoc.MdocPlugin

ThisBuild / organization := "org.ardaproject"
ThisBuild / organizationName := "Arda Project"
ThisBuild / scalaVersion := "3.9.0"
ThisBuild / version := "1.1.0-alpha.2"
ThisBuild / versionScheme := Some("early-semver")
ThisBuild / licenses := Seq(
  "LGPL-3.0-or-later" -> uri("https://www.gnu.org/licenses/lgpl-3.0.txt")
)
ThisBuild / homepage := Some(uri("https://ardaproject.org"))
ThisBuild / description := "Monorepo for Arda Project Scala libraries."
ThisBuild / developers := List(
  Developer(
    "hakimjonas",
    "Hakim Jonas Ghoula",
    "hakim@ghoula.net",
    uri("https://github.com/hakimjonas")
  )
)
ThisBuild / scmInfo := Some(
  ScmInfo(
    uri("https://github.com/ardaproject/arda-scala"),
    "scm:git@github.com:ardaproject/arda-scala.git"
  )
)

ThisBuild / publishTo := {
  val centralSnapshots = "https://central.sonatype.com/repository/maven-snapshots/"
  if (isSnapshot.value) Some("central-snapshots" at centralSnapshots)
  else localStaging.value
}
ThisBuild / publishMavenStyle := true
ThisBuild / pomIncludeRepository := { _ => false }
/* sbt-pgp passes --passphrase and --pinentry-mode only when this is set; absent from
 * non-publish jobs. */
ThisBuild / pgpPassphrase := sys.env.get("PGP_PASSPHRASE").map(_.toCharArray)
ThisBuild / Test / publishArtifact := false
ThisBuild / javaOptions ++= Seq("-XX:+UseZGC")

/* Scala 3 inline macros in the Eru tests require pipelining to be disabled. */
ThisBuild / usePipelining := false

lazy val testScalacOptions = Seq(
  "-Wunused:imports",
  // Validate quotes/splices at expansion time in the Eru macro test suites.
  "-Xcheck-macros"
)

lazy val commonSettings = Seq(
  ardaScalacOptionsExtra := Seq("-Wrecurse-with-default"),
  Test / scalacOptions ++= testScalacOptions
)

lazy val valarCommonSettings = Seq(
  ardaScalacOptionsExtra := Seq("-unchecked"),
  scalafixConfig := Some((ThisBuild / baseDirectory).value / "target" / "arda" / ".scalafix-strict.conf"),
  excludeDependencies += ExclusionRule("org.scala-lang", "scala-reflect"),
  coverageMinimumStmtTotal := 72,
  coverageMinimumBranchTotal := 76,
  coverageFailOnMinimum := true,
  coverageHighlighting := true
)

/* mdoc compiles documentation snippets with the project's Compile scalacOptions.
 * sbt 2 makes Compile / scalacOptions a task, so mdocExtraArguments (a setting)
 * cannot read it. Repeat the arda base options plus the project's extra options
 * without semanticdb, so mdoc does not write a literal ${OUT}/ target directory
 * while the library main compile keeps semanticdb for scalafix. */
lazy val valarMdocSettings = Seq(
  mdocExtraArguments := Seq(
    "--scalac-options",
    "\"" + (Seq("-deprecation", "-feature", "-Werror", "-Wunused:all", "-no-indent") ++
      ardaScalacOptionsExtra.value).mkString(" ") + "\""
  )
)

lazy val rumilCommonSettings = Seq(
  ardaScalacOptionsExtra := Seq(
    "-unchecked",
    "-Yexplicit-nulls",
    "-language:strictEquality",
    "-Wsafe-init",
    "-Wvalue-discard",
    "-Wconf:id=E198:s",
    "-explain",
    "-new-syntax",
    "-source:future"
  ),
  Test / fork := true
)

lazy val vaireCommonSettings = Seq(
  ardaScalacOptionsExtra := Seq(
    "-Wrecurse-with-default",
    "-language:strictEquality",
    "-Yexplicit-nulls"
  ),
  scalafixConfig := Some(
    (ThisBuild / baseDirectory).value / "target" / "arda" / ".scalafix-strict.conf"
  ),
  Test / scalacOptions += "-Xcheck-macros"
)

lazy val melianCommonSettings = Seq(
  ardaScalacOptionsExtra := Seq(
    "-unchecked",
    "-Yexplicit-nulls",
    "-language:strictEquality",
    "-Wsafe-init",
    "-Wvalue-discard",
    "-Wrecurse-with-default"
  ),
  scalafixConfig := Some(
    (ThisBuild / baseDirectory).value / "target" / "arda" / ".scalafix-strict.conf"
  ),
  Test / scalacOptions += "-Xcheck-macros"
)

lazy val melianModuleSettings = Seq(
  libraryDependencies += Dependencies.munit % Test,
  Test / fork := true,
  /* sbt 2 forks test JVMs with a clean environment, so HOSTILE=true on the command line never
   * reaches HostileTestBase. Forward both opt-in spellings (env var and system property).
   */
  Test / envVars :=
    Option(System.getenv("HOSTILE")).map(v => Map("HOSTILE" -> v)).getOrElse(Map.empty),
  Test / javaOptions ++=
    Option(System.getProperty("hostile")).map(v => s"-Dhostile=$v").toList
)

lazy val eruDescription =
  "Eru: a pragmatic and ergonomic effect system for Scala 3 on Java virtual threads."

lazy val root = (project in file("."))
  .aggregate(
    eruCore,
    eruRuntime,
    eruTestkit,
    eruIntegrationTest,
    eruDocs,
    eruExamples,
    sarati,
    valarCore,
    valarMunit,
    valarTranslator,
    valarBenchmarks,
    rumilCore,
    rumilParsers,
    rumilInterop,
    rumilBenchmarks,
    eruHttpCore,
    eruHttpClient,
    eruHttpServer,
    eruHttpAcme,
    eruHttpExamples,
    eruHttpDocs,
    vaireCore,
    vaireSpark,
    vaireDocTool,
    melianCore,
    melianRouter,
    melianOpenapi,
    melianServer,
    melianTest,
    melianDocTool
  )
  .settings(commonSettings)
  .settings(
    name := "arda-scala-root",
    publish / skip := true,
    addCommandAlias(
      "prepare",
      "scalafmtAll; scalafmtSbt; scalafixAll; Test/compile"
    ),
    addCommandAlias(
      "check",
      "ardaCheckVersions; scalafixAll --check; scalafmtCheckAll; scalafmtSbtCheck"
    ),
    addCommandAlias("testIntegration", "eruIntegrationTest/Test/test"),
    addCommandAlias("testAll", "eruCore/Test/test; eruTestkit/Test/test"),
    addCommandAlias("docs", "eruDocs/mdoc"),
    addCommandAlias("docsWatch", "eruDocs/mdoc --watch"),
    addCommandAlias("checkExamples", "eruExamples/compile"),
    addCommandAlias(
      "vaireTestAll",
      "vaireCore/Test/testFull; vaireSpark/Test/testFull; vaireDocTool/Test/testFull"
    ),
    addCommandAlias("vaireTestSlow", "vaireSpark/Test/testOnly * -- -n org.ardaproject.vaire.Slow"),
    addCommandAlias(
      "vaireDocCoverage",
      "vaireDocTool/runMain org.ardaproject.vaire.doctool.DocCoverageMain check doc-coverage.json vaire-core/src/main/scala vaire-spark/src/main/scala"
    ),
    addCommandAlias(
      "vaireDocCoverageSnapshot",
      "vaireDocTool/runMain org.ardaproject.vaire.doctool.DocCoverageMain snapshot doc-coverage.json vaire-core/src/main/scala vaire-spark/src/main/scala"
    ),
    addCommandAlias(
      "vaireReferenceCheck",
      "vaireDocTool/runMain org.ardaproject.vaire.doctool.ReferenceCheckMain"
    ),
    addCommandAlias(
      "vaireClaimLedger",
      "vaireDocTool/runMain org.ardaproject.vaire.doctool.ClaimLedgerMain"
    ),
    addCommandAlias(
      "melianTestAll",
      "melianCore/Test/testFull; melianRouter/Test/testFull; melianOpenapi/Test/testFull; melianServer/Test/testFull; melianTest/Test/testFull; melianDocTool/Test/testFull"
    ),
    addCommandAlias(
      "melianDocCoverage",
      "melianDocTool/runMain org.ardaproject.melian.doctool.DocCoverageMain check doc-coverage.json melian-core/src/main/scala melian-router/src/main/scala melian-openapi/src/main/scala melian-server/src/main/scala melian-test/src/main/scala"
    ),
    addCommandAlias(
      "melianDocCoverageSnapshot",
      "melianDocTool/runMain org.ardaproject.melian.doctool.DocCoverageMain snapshot doc-coverage.json melian-core/src/main/scala melian-router/src/main/scala melian-openapi/src/main/scala melian-server/src/main/scala melian-test/src/main/scala"
    )
  )

lazy val eruCore = (project in file("eru/eru-core"))
  .settings(commonSettings)
  .settings(
    name := "eru-core",
    description := eruDescription,
    libraryDependencies ++= Seq(
      Dependencies.munit % Test,
      Dependencies.munitScalacheck % Test
    ),
    testFrameworks += new TestFramework("munit.Framework")
  )

lazy val eruRuntime = (project in file("eru/eru-runtime"))
  .settings(commonSettings)
  .settings(
    name := "eru-runtime",
    description := eruDescription
  )
  .dependsOn(eruCore)

lazy val eruTestkit = (project in file("eru/eru-testkit"))
  .settings(commonSettings)
  .settings(
    name := "eru-testkit",
    description := eruDescription,
    /* munit is a compile dependency because EruTestSuite ships in this artifact. */
    libraryDependencies ++= Seq(
      Dependencies.munit,
      Dependencies.munitScalacheck % Test
    ),
    testFrameworks += new TestFramework("munit.Framework"),
    Test / parallelExecution := false,
    Test / testOptions += Tests.Argument(TestFrameworks.MUnit, "-b"),
    Test / testForkedParallel := false,
    Test / fork := true,
    Test / javaOptions ++= Seq(
      "-Xss8m",
      "-Xms2G",
      "-Xmx2G",
      "-Djava.util.concurrent.ForkJoinPool.common.parallelism=4"
    )
  )
  .dependsOn(eruRuntime)

lazy val eruIntegrationTest = (project in file("eru/eru-integration-test"))
  .dependsOn(
    eruCore % "compile->compile;test->test",
    eruRuntime % "compile->compile;test->test",
    eruTestkit % "test->compile"
  )
  .settings(commonSettings)
  .settings(
    name := "eru-integration-test",
    publish / skip := true,
    libraryDependencies ++= Seq(
      Dependencies.munit % Test
    ),
    Test / testOptions += Tests.Argument(TestFrameworks.MUnit, "-b")
  )

lazy val eruDocs = project
  .in(file("eru/eru-docs"))
  .enablePlugins(MdocPlugin)
  .dependsOn(eruCore, eruRuntime)
  .settings(
    name := "eru-docs",
    publish / skip := true,
    /* The watch browser preview is unused; exclude its Undertow dependency. */
    excludeDependencies += ExclusionRule("io.undertow", "*"),
    // The book uses indentation-based Scala 3 and stub parameters.
    Compile / scalacOptions -= "-no-indent",
    Compile / scalacOptions -= "-Wunused:all",
    Compile / semanticdbEnabled := false,
    mdocIn := (ThisBuild / baseDirectory).value / "eru" / "docs-src",
    mdocOut := (ThisBuild / baseDirectory).value / "eru",
    mdocVariables := Map(
      "VERSION" -> version.value,
      "SCALA_VERSION" -> scalaVersion.value
    )
  )

lazy val eruExamples = (project in file("eru/examples"))
  .dependsOn(eruCore, eruRuntime)
  .settings(
    name := "eru-examples",
    publish / skip := true,
    /* Teaching examples enforce correctness but not unused-symbol lints. */
    Compile / scalacOptions := Seq(
      "-encoding",
      "UTF-8",
      "-feature",
      "-deprecation",
      "-Werror",
      "-no-indent"
    ),
    scalafix / skip := true
  )

lazy val sarati = (project in file("sarati"))
  .settings(
    name := "sarati",
    description := "Binary codec library and structural AST layer for Scala 3, with an XPath 1.0 evaluator.",
    ardaScalacOptionsExtra := Seq(
      "-unchecked",
      "-Wrecurse-with-default",
      "-language:strictEquality",
      "-Yexplicit-nulls",
      "-Wsafe-init"
    ),
    libraryDependencies ++= Seq(
      Dependencies.munit % Test,
      Dependencies.munitScalacheck % Test
    ),
    testFrameworks += new TestFramework("munit.Framework"),
    Test / fork := true,
    Test / javaOptions ++= Seq("-Xss1m"),
    coverageMinimumStmtTotal := 68.0,
    coverageMinimumBranchTotal := 60.0,
    coverageFailOnMinimum := true,
    coverageExcludedFiles := ".*internal/SaratiDerivation\\.scala;.*codec/Decoder\\.scala;.*codec/Encoder\\.scala"
  )

lazy val saratiBenchmarks = (project in file("sarati/benchmarks"))
  .enablePlugins(JmhPlugin)
  .settings(
    name := "sarati-benchmarks",
    publish / skip := true,
    Jmh / sourceDirectory := (Compile / sourceDirectory).value,
    assembly / mainClass := Some("org.openjdk.jmh.Main"),
    assembly / assemblyJarName := "sarati-bench.jar",
    assembly / assemblyMergeStrategy := {
      case PathList("META-INF", "MANIFEST.MF") => MergeStrategy.discard
      case PathList("META-INF", "versions", _*) => MergeStrategy.first
      case PathList("META-INF", _*) => MergeStrategy.first
      case "module-info.class" => MergeStrategy.discard
      case x if x.endsWith(".class") => MergeStrategy.first
      case _ => MergeStrategy.first
    }
  )
  .dependsOn(sarati)

lazy val valarCore = (project in file("valar/valar-core"))
  .settings(valarCommonSettings)
  .settings(valarMdocSettings)
  .enablePlugins(MdocPlugin)
  .settings(
    name := "valar-core",
    description := "Validation library for Scala 3 with derived validators and structured errors.",
    libraryDependencies ++= Seq(
      "io.github.cquiroz" %% "scala-java-time" % "2.11.0",
      "io.github.cquiroz" %% "scala-java-time-tzdb" % "2.11.0",
      Dependencies.munit % Test
    ),
    mdocIn := (ThisBuild / baseDirectory).value / "valar" / "docs-src",
    mdocOut := (ThisBuild / baseDirectory).value / "valar"
  )

lazy val valarMunit = (project in file("valar/valar-munit"))
  .dependsOn(valarCore)
  .settings(valarCommonSettings)
  .settings(valarMdocSettings)
  .enablePlugins(MdocPlugin)
  .settings(
    name := "valar-munit",
    description := "Validation library for Scala 3 with derived validators and structured errors.",
    libraryDependencies += Dependencies.munit,
    mdocIn := (ThisBuild / baseDirectory).value / "valar" / "valar-munit" / "docs",
    mdocOut := (ThisBuild / baseDirectory).value / "valar" / "valar-munit"
  )

lazy val valarTranslator = (project in file("valar/valar-translator"))
  .dependsOn(valarCore, valarMunit % Test)
  .settings(valarCommonSettings)
  .settings(valarMdocSettings)
  .enablePlugins(MdocPlugin)
  .settings(
    name := "valar-translator",
    description := "Validation library for Scala 3 with derived validators and structured errors.",
    libraryDependencies += Dependencies.munit % Test,
    mdocIn := (ThisBuild / baseDirectory).value / "valar" / "valar-translator" / "docs",
    mdocOut := (ThisBuild / baseDirectory).value / "valar" / "valar-translator"
  )

lazy val valarBenchmarks = (project in file("valar/valar-benchmarks"))
  .dependsOn(valarCore)
  .enablePlugins(JmhPlugin)
  .settings(valarCommonSettings)
  .settings(
    name := "valar-benchmarks",
    publish / skip := true,
    libraryDependencies ++= Seq(
      "org.openjdk.jmh" % "jmh-core" % "1.37",
      "org.openjdk.jmh" % "jmh-generator-annprocess" % "1.37"
    )
  )

lazy val rumilCore = (project in file("rumil/core"))
  .settings(rumilCommonSettings)
  .settings(
    name := "rumil-core",
    libraryDependencies ++= Seq(
      "org.scalacheck" %% "scalacheck" % "1.20.0" % Test,
      Dependencies.munit % Test,
      "org.typelevel" %% "cats-parse" % "1.1.0" % Test,
      "dev.zio" %% "zio-parser" % "0.1.13" % Test
    ),
    Test / javaOptions ++= Seq("-Xss1m"),
    Test / testOptions ++= Seq(Tests.Filter { name =>
      if (sys.env.contains("CI"))
        !name.contains("Benchmark") && !name.contains("Comparison")
      else
        true
    })
  )

lazy val rumilParsers = (project in file("rumil/parsers"))
  .dependsOn(rumilCore % "compile->compile;test->test", sarati)
  .settings(rumilCommonSettings)
  .settings(
    name := "rumil-parsers",
    Test / javaOptions ++= Seq("-Xss1m"),
    libraryDependencies ++= Seq(
      "org.scalacheck" %% "scalacheck" % "1.20.0" % Test,
      Dependencies.munit % Test
    )
  )

lazy val rumilInterop = (project in file("rumil/interop"))
  .dependsOn(
    rumilCore % "compile->compile;test->test",
    rumilParsers % "compile->compile;test->test",
    sarati
  )
  .settings(rumilCommonSettings)
  .settings(
    name := "rumil-interop",
    libraryDependencies += Dependencies.munit % Test,
    Test / scalacOptions ++= Seq("-Wconf:cat=deprecation:s")
  )

lazy val rumilBenchmarks = (project in file("rumil/benchmarks"))
  .dependsOn(rumilCore, rumilParsers, rumilInterop)
  .enablePlugins(JmhPlugin)
  .settings(
    name := "rumil-benchmarks",
    publish / skip := true,
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-parse" % "1.1.0",
      "dev.zio" %% "zio-parser" % "0.1.13",
      "org.scala-lang.modules" %% "scala-parser-combinators" % "2.5.0"
    ),
    scalacOptions ++= Seq(
      "-deprecation",
      "-feature",
      "-unchecked",
      "-Yexplicit-nulls",
      "-language:strictEquality",
      "-Wunused:all",
      "-no-indent",
      "-new-syntax",
      "-source:future"
    ),
    Jmh / sourceDirectory := (Compile / sourceDirectory).value,
    // JMH generates Java subclasses of the benchmark classes under src_managed;
    // Scala 3 requires this language feature for those extensions.
    Jmh / scalacOptions += "-language:adhocExtensions",
    // NOTE: do NOT alias Jmh/classDirectory to Compile's and do NOT add it to products:
    // sbt 2 materializes the Compile class directory wholesale (snapshot restore), which
    // silently wipes foreign files (jmh_generated classes, BenchmarkList) at assembly time,
    // and adding the Jmh dir to products duplicates the benchmark classes inside packageBin.
    // The Jmh config therefore compiles to its OWN directory; the CI smoke step overlays
    // those outputs onto the assembled fat jar with `jar --update`.
    assembly / mainClass := Some("org.openjdk.jmh.Main"),
    assembly / assemblyJarName := "rumil-bench.jar",
    assembly / assemblyMergeStrategy := {
      case PathList("META-INF", "MANIFEST.MF") => MergeStrategy.discard
      case PathList("META-INF", "versions", _*) => MergeStrategy.first
      case PathList("META-INF", _*) => MergeStrategy.first
      case "module-info.class" => MergeStrategy.discard
      case x if x.endsWith(".class") => MergeStrategy.first
      case _ => MergeStrategy.first
    }
  )

lazy val eruHttpJvmOptions = {
  val heapSize = sys.env.getOrElse("HEAP_SIZE", sys.props.getOrElse("heap.size", "2g"))
  Seq(
    "-server",
    s"-Xms$heapSize",
    s"-Xmx$heapSize",
    "-XX:MaxDirectMemorySize=4g"
  )
}

lazy val eruHttpCommonSettings = Seq(
  ardaScalacOptionsExtra := Seq(
    "-encoding",
    "UTF-8",
    "-Wvalue-discard",
    "-Wrecurse-with-default",
    "-Yexplicit-nulls",
    "-new-syntax",
    "-source:future",
    "-release:25"
  ),
  Test / scalacOptions ++= Seq("-Wunused:imports"),
  libraryDependencies += Dependencies.munit % Test,
  testFrameworks += new TestFramework("munit.Framework"),
  Test / testOptions += Tests.Argument(TestFrameworks.MUnit, "+l"),
  Test / parallelExecution := false,
  Test / fork := true,
  run / javaOptions ++= eruHttpJvmOptions,
  Test / javaOptions ++= eruHttpJvmOptions,
  /* sbt 2 forks test JVMs with a clean environment, so HOSTILE=true on the command line never
   * reaches HostileTestBase. Forward both opt-in spellings (env var and system property).
   */
  Test / envVars :=
    Option(System.getenv("HOSTILE")).map(v => Map("HOSTILE" -> v)).getOrElse(Map.empty),
  Test / javaOptions ++=
    Option(System.getProperty("hostile")).map(v => s"-Dhostile=$v").toList
)

lazy val eruHttpCore = (project in file("eru-http/eru-http-core/jvm"))
  .settings(eruHttpCommonSettings)
  .settings(
    name := "eru-http-core",
    description := "Core HTTP types and standards for Eru-based applications",
    Compile / unmanagedSourceDirectories +=
      baseDirectory.value / ".." / "shared" / "src" / "main" / "scala",
    Test / unmanagedSourceDirectories +=
      baseDirectory.value / ".." / "shared" / "src" / "test" / "scala",
    libraryDependencies ++= Seq(
      "com.aayushatharva.brotli4j" % "brotli4j" % "1.24.0"
    )
  )
  .dependsOn(eruCore, eruRuntime)

lazy val eruHttpClient = (project in file("eru-http/eru-http-client"))
  .settings(eruHttpCommonSettings)
  .settings(
    name := "eru-http-client",
    description := "Standards-compliant HTTP client built on Eru"
  )
  .dependsOn(eruHttpCore % "compile->compile;test->test", eruHttpServer % "test->compile")

lazy val eruHttpServer = (project in file("eru-http/eru-http-server"))
  .settings(eruHttpCommonSettings)
  .settings(
    name := "eru-http-server",
    description := "Standards-compliant HTTP server built on Eru",
    libraryDependencies ++= Seq(
      "com.github.ben-manes.caffeine" % "caffeine" % "3.3.1"
    )
  )
  .dependsOn(eruHttpCore % "compile->compile;test->test")

lazy val eruHttpAcme = (project in file("eru-http/eru-http-acme"))
  .settings(eruHttpCommonSettings)
  .settings(
    name := "eru-http-acme",
    description := "ACME (RFC 8555) certificate provisioning producing TlsConfig for Eru servers"
  )
  .dependsOn(eruHttpCore % "compile->compile;test->test", eruHttpServer, eruHttpClient)

lazy val eruHttpExamples = (project in file("eru-http/examples"))
  .settings(eruHttpCommonSettings)
  .settings(
    name := "eru-http-examples",
    description := "Examples for eru-http",
    publish / skip := true
  )
  .dependsOn(eruHttpCore % "compile->compile;test->test", eruHttpClient, eruHttpServer)

/* Copy the generated documentation from mdocOut to eru-http/. Kept separate from
 * eruHttpDocs/mdoc so the copy runs after the mdoc process has finished writing.
 */
lazy val docsCopyRoot = taskKey[Unit]("Copy generated docs from mdocOut to eru-http/.")

lazy val eruHttpDocs = project
  .in(file("eru-http/eru-http-docs"))
  .enablePlugins(MdocPlugin)
  .dependsOn(eruHttpCore, eruHttpClient, eruHttpServer)
  .settings(
    name := "eru-http-docs",
    publish / skip := true,
    Compile / semanticdbEnabled := false,
    /* Run mdoc server-side so a chained copy does not read stale files. */
    Compile / runMain / clientSide := false,
    /* mdoc depends on Undertow for its unused --watch browser preview. */
    excludeDependencies += ExclusionRule("io.undertow", "*"),
    mdocIn := (ThisBuild / baseDirectory).value / "eru-http" / "docs-src",
    mdocOut := (ThisBuild / baseDirectory).value / "eru-http" / "eru-http-docs" / "target" / "mdoc",
    mdocVariables := Map(
      "VERSION" -> version.value.takeWhile(_ != '+'),
      "SCALA_VERSION" -> scalaVersion.value
    ),
    docsCopyRoot := Def.uncached {
      val baseDir = (ThisBuild / baseDirectory).value / "eru-http"
      val mdocOutputDir = mdocOut.value
      val rootFiles = Seq(
        "README.md",
        "QUICKSTART.md",
        "MANIFESTO.md",
        "API.md",
        "CONTRIBUTING.md",
        "SECURITY.md",
        "HOSTILE_TESTING.md",
        "CHANGELOG.md"
      )
      rootFiles.foreach { fileName =>
        val source = mdocOutputDir / fileName
        val target = baseDir / fileName
        if (!source.exists()) {
          sys.error(s"Missing generated documentation: $source. Run eruHttpDocs/mdoc before eruHttpDocs/docsCopyRoot.")
        }
        IO.copyFile(source, target)
        streams.value.log.info(s"Copied $fileName to eru-http/")
      }
    }
  )

lazy val vaireCore = (project in file("vaire/vaire-core"))
  .settings(vaireCommonSettings)
  .settings(
    name := "vaire-core",
    libraryDependencies ++= Seq(
      "org.scalatest" %% "scalatest" % "3.2.20" % Test,
      "org.scalacheck" %% "scalacheck" % "1.20.0" % Test
    )
  )
  .dependsOn(rumilParsers, sarati)

lazy val vaireSpark = (project in file("vaire/vaire-spark"))
  .settings(vaireCommonSettings)
  .settings(
    name := "vaire-spark",
    ardaScalacOptionsExtra := Seq("-Wrecurse-with-default", "-Yexplicit-nulls"),
    Test / scalacOptions ~= (_.map {
      case "-Wunused:all" => "-Wunused:imports"
      case other => other
    }),
    javacOptions := Seq("--release", "21"),
    libraryDependencies ++= Seq(
      ("org.apache.spark" %% "spark-sql" % "4.3.0" % Provided)
        .cross(CrossVersion.for3Use2_13)
        .exclude("org.scala-lang.modules", "scala-xml_2.13"),
      ("org.apache.spark" %% "spark-sql" % "4.3.0" % Test)
        .cross(CrossVersion.for3Use2_13)
        .exclude("org.scala-lang.modules", "scala-xml_2.13"),
      "org.scala-lang.modules" %% "scala-xml" % "2.5.0" % Test,
      "org.scalatest" %% "scalatest" % "3.2.20" % Test
    ),
    Test / fork := true,
    Test / parallelExecution := false,
    Test / testOptions += Tests.Argument("-l", "org.ardaproject.vaire.Benchmark"),
    Test / testOptions ++= {
      if (sys.env.contains("FAST_TESTS"))
        Seq(Tests.Argument("-l", "org.ardaproject.vaire.Slow"))
      else Seq.empty
    },
    // Scala 3.8's unified scala-library uses TASTY metadata instead of ScalaSig annotations.
    // scala-reflect 2.13 (used by Spark internals) reads ScalaSig to resolve types like
    // Array.apply. Without ScalaSig, it fails: "class Array does not have a member apply".
    // Fix: prepend scala-library 2.13 to the forked test classpath so scala-reflect finds
    // ScalaSig metadata. The 2.13 classes are binary-compatible with 3.8; this only affects
    // the annotation format that scala-reflect reads.
    Test / fullClasspath := {
      val cp = (Test / fullClasspath).value
      val converter = fileConverter.value
      val scalaReflectJar = cp
        .find(_.data.name.startsWith("scala-reflect-"))
        .getOrElse(
          sys.error("scala-reflect jar not found on test classpath")
        )
      // Derive the 2.13.x version from the scala-reflect jar already on the classpath.
      // Coursier cache: .../org/scala-lang/scala-reflect/<ver>/ → .../org/scala-lang/scala-library/<ver>/
      val reflectVersion = scalaReflectJar.data.name.stripPrefix("scala-reflect-").stripSuffix(".jar")
      val scalaLangDir = converter.toPath(scalaReflectJar.data).getParent.getParent.getParent
      val scalaLib213 = Attributed.blank[xsbti.HashedVirtualFileRef](
        converter.toVirtualFile(
          scalaLangDir.resolve("scala-library").resolve(reflectVersion).resolve(s"scala-library-$reflectVersion.jar")
        )
      )
      scalaLib213 +: cp
    },
    assembly / assemblyJarName := "vaire-spark-bench.jar",
    assembly / mainClass := Some("org.ardaproject.vaire.spark.BenchRunner"),
    assembly / fullClasspath := (Test / fullClasspath).value,
    assembly / assemblyMergeStrategy := {
      case PathList("META-INF", "MANIFEST.MF") => MergeStrategy.discard
      case PathList("META-INF", x, _*) if x.endsWith(".SF") || x.endsWith(".DSA") || x.endsWith(".RSA") =>
        MergeStrategy.discard
      case PathList("META-INF", "services", _*) => MergeStrategy.concat
      case PathList("META-INF", _*) => MergeStrategy.first
      case "module-info.class" => MergeStrategy.discard
      case x if x.endsWith(".class") => MergeStrategy.first
      case _ => MergeStrategy.first
    },
    Test / javaOptions ++= Seq(
      "-Xmx4G",
      "-Xss4M",
      "--add-opens=java.base/java.lang=ALL-UNNAMED",
      "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
      "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
      "--add-opens=java.base/java.io=ALL-UNNAMED",
      "--add-opens=java.base/java.net=ALL-UNNAMED",
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "--add-opens=java.base/java.util=ALL-UNNAMED",
      "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
      "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
      "--add-opens=java.base/jdk.internal.ref=ALL-UNNAMED",
      "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
      "--add-opens=java.base/sun.util.calendar=ALL-UNNAMED"
    ),
    Test / javaOptions ++= {
      sys.props.get("spark.test.master").map(v => s"-Dspark.test.master=$v").toSeq
    }
  )
  .dependsOn(vaireCore)

lazy val vaireDocTool = (project in file("vaire/docTool"))
  .settings(vaireCommonSettings)
  .settings(
    name := "vaire-doc-tool",
    publish / skip := true,
    libraryDependencies ++= Seq(
      "org.scalameta" %% "scalameta" % "4.17.4",
      "com.lihaoyi" %% "ujson" % "4.4.3",
      "org.scalatest" %% "scalatest" % "3.2.20" % Test
    ),
    Compile / run / mainClass := Some("org.ardaproject.vaire.doctool.DocCoverageMain"),
    Compile / run / fork := true,
    Compile / run / baseDirectory := (ThisBuild / baseDirectory).value / "vaire"
  )

lazy val melianCore = (project in file("melian/melian-core"))
  .settings(melianCommonSettings)
  .settings(melianModuleSettings)
  .settings(
    name := "melian-core",
    description := "Core types, request markers, response wrappers, error model, schema AST, and extraction typeclasses for Melian, a compile-time web framework for Scala 3."
  )
  .dependsOn(eruHttpCore)

lazy val melianRouter = (project in file("melian/melian-router"))
  .settings(melianCommonSettings)
  .settings(melianModuleSettings)
  .settings(
    name := "melian-router",
    description := "Compile-time macro router, extraction and validation pipeline, response encoding, WebSocket dispatch, and schema metadata generation for Melian."
  )
  .dependsOn(
    melianCore,
    sarati,
    rumilParsers,
    valarCore,
    eruHttpServer,
    eruHttpClient % "test->compile",
    eruHttpCore % "test->test"
  )

lazy val melianOpenapi = (project in file("melian/melian-openapi"))
  .settings(melianCommonSettings)
  .settings(melianModuleSettings)
  .settings(
    name := "melian-openapi",
    description := "OpenAPI 3.1 specification generation and Swagger UI middleware for Melian routes."
  )
  .dependsOn(melianCore, sarati, eruHttpCore % "test->test")

lazy val melianServer = (project in file("melian/melian-server"))
  .settings(melianCommonSettings)
  .settings(melianModuleSettings)
  .settings(
    name := "melian-server",
    description := "Server entry points and composable middleware for Melian: static files, security headers, error pages, health, CSRF, sessions, rate limiting, and ACME/TLS wiring."
  )
  .dependsOn(melianCore, melianRouter, eruHttpServer, eruHttpAcme, eruHttpCore % "test->test")

lazy val melianTest = (project in file("melian/melian-test"))
  .settings(melianCommonSettings)
  .settings(melianModuleSettings)
  .settings(
    name := "melian-test",
    description := "Test helper kit for executing Melian routers without a live server."
  )
  .dependsOn(melianCore, melianRouter, eruHttpServer, eruHttpClient)

lazy val melianDocTool = (project in file("melian/docTool"))
  .settings(melianCommonSettings)
  .settings(
    name := "melian-doc-tool",
    publish / skip := true,
    libraryDependencies ++= Seq(
      "org.scalameta" %% "scalameta" % "4.17.4",
      "org.scalatest" %% "scalatest" % "3.2.20" % Test
    ),
    Compile / run / mainClass := Some("org.ardaproject.melian.doctool.DocCoverageMain"),
    Compile / run / fork := true,
    Compile / run / baseDirectory := (ThisBuild / baseDirectory).value / "melian",
    Test / fork := true
  )

Global / onChangedBuildSource := ReloadOnSourceChanges
