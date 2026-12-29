package io.github.kanaru0928.smithy.emela

import io.github.kanaru0928.smithy.emela.aws.AwsPome
import scala.jdk.CollectionConverters.*
import software.amazon.smithy.build.{MockManifest, PluginContext, SmithyBuildException}
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.node.Node

class AwsPomeSuite extends munit.FunSuite:
  private val model = Model.assembler()
    .addUnparsedModel("rules.smithy", """$version: "2"
      |namespace smithy.rules
      |@trait(selector: "service") structure endpointRuleSet { version: String }""".stripMargin)
    .addUnparsedModel("store.smithy", """$version: "2"
      |namespace example
      |@smithy.rules#endpointRuleSet(version: "1.0")
      |service Store { version: "1", operations: [Read] }
      |@http(method: "POST", uri: "/", code: 200)
      |operation Read { input: ReadInput }
      |structure ReadInput { @jsonName("SdkTypes.key") key: String }""".stripMargin)
    .assemble().unwrap()

  private def generate(options: String, protocol: String = "aws.protocols#restJson1",
      manifest: MockManifest = new MockManifest()): MockManifest =
    val settings = Node.parse(
      s"""{"service":"example#Store","module":"sdk","protocol":"$protocol",$options}""")
    new EmelaPlugin().execute(PluginContext.builder().model(model)
      .settings(settings.expectObjectNode()).fileManifest(manifest).build())
    manifest

  private def paths(manifest: MockManifest) =
    manifest.getFiles.asScala.map(p => manifest.getBaseDir.relativize(p).toString).toSet

  test("Pome mode qualifies types without changing the wire name") {
    val manifest = generate(""""awsSdk":true,"pomeService":"s3"""")
    assertEquals(paths(manifest), Set("Pome.toml", "src/lib.emel", "src/types.emel"))
    val config = manifest.getFileString("Pome.toml").orElseThrow()
    assert(config.contains("name = \"github.com/kanaru0928/aws-sdk-emela/s3\""))
    assert(config.contains("module = \"AwsS3\""))
    assert(!config.contains("xml-emela") && !config.contains("cbor-emela"))
    val client = manifest.getFileString("src/lib.emel").orElseThrow()
    assert(client.contains("import Types\n"))
    assert(client.contains("read(input: Types.ReadInput)"))
    assert(client.contains("\"SdkTypes.key\""))
    assert(manifest.getFileString("src/types.emel").orElseThrow().contains("pub type ReadInput"))
    val ordinary = generate(""""awsSdk":true""")
    assertEquals(paths(ordinary), Set("sdk.emel", "sdk_types.emel"))
    assert(ordinary.getFileString("sdk.emel").orElseThrow().contains("read(input: SdkTypes.ReadInput)"))
  }

  test("Pome dependencies follow the selected protocol and retain existing module names") {
    val options = """"awsSdk":true,"pomeService":"secrets-manager""""
    val query = generate(options, "aws.protocols#awsQuery").getFileString("Pome.toml").orElseThrow()
    assert(query.contains("xml-emela") && !query.contains("cbor-emela"))
    assert(query.contains("module = \"AwsSecretsManager\""))
    val cbor = generate(options, "smithy.protocols#rpcv2Cbor").getFileString("Pome.toml").orElseThrow()
    assert(cbor.contains("cbor-emela") && !cbor.contains("xml-emela"))
    assertEquals(AwsPome.moduleName("dynamodb"), "AwsDynamoDb")
    assertEquals(AwsPome.moduleName("cloudwatch"), "AwsCloudWatch")
  }

  test("Pome mode requires AWS SDK mode and a valid package segment before writing files") {
    for options <- Seq(""""pomeService":"s3"""", """"awsSdk":true,"pomeService":"../s3"""",
        """"awsSdk":true,"pomeService":true""") do
      val manifest = new MockManifest()
      val error = intercept[SmithyBuildException](generate(options, manifest = manifest))
      assert(error.getMessage.contains("pomeService"))
      assert(manifest.getFiles.isEmpty)
  }
