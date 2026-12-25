val scala3Version = "3.10.1"

lazy val root = project
  .in(file("."))
  .settings(
    name := "smithy-emela",
    version := "0.1.0-SNAPSHOT",

    crossPaths := false,

    scalaVersion := scala3Version,

    libraryDependencies ++= Seq(
      "software.amazon.smithy" % "smithy-build" % "1.75.1",
      "org.scalameta" %% "munit" % "1.3.7" % Test
    )
  )
