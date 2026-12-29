val scala3Version = "3.10.1"

lazy val common = Seq(
  version := IO.read(file("VERSION")).trim,
  crossPaths := false,
  scalaVersion := scala3Version,
  libraryDependencies += "org.scalameta" %% "munit" % "1.3.7" % Test
)

lazy val core = project
  .in(file("core"))
  .settings(common)
  .settings(
    name := "smithy-emela",
    libraryDependencies += "software.amazon.smithy" % "smithy-build" % "1.75.1"
  )

lazy val aws = project
  .in(file("aws"))
  .dependsOn(core)
  .settings(common)
  .settings(name := "smithy-aws-emela")

lazy val generate = taskKey[Unit]("Generate the AWS SDK Pomes with Smithy Build")

lazy val sdk = project
  .in(file("sdk"))
  .dependsOn(aws)
  .settings(common)
  .settings(
    name := "smithy-emela-sdk",
    publish / skip := true,
    generate := Def.uncached {
      (Compile / fgRunMain).toTask(" io.github.kanaru0928.smithy.emela.GenerateAws").value
    }
  )

lazy val root = project
  .in(file("."))
  .aggregate(core, aws, sdk)
  .dependsOn(aws)
  .settings(common)
  .settings(
    name := "smithy-emela-root",
    publish / skip := true,
    Compile / runMain / aggregate := false,
    Test / runMain / aggregate := false
  )
