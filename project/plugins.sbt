addSbtPlugin("org.ardaproject" % "arda-sbt" % "0.1.8")
addSbtPlugin("com.eed3si9n" % "sbt-assembly" % "2.5.0")

// Signing for Maven Central (`publishSigned`) and Central Portal staging (`sonaRelease`).
addSbtPlugin("com.github.sbt" % "sbt-pgp" % "2.4.0")
