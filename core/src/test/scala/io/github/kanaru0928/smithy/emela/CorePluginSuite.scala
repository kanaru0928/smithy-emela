package io.github.kanaru0928.smithy.emela

import scala.jdk.CollectionConverters.*
import software.amazon.smithy.build.{MockManifest, PluginContext, SmithyBuildException, SmithyBuildPlugin}
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.node.Node

class CorePluginSuite extends munit.FunSuite:
  private val plugin = SmithyBuildPlugin.createServiceFactory(getClass.getClassLoader)
    .apply("emela").orElseThrow()

  private def model(auth: String = ""): Model =
    val assembler = Model.assembler()
    if auth.startsWith("@aws.auth#") then
      assembler.addUnparsedModel("auth.smithy", """$version: "2"
        |namespace aws.auth
        |@authDefinition @trait(selector: "service")
        |structure sigv4 { @required name: String }
        |""".stripMargin)
    assembler.addUnparsedModel("service.smithy", s"""$$version: "2"
      |namespace example
      |$auth
      |service Catalog { version: "1", operations: [Write] }
      |@http(method: "POST", uri: "/write")
      |operation Write { input: WriteInput }
      |structure WriteInput { @required text: String }
      |""".stripMargin).assemble().unwrap()

  private val rest = """"protocol":"aws.protocols#restJson1""""

  private def execute(input: Model, options: String, manifest: MockManifest): Unit =
    val members = Seq(""""service":"example#Catalog"""", options).filter(_.nonEmpty)
    val settings = Node.parse(members.mkString("{", ",", "}")).expectObjectNode()
    plugin.execute(PluginContext.builder().model(input).settings(settings).fileManifest(manifest).build())

  private def generate(input: Model, options: String = ""): String =
    val manifest = new MockManifest()
    execute(input, options, manifest)
    val paths = manifest.getFiles.asScala.map(manifest.getBaseDir.relativize(_).toString).toSet
    assertEquals(paths, Set("catalog.emel", "catalog_types.emel"))
    assertEquals(manifest.getFileString("catalog_types.emel").orElseThrow(), "pub type WriteInput(text: String)\n")
    manifest.getFileString("catalog.emel").orElseThrow()

  private def rejected(input: Model, options: String, reason: String): Unit =
    val manifest = new MockManifest()
    val error = intercept[SmithyBuildException](execute(input, options, manifest))
    assert(error.getMessage.contains(reason), error.getMessage)
    assert(manifest.getFiles.isEmpty)

  test("Smithy discovers emela and generates a contract without extensions") {
    assert(plugin.isInstanceOf[EmelaPlugin])
    assertEquals(generate(model()),
      """import SmithyEmelaRuntime.{ClientError}
        |import CatalogTypes.{WriteInput}
        |
        |pub effect Catalog {
        |  suspend fn write(input: WriteInput) -> ()
        |    fails ClientError
        |}
        |""".stripMargin)
  }

  test("restJson1 generates a Bearer client without extensions") {
    val source = generate(model("@httpBearerAuth"), rest)
    assert(source.contains("pub handler CatalogClient"))
    assert(source.contains("RestJson1.error_code"))
    assert(source.contains("Auth.resolve(provider)"))
    assert(source.contains("""("Authorization", "Bearer #{self.config.token}")"""))
  }

  test("RPC v2 CBOR uses the operation name instead of the REST path") {
    val source = generate(model(), """"protocol":"smithy.protocols#rpcv2Cbor"""")
    assert(source.contains("import CborEmela"))
    assert(source.contains("""RpcV2Cbor.path("Catalog", "Write")"""))
    assert(!source.contains("/write"))
  }

  test("core rejects AWS SDK mode before generating files") {
    rejected(model(), s"""$rest,"awsSdk":true""", "awsSdk: unknown setting")
  }

  test("core rejects SigV4 authentication on restJson1") {
    rejected(model("""@aws.auth#sigv4(name: "catalog")"""), rest, "unsupported authentication aws.auth#sigv4")
  }

  test("core rejects both AWS JSON protocols") {
    for protocol <- Seq("aws.protocols#awsJson1_0", "aws.protocols#awsJson1_1") do
      rejected(model(), s""""protocol":"$protocol"""",
        s"unsupported or undeclared protocol $protocol")
  }
