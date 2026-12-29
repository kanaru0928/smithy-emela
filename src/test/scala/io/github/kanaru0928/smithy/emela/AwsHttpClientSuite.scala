package io.github.kanaru0928.smithy.emela

import scala.jdk.CollectionConverters.*
import software.amazon.smithy.build.{MockManifest, PluginContext, SmithyBuildException}
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.node.Node

class AwsHttpClientSuite extends munit.FunSuite:
  private def generate(operations: String, definitions: String, manifest: MockManifest = new MockManifest()): String =
    val sources = Vector(
      """namespace aws.auth
        |@authDefinition @trait(selector: "service") structure sigv4 { name: String }
        |@trait(selector: "operation") structure unsignedPayload {}""",
      """namespace aws.protocols
        |@trait(selector: "service") @protocolDefinition structure restJson1 {}""",
      """namespace smithy.rules
        |@trait(selector: "service") structure endpointRuleSet { version: String }
        |@trait(selector: "member") structure contextParam { name: String }
        |@trait(selector: "operation") map staticContextParams { key: String, value: Parameter }
        |structure Parameter { value: Document }
        |@trait(selector: "operation") map operationContextParams { key: String, value: Expression }
        |structure Expression { path: String }""",
      s"""namespace com.amazonaws.s3
         |@aws.auth#sigv4(name: "s3")
         |@httpBearerAuth
         |@aws.protocols#restJson1
         |@smithy.rules#endpointRuleSet(version: "1.0")
         |service Store { version: "1", operations: [$operations] }
         |$definitions""")
    val assembler = Model.assembler()
    sources.zipWithIndex.foreach { (source, i) =>
      assembler.addUnparsedModel(s"input$i.smithy", "$version: \"2\"\n" + source.stripMargin)
    }
    val settings = Node.parse("""{"service":"com.amazonaws.s3#Store","awsSdk":true}""").expectObjectNode()
    new EmelaPlugin().execute(PluginContext.builder().model(assembler.assemble().unwrap())
      .settings(settings).fileManifest(manifest).build())
    assertEquals(manifest.getFiles.asScala.map(_.getFileName.toString).toSet, Set("store.emel", "store_types.emel"))
    manifest.getFileString("store.emel").orElseThrow()

  test("AWS rules are shared, preserve greedy S3 keys and run checksums before signing") {
    val source = generate("Upload, Public",
      """@http(method: "PUT", uri: "/{Bucket}/{Key+}?upload", code: 200)
        |@httpChecksumRequired @aws.auth#unsignedPayload
        |@smithy.rules#staticContextParams(Control: {value: true})
        |operation Upload { input: UploadInput, output: Empty }
        |structure Empty {}
        |@input structure UploadInput {
        |  @required @httpLabel @smithy.rules#contextParam(name: "Bucket") Bucket: String
        |  @required @httpLabel Key: String
        |  @required @httpPayload data: Data
        |}
        |@streaming blob Data
        |@auth([]) @http(method: "POST", uri: "/", code: 200)
        |operation Public {}""")
    assertEquals(source.linesIterator.count(_.contains("AwsRuntime.resolve_rules(")), 1)
    assert(source.contains("""("Control", "true")"""))
    assert(source.contains("""("Bucket", Option.or_fail(input.bucket, InvalidWire)"""))
    assert(source.contains("""wire_url(endpoint, "/#{label0}", "upload""""))
    assert(source.contains("Http.Greedy"))
    assert(source.contains("Dynamic.bytes(v)"))
    val upload = source.substring(source.lastIndexOf("suspend fn upload("))
    assert(upload.indexOf("AwsRuntime.checksum_headers") >= 0)
    assert(upload.indexOf("AwsRuntime.sign_unsigned") > upload.indexOf("AwsRuntime.checksum_headers"))
    assert(!upload.contains("SmithyEmelaRuntime.Decode"))
    val public = source.substring(source.lastIndexOf("suspend fn public("), source.lastIndexOf("suspend fn upload("))
    assert(public.contains("resolve_endpoint("))
    assert(!public.contains("credentials"))
  }

  private val bearer =
    """@auth([httpBearerAuth]) @http(method: "POST", uri: "/", code: 200)
      |operation Read {}""".stripMargin

  test("Bearer uses regional endpoints and cannot share config with signed operations") {
    val source = generate("Read", bearer)
    assert(source.contains("make_config(region: String, provider: Auth.Provider[String])"))
    assert(source.contains("Bearer #{self.config.token}"))
    val manifest = new MockManifest()
    val error = intercept[SmithyBuildException] {
      generate("Read, Write", bearer + """
        |@http(method: "PUT", uri: "/write", code: 200)
        |operation Write {}""", manifest)
    }
    assert(error.getMessage.contains("select SigV4 and Bearer operations separately"))
    assert(manifest.getFiles.isEmpty)
  }

  test("event streams fail before any request or transport call") {
    val source = generate("Watch",
      """@http(method: "POST", uri: "/", code: 200)
        |operation Watch { output: WatchOutput }
        |structure WatchOutput { @httpPayload events: Events }
        |@streaming union Events { record: Record }
        |structure Record { data: String }""")
    assert(source.contains("""fail ClientError(operation: "Watch", kind: SmithyEmelaRuntime.Input)"""))
    assert(!source.contains("client.send("))
    assert(!source.contains("request_watch("))
  }

  test("DynamoDB context paths unwrap nullable input members and host labels are validated") {
    val source = generate("Batch",
      """@endpoint(hostPrefix: "{Route}.")
        |@http(method: "POST", uri: "/", code: 200)
        |@smithy.rules#operationContextParams(ResourceArnList: {path: "keys(RequestItems)"})
        |operation Batch { input: BatchInput }
        |@input structure BatchInput {
        |  @required @hostLabel Route: String
        |  @required RequestItems: Entries
        |}
        |map Entries { key: String, value: String }""")
    assert(source.contains("Map.keys(Option.or_fail(input.request_items, InvalidWire))"))
    assert(source.contains("""("ResourceArnList", v)"""))
    assert(source.contains("prefix_endpoint(endpoint, \"#{host_label("))
    assert(source.contains("String.length(value) > 63"))
  }
