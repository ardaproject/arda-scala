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
    valarBenchmarks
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

Global / onChangedBuildSource := ReloadOnSourceChanges
