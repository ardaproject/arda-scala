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
    eruHttpDocs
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
    addCommandAlias("checkExamples", "eruExamples/compile")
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

Global / onChangedBuildSource := ReloadOnSourceChanges
