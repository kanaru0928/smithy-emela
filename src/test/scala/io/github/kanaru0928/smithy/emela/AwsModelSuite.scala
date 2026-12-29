package io.github.kanaru0928.smithy.emela

import io.github.kanaru0928.smithy.emela.aws.AwsClientExtension
import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.node.Node

class AwsModelSuite extends munit.FunSuite:
  private val model =
    val sources = Seq(
      """namespace aws.auth
        |@authDefinition @trait(selector: "service")
        |structure sigv4 { @required name: String }
        |@trait(selector: "operation") structure unsignedPayload {}
        |""",
      """namespace aws.protocols
        |@trait(selector: "service") @protocolDefinition structure awsJson1_1 {}
        |@trait(selector: "service") @protocolDefinition structure awsJson1_0 {}
        |@trait(selector: "operation") structure httpChecksum { requestChecksumRequired: Boolean }
        |""",
      """namespace smithy.rules
        |@trait(selector: "service") structure endpointRuleSet { version: String }
        |@trait(selector: "member") structure contextParam { name: String }
        |@trait(selector: "operation") map staticContextParams { key: String, value: Parameter }
        |structure Parameter { value: Document }
        |@trait(selector: "operation") map operationContextParams { key: String, value: Expression }
        |structure Expression { path: String }
        |""",
      """namespace com.amazonaws.example
        |@aws.auth#sigv4(name: "example-auth")
        |@httpBearerAuth
        |@aws.protocols#awsJson1_1
        |@aws.protocols#awsJson1_0
        |@smithy.rules#endpointRuleSet(version: "1.0")
        |service Example { version: "1", operations: [Upload, Stream, Public] }
        |@endpoint(hostPrefix: "upload.")
        |@aws.auth#unsignedPayload
        |@aws.protocols#httpChecksum(requestChecksumRequired: true)
        |@smithy.rules#staticContextParams(Mode: {value: "data"}, Active: {value: true})
        |@smithy.rules#operationContextParams(ResourceArnList: {path: "keys(RequestItems)"})
        |operation Upload { input: UploadInput }
        |structure UploadInput {
        |  @smithy.rules#contextParam(name: "ResourceArn") tableName: String
        |  @required body: Data
        |}
        |@streaming blob Data
        |@auth([httpBearerAuth])
        |operation Stream { output: StreamOutput }
        |structure StreamOutput { events: Events }
        |@streaming union Events { record: Record }
        |structure Record { data: String }
        |@auth([])
        |operation Public {}
        |""")
    val assembler = Model.assembler()
    sources.zipWithIndex.foreach { (source, i) =>
      assembler.addUnparsedModel(s"input$i.smithy", "$version: \"2\"\n" + source.stripMargin)
    }
    assembler.assemble().unwrap()

  private def convert(options: String): CompilationUnit =
    SmithyToIR(model, Node.parse(s"""{"service":"com.amazonaws.example#Example",$options}""").expectObjectNode())

  test("AWS mode selects a deterministic protocol and keeps operation-specific authentication") {
    val unit = convert(""""awsSdk":true""")
    val aws = unit.extension.asInstanceOf[AwsClientExtension]
    assertEquals(unit.protocol, Some("aws.protocols#awsJson1_0"))
    assertEquals(aws.signingName, Some("example-auth"))
    assertEquals(aws.endpointRules, Some("""{"version":"1.0"}"""))
    val byName = unit.operations.map(op => op.id.getName -> op).toMap
    val public = byName("Public")
    val stream = byName("Stream")
    val upload = byName("Upload")
    val streamInfo = aws.operation(stream.id)
    val uploadInfo = aws.operation(upload.id)
    assert(!aws.operation(public.id).sigV4 && !public.bearer)
    assert(!streamInfo.sigV4 && stream.bearer && streamInfo.eventStream)
    assert(uploadInfo.sigV4 && !upload.bearer && !uploadInfo.eventStream)
    assert(uploadInfo.unsignedPayload && uploadInfo.checksumRequired)
    assertEquals(uploadInfo.hostPrefix, Some("upload."))
    assertEquals(uploadInfo.staticContextParams, Vector("Active" -> "true", "Mode" -> "data"))
    assertEquals(uploadInfo.operationContextParams, Vector("ResourceArnList" -> "keys(RequestItems)"))
    assertEquals(unit.byId(upload.input).fields.flatMap(field => aws.contextParam(field.id)), Vector("ResourceArn"))
    val explicit = convert(""""awsSdk":true,"protocol":"aws.protocols#awsJson1_1"""")
    assertEquals(explicit.protocol, Some("aws.protocols#awsJson1_1"))
  }

  test("AWS mode requires a boolean and leaves explicit protocol selection in ordinary mode") {
    val error = intercept[SmithyBuildException](convert(""""awsSdk":"true""""))
    assert(error.getMessage.contains("awsSdk: provide a boolean"))
    val ordinary = intercept[SmithyBuildException](convert(""""awsSdk":false"""))
    assert(ordinary.getMessage.contains("select one protocol"))
  }
