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

lazy val eruDescription =
  "Eru: a pragmatic and ergonomic effect system for Scala 3 on Java virtual threads."

lazy val root = (project in file("."))
  .aggregate(
    eruCore,
    eruRuntime,
    eruTestkit,
    eruIntegrationTest,
    eruDocs,
    eruExamples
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
      "-XX:+UseShenandoahGC",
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

Global / onChangedBuildSource := ReloadOnSourceChanges
