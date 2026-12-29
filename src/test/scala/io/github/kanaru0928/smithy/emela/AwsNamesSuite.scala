package io.github.kanaru0928.smithy.emela

import java.nio.file.Path
import software.amazon.smithy.build.{MockManifest, PluginContext, SmithyBuildException}
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.node.Node

class AwsNamesSuite extends munit.FunSuite:
  private val model = Model.assembler().addUnparsedModel("rules.smithy",
    """$version: "2"
      |namespace smithy.rules
      |@trait(selector: "service") structure endpointRuleSet { version: String }
      |""".stripMargin).addUnparsedModel("names.smithy",
    """$version: "2"
      |namespace com.amazonaws.example
      |@smithy.rules#endpointRuleSet(version: "1.0")
      |service Example { version: "1", operations: [Read] }
      |operation Read { input: Record, output: Record }
      |structure Record {
      |  choice: Option
      |  whenRecorded: Instant
      |  updated: Timestamp
      |  payload: Blob
      |  mode: Mode
      |  limits: Limits
      |  marker: Marker
      |}
      |structure Limits { count: Integer }
      |structure Marker {}
      |structure Option { name: String }
      |string Instant
      |enum Mode {
      |  SELF = "SELF"
      |  NONE = "none"
      |  TRUE = "true"
      |  SELF_VALUE = "self-value"
      |  BYTES = "bytes"
      |}
      |""".stripMargin).assemble().unwrap()

  private def generate(awsSdk: Boolean, protocol: String = "aws.protocols#awsJson1_0"): MockManifest =
    val settings = Node.objectNodeBuilder()
      .withMember("service", "com.amazonaws.example#Example")
      .withMember("protocol", protocol)
    if awsSdk then settings.withMember("awsSdk", true)
    val manifest = new MockManifest()
    new EmelaPlugin().execute(PluginContext.builder()
      .model(model).settings(settings.build()).fileManifest(manifest).build())
    manifest

  test("AWS names qualify imported types and escape prelude names without changing wire values") {
    val manifest = generate(true)
    val types = manifest.getFileString(Path.of("example_types.emel")).orElseThrow()
    Seq("import Std.Instant\n", "import Std.Bytes\n", "payload: Option[Bytes.Bytes]",
      "pub type Instant(value: String)", "pub type OptionValue(",
      "choice: Option[OptionValue]", "when_recorded: Option[Instant]", "updated: Option[Instant.Instant]",
      "  SelfValue2\n  NoneValue\n  TrueValue\n  SelfValue\n").foreach(s => assert(types.contains(s), types))
    val source = manifest.getFileString(Path.of("example.emel")).orElseThrow()
    assert(source.contains("import ExampleTypes\n"))
    assert(source.contains("suspend fn read(input: ExampleTypes.Record) -> ExampleTypes.Record"))
    assert(source.contains("""ExampleTypes.Mode.NoneValue -> Dynamic.Text("none")"""))
    assert(source.contains(""""SELF" -> ExampleTypes.Mode.SelfValue2"""))
  }

  test("ordinary generation still rejects incompatible standard names") {
    val error = intercept[SmithyBuildException](generate(false))
    assert(error.getMessage.contains("Option is a standard type"))
  }

  test("AWS Query does not shadow the XML parser's limits helper with a Limits shape") {
    val manifest = generate(true, "aws.protocols#awsQuery")
    val source = manifest.getFileString(Path.of("example.emel")).orElseThrow()
    assertEquals(source.linesIterator.count(_.startsWith("fn xml_limits(")), 1)
    assert(source.contains("fn xml_shape_limits() -> XmlShape"))
    assert(source.contains("""XmlField("limits", "limits", None, False, False, xml_shape_limits)"""))
  }

  test("only fallible structure decoders handle wire errors") {
    val source = generate(true).getFileString(Path.of("example.emel")).orElseThrow()
    def decoder(name: String) =
      val start = source.indexOf(s"fn decode_$name(")
      assert(start >= 0)
      source.substring(start, source.indexOf("\n}", start))
    assert(!decoder("marker").contains("escape"))
    assert(decoder("limits").contains("escape { _ -> fail InvalidWire }"))
  }
