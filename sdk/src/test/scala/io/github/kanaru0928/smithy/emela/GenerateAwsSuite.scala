package io.github.kanaru0928.smithy.emela

import java.nio.file.Files
import scala.jdk.CollectionConverters.*
import scala.util.Using

class GenerateAwsSuite extends munit.FunSuite:
  test("projections isolate services that share operation IDs and reject duplicate module names") {
    val dir = Files.createTempDirectory("sdk-generate")
    try
      val traits = Files.createDirectory(dir.resolve("traits"))
      val output = dir.resolve("out")
      Files.writeString(traits.resolve("rules.smithy"),
        """$version: "2"
          |namespace smithy.rules
          |@trait(selector: "service") structure endpointRuleSet { version: String }
          |""".stripMargin)
      Files.writeString(traits.resolve("protocol.smithy"),
        """$version: "2"
          |namespace aws.protocols
          |@trait(selector: "service") @protocolDefinition structure awsJson1_0 {}
          |""".stripMargin)
      def model(name: String) = Files.writeString(dir.resolve(s"$name.json"),
        s"""{"smithy":"2.0","shapes":{
           |  "example#${name.capitalize}":{"type":"service","version":"1","traits":{
           |    "aws.protocols#awsJson1_0":{},"smithy.rules#endpointRuleSet":{"version":"1.0"}
           |  },"operations":[{"target":"example#Read"}]},
           |  "example#Read":{"type":"operation"}
           |}}""".stripMargin)
      interceptMessage[IllegalArgumentException](s"requirement failed: no AWS models in $dir") {
        GenerateAws.run(dir, traits, output, createOutput = true)
      }
      val inputs = Seq(model("alpha"), model("beta"))
      GenerateAws.run(dir, traits, output, createOutput = true)
      assertEquals(Files.readString(output.resolve("scripts/services.txt")), "alpha AwsAlpha 1\nbeta AwsBeta 1\n")
      for name <- Seq("alpha", "beta") do
        val pome = Files.readString(output.resolve(s"$name/Pome.toml"))
        assert(pome.contains(s"""module = "Aws${name.capitalize}""""))
        assert(pome.contains("\"github.com/kanaru0928/aws-emela-runtime\" = \"v0.2.0\""))
        assert(!pome.contains("[replace]"))
      interceptMessage[IllegalArgumentException]("requirement failed: duplicate SDK module name") {
        GenerateAws.generate(inputs ++ inputs, traits, output)
      }
    finally Using.resource(Files.walk(dir))(_.iterator.asScala.toVector.reverse.foreach(Files.delete))
  }
