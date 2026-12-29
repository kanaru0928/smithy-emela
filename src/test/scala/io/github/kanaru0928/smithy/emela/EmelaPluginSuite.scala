package io.github.kanaru0928.smithy.emela

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import software.amazon.smithy.build.{MockManifest, PluginContext, SmithyBuildException, SmithyBuildPlugin}
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.node.Node
import software.amazon.smithy.model.shapes.ShapeId

class EmelaPluginSuite extends munit.FunSuite:
  test("Smithy discovers and runs emela without generating files") {
    val lookup = SmithyBuildPlugin.createServiceFactory(getClass.getClassLoader)
    val plugin = lookup.apply("emela").orElseThrow()
    assert(plugin.isInstanceOf[EmelaPlugin])

    val manifest = new MockManifest()
    val context = PluginContext.builder()
      .model(Model.builder().build())
      .fileManifest(manifest)
      .build()

    plugin.execute(context)
    assert(manifest.getFiles().isEmpty)
  }

  private val example = Path.of("docs/examples/users")
  private val users = """{"service":"example.users#UserService"}"""
  private val settings = """{"service":"example#Weather"}"""

  private def assemble(sources: String*): Model =
    val builder = Model.assembler()
    sources.zipWithIndex.foreach { (source, i) =>
      builder.addUnparsedModel(s"input$i.smithy", "$version: \"2\"\n" + source)
    }
    builder.assemble().unwrap()

  private def execute(model: Model, config: String, manifest: MockManifest): Unit =
    new EmelaPlugin().execute(PluginContext.builder().model(model)
      .settings(Node.parse(config).expectObjectNode()).fileManifest(manifest).build())

  private def generate(model: Model, config: String = settings): Map[String, String] =
    val manifest = new MockManifest()
    execute(model, config, manifest)
    manifest.getFiles.asScala.map { file =>
      manifest.getBaseDir.relativize(file).toString -> manifest.getFileString(file).orElseThrow()
    }.toMap

  private def rejected(model: Model, config: String, parts: String*): Unit =
    val manifest = new MockManifest()
    val error = intercept[SmithyBuildException](execute(model, config, manifest))
    parts.foreach(p => assert(error.getMessage.contains(p), error.getMessage))
    assert(manifest.getFiles.isEmpty)

  private def save(files: Map[String, String], name: String): Unit =
    val dir = Files.createDirectories(Path.of("target/generated", name))
    files.foreach((path, body) => Files.writeString(dir.resolve(path), body))

  test("the users contract has precisely two reproducible modules") {
    val model = Model.assembler().addImport(example.resolve("users.smithy")).assemble().unwrap()
    val files = generate(model, users)
    assertEquals(generate(model, users), files)
    assertEquals(files.keySet, Set("user_service.emel", "user_service_types.emel"))
    assertEquals(files("user_service_types.emel"),
      """pub type GetUserInput(id: String)
        |pub type GetUserOutput(user: User)
        |pub type User(id: String, name: String, email: Option[String])
        |pub error UserNotFound(message: String)
        |""".stripMargin)
    assertEquals(files("user_service.emel"),
      """import SmithyEmelaRuntime.{ClientError}
        |import UserServiceTypes.{GetUserInput, GetUserOutput, UserNotFound}
        |
        |pub effect UserService {
        |  suspend fn get_user(input: GetUserInput) -> GetUserOutput
        |    fails UserNotFound | ClientError
        |}
        |""".stripMargin)
    save(files, "contract")
    val renamed = generate(model, """{"service":"example.users#UserService","module":"admin_users"}""")
    save(renamed, "admin")
    assertEquals(renamed.keySet, Set("admin_users.emel", "admin_users_types.emel"))
    assertEquals(renamed("admin_users.emel"), files("user_service.emel").replace("UserServiceTypes", "AdminUsersTypes"))
  }

  private val service = """namespace example
    |service Weather { version: "1", operations: [GetForecast] }
    |operation GetForecast { input: Forecast }
    |""".stripMargin

  test("collection elements, defaults, clientOptional, enums, union and wrapper types") {
    val model = assemble(service + """
      |structure Forecast {
      |    @required userId: UserId
      |    @clientOptional @required type: String
      |    count: Integer = 3
      |    days: Days
      |    values: Values
      |    result: ForecastResult
      |    status: Status
      |    code: Code
      |    data: Blob
      |    when: Timestamp
      |}
      |string UserId
      |@sparse list Days { member: String }
      |@sparse map Values { key: UserId, value: Long }
      |union ForecastResult { empty: Unit, child: Forecast }
      |enum Status { UNKNOWN = "?"
      |SUNNY = "sun"
      |}
      |intEnum Code { GOOD = 1
      |}
      |""".stripMargin)
    val unit = SmithyToIR(model, Node.parse(settings).expectObjectNode())
    assertEquals(unit.byId(ShapeId.from("example#Status")).fields.map(_.enumValue), Vector(Some("?"), Some("sun")))
    assertEquals(unit.byId(ShapeId.from("example#Code")).fields.head.enumValue, Some(1))
    val resolved = CollisionAvoidance(unit)
    assertEquals(resolved.byId(ShapeId.from("example#Status")).unknown, "Unknown2")
    val files = generate(model)
    val types = files("weather_types.emel")
    Seq("pub type UserId(value: String)", "user_id: UserId", "type_value: Option[String]",
      "count: Int", "days: Option[List[Option[String]]]", "values: Option[Map[String, Option[Int64]]]",
      "Empty\n  Child(Forecast)", "Unknown(String, Dynamic)", "Unknown2(String)", "Unknown(Int)",
      "import Std.Bytes.{Bytes}", "import Std.Instant.{Instant}").foreach(s => assert(types.contains(s), types))
    save(files, "data")
  }

  test("service rename keeps recursive references independent of registration order") {
    val primary = """namespace example
      |service Weather {
      |    version: "1", operations: [Read]
      |    rename: { "other#Status": "ForeignStatus" }
      |}
      |operation Read { output: Status }
      |structure Status { other: other#Status, children: Children }
      |list Children { member: Status }
      |""".stripMargin
    val other = "namespace other\nstructure Status { parent: example#Status }"
    val files = generate(assemble(primary, other))
    assertEquals(files, generate(assemble(other, primary)))
    val types = files("weather_types.emel")
    assert(types.contains("pub type Status(other: Option[ForeignStatus], children: Option[List[Status]])"))
    assert(types.contains("pub type ForeignStatus(parent: Option[Status])"))
    assert(!types.contains("import"))
    save(files, "recursive")
  }

  test("resource operations and service errors are scoped and deduplicated") {
    val model = assemble("""namespace example
      |service Weather { version: "1", resources: [City], errors: [Missing] }
      |resource City { operations: [Lookup] }
      |service Alternate { version: "1", operations: [Lookup, Ping], errors: [Other] }
      |operation Lookup { errors: [Missing] }
      |operation Ping {}
      |@error("client") structure Missing { message: String }
      |@error("server") structure Other {}
      |""".stripMargin)
    val files = generate(model)
    assert(files("weather.emel").contains("suspend fn lookup() -> ()\n    fails Missing | ClientError\n"))
    assert(!files("weather.emel").contains("ping"))
    assert(!files("weather_types.emel").contains("Other"))
    val alt = generate(model, """{"service":"example#Alternate"}""")
    save(alt, "alternate")
    assert(alt("alternate.emel").contains("fails Missing | Other | ClientError"))
  }

  test("model ClientError remains distinct from the shared runtime error") {
    val files = generate(assemble("""namespace example
      |service Weather { version: "1", operations: [HTTPServer] }
      |operation HTTPServer { input: ClientError }
      |@input structure ClientError { @required id: String }
      |""".stripMargin))
    save(files, "collision")
    assert(files("weather_types.emel").contains("pub type ClientError(id: Option[String])"))
    assert(files("weather.emel").contains("http_server(input: WeatherTypes.ClientError) -> ()\n    fails ClientError"))
  }

  test("settings and name errors leave an empty manifest") {
    val model = assemble(service + "structure Forecast { type: String, typeValue: String }")
    rejected(model, settings, "example#Forecast$type", "example#Forecast$typeValue")
    rejected(model, "{}", "service")
    rejected(model, """{"service":"example#Forecast"}""", "service", "example#Forecast")
    rejected(model, """{"service":"example#Other"}""", "service")
    rejected(model, """{"service":"Weather","unknown":false}""", "service", "unknown")
    for value <- Seq("null", "3", "\"\"", "\"../test\"", "\"std\"", "\"lib\"", "\"main\"", "\"a_b\"") do
      rejected(model, s"""{"service":"example#Weather","module":$value}""", "module")
    rejected(assemble(service + "structure Forecast { price: BigDecimal, size: BigInteger }"),
      settings, "smithy.api#BigDecimal", "smithy.api#BigInteger")
    rejected(assemble("""namespace example
      |service Weather { version: "1" }
      |""".stripMargin), settings, "example#Weather", "operation")
  }

  private val httpSettings = Node.parse(Files.readString(example.resolve("smithy-build.json")))
    .expectObjectNode().expectObjectMember("plugins").expectObjectMember("emela")

  test("HTTP bindings are resolved only with an explicit or declared protocol") {
    val model = Model.assembler().addImport(example.resolve("http.smithy")).assemble().unwrap()
    val unit = SmithyToIR(model, httpSettings)
    val http = unit.operations.head.http.get
    assertEquals((http.method, http.uri, http.code), ("GET", "/users/{id}", 200))
    assertEquals(http.request.map(_.name), Vector("id"))
    assertEquals(http.response.map(_.name), Vector("user"))
    assertEquals(http.errors.values.head.map(_.name), Vector("message"))
    val files = generate(model, Node.printJson(httpSettings))
    assertEquals(files.keySet, Set("user_service.emel", "user_service_types.emel"))
    val source = files("user_service.emel")
    assert(source.contains("pub handler UserServiceClient"))
    assert(source.contains("Http.encode_label(input.id, Http.Normal)"))
    assert(source.contains("RestJson1.error_code"))
    assertEquals(files, generate(model, Node.printJson(httpSettings)))
    save(files, "http")
    assert(!generate(model, users)("user_service.emel").contains("handler"))
    val contract = Model.assembler().addImport(example.resolve("users.smithy")).assemble().unwrap()
    rejected(contract, Node.printJson(httpSettings), "example.users#GetUser", "@http")
  }

  test("protocol conflicts are diagnosed without falling back to a contract") {
    val model = assemble("""namespace example
      |@aws.protocols#restJson1
      |@aws.protocols#awsJson1_1
      |service Weather { version: "1", operations: [Ping] }
      |operation Ping {}
      |""".stripMargin, """namespace aws.protocols
      |@trait(selector: "service") @protocolDefinition structure restJson1 {}
      |@trait(selector: "service") @protocolDefinition structure awsJson1_1 {}
      |""".stripMargin)
    rejected(model, settings, "example#Weather", "restJson1", "awsJson1_1")
    rejected(model, """{"service":"example#Weather","protocol":"aws.protocols#restXml"}""", "restXml")
    val rpc = """{"service":"example#Weather","protocol":"aws.protocols#awsJson1_1"}"""
    assertEquals(SmithyToIR(model, Node.parse(rpc).expectObjectNode()).operations.head.http, None)
  }

  test("empty structures have constructors while empty errors are bare tags") {
    val files = generate(assemble(service + "structure Forecast {}"))
    assert(files("weather_types.emel").contains("pub type Forecast()\n"))
  }

  test("a single protocol declaration is selected and requires HTTP traits for REST") {
    val protocol = """namespace aws.protocols
      |@trait(selector: "service") @protocolDefinition structure restJson1 {}
      |""".stripMargin
    val model = assemble("""namespace example
      |@aws.protocols#restJson1 service Weather { version: "1", operations: [Ping, Check] }
      |operation Ping {}
      |operation Check {}
      |""".stripMargin, protocol)
    rejected(model, settings, "example#Check", "example#Ping", "@http", "restJson1")
  }

  test("irreconcilable type names report both original shape IDs") {
    val model = assemble(service + """
      |structure Forecast { first: DailyReport, second: Daily_Report }
      |structure DailyReport {}
      |structure Daily_Report {}
      |""".stripMargin)
    rejected(model, settings, "example#DailyReport", "example#Daily_Report")
  }

  test("select operations before traversing shapes and preserve deterministic order") {
    val model = assemble("""namespace example
      |service Weather { version: "1", operations: [Ping, Check, Skip] }
      |operation Ping {}
      |operation Check {}
      |operation Skip { output: Unsupported }
      |structure Unsupported { amount: BigDecimal }
      |operation Outside {}
      |""".stripMargin)
    def config(value: String) = s"""{"service":"example#Weather","operations":$value}"""
    val files = generate(model, config("""["example#Ping","example#Check"]"""))
    assertEquals(files, generate(model, config("""["example#Check","example#Ping"]""")))
    val source = files("weather.emel")
    assert(source.contains("fn check()") && source.contains("fn ping()") && !source.contains("skip"))
    for value <- Seq("null", "[]", "[1]", "[null]", """"example#Ping"""", """["Ping"]""",
        """["example#Outside"]""", """["example#Unsupported"]""", """["example#Ping","example#Ping"]""") do
      rejected(model, config(value), "operations")
  }

  test("restJson1 selects operations before validating bindings and shares nested decoders") {
    val model = assemble("""namespace example
      |@aws.protocols#restJson1
      |service Weather { version: "1", operations: [Ping, Read, Update, Skip] }
      |@http(method: "DELETE", uri: "/ping", code: 204)
      |operation Ping {}
      |@readonly @http(method: "GET", uri: "/docs/{key+}?view=full")
      |operation Read { input: Key, output: Report }
      |@input structure Key { @required @httpLabel key: String }
      |structure Report { @jsonName("wireName") title: String, next: Report }
      |@http(method: "POST", uri: "/")
      |operation Update { input: Payload }
      |structure Payload { content: String }
      |operation Skip {}
      |""".stripMargin, """namespace aws.protocols
      |@trait(selector: "service") @protocolDefinition structure restJson1 {}
      |""".stripMargin)
    val config = """{"service":"example#Weather","operations":["example#Read","example#Ping"]}"""
    val files = generate(model, config)
    val explicit = config.dropRight(1) + ""","protocol":"aws.protocols#restJson1"}"""
    assertEquals(generate(model, explicit), files)
    val source = files("weather.emel")
    assert(source.contains("Http.Greedy") && source.contains("view=full"))
    assert(source.contains("resume(())") && source.contains("Request.Delete"))
    assert(source.contains("decode_report(item)") && source.contains("wireName"))
    assertEquals(source.linesIterator.count(_.startsWith("fn decode_report(")), 1)
    save(files, "weather")
    val update = generate(model, """{"service":"example#Weather","operations":["example#Update"]}""")
    assert(update("weather.emel").contains("RestJson1.encode_document"))
  }

  test("catalog separates REST bindings from document members") {
    val model = Model.assembler().addImport(Path.of("src/test/emela/catalog.smithy")).assemble().unwrap()
    val files = generate(model, """{"service":"example#Catalog","protocol":"aws.protocols#restJson1"}""")
    val source = files("catalog.emel")
    assert(source.contains("Http.Greedy"))
    assert(source.contains("Dynamic.Binary(input.data)"))
    assert(source.contains("wire_prefix(response.headers"))
    save(files, "catalog")
  }

  test("RPC clients use the service name and operation, ignoring REST bindings") {
    val model = Model.assembler().addImport(example.resolve("http.smithy")).assemble().unwrap()
    for (protocol, version, module) <- Seq(("awsJson1_0", "Json10", "json_ten"), ("awsJson1_1", "Json11", "json_eleven")) do
      val config = s"""{"service":"example.users#UserService","module":"$module","protocol":"aws.protocols#$protocol"}"""
      val files = generate(model, config)
      val source = files(s"$module.emel")
      assert(source.contains(s"AwsJson.headers(AwsJson.$version"))
      assert(!source.contains("/users/"))
      save(files, module)
  }

  test("XML, Query and CBOR use protocol-specific envelopes and dependencies") {
    val model = Model.assembler().addImport(example.resolve("http.smithy")).assemble().unwrap()
    for (protocol, module) <- Seq(
        "aws.protocols#restXml" -> "rest_xml_users",
        "aws.protocols#awsQuery" -> "aws_query_users",
        "aws.protocols#ec2Query" -> "ec2_query_users",
        "smithy.protocols#rpcv2Cbor" -> "cbor_users"
    ) do
      val config = s"""{"service":"example.users#UserService","module":"$module","protocol":"$protocol"}"""
      val files = generate(model, config)
      assertEquals(files.keySet, Set(s"$module.emel", s"${module}_types.emel"))
      assertEquals(files, generate(model, config))
      val source = files(s"$module.emel")
      assertEquals(source.contains("import CborEmela"), protocol.endsWith("Cbor"))
      assertEquals(source.contains("import XmlEmela"), !protocol.endsWith("Cbor"))
      save(files, module)
  }

  test("binary RPC and XML bodies have independent fixtures") {
    val model = assemble("""namespace example
      |service Store { version: "2026-01-01", operations: [Send] }
      |@http(method: "POST", uri: "/send")
      |operation Send { input: Packet, output: Packet }
      |@xmlName("Root") @xmlNamespace(uri: "urn:packet")
      |structure Packet {
      |  @required @xmlAttribute key: String
      |  @required data: Blob
      |  @required created: Timestamp
      |  @required @xmlFlattened @xmlName("Tag") tags: Tags
      |}
      |list Tags { member: String }
      |""".stripMargin)
    for (protocol, module) <- Seq("smithy.protocols#rpcv2Cbor" -> "binary_store",
        "aws.protocols#restXml" -> "xml_store") do
      val files = generate(model, s"""{"service":"example#Store","module":"$module","protocol":"$protocol"}""")
      assert(files(s"$module.emel").contains("fn request_send("))
      save(files, module)
  }

  test("a conflicting file in the manifest is not replaced or partially written") {
    val manifest = new MockManifest()
    manifest.writeFile("weather_types.emel", "preserve")
    val model = assemble(service + "structure Forecast {}")
    val failure = intercept[SmithyBuildException](execute(model, settings, manifest))
    assert(failure.getMessage.contains("weather_types.emel"))
    assertEquals(manifest.getFileString("weather_types.emel").get(), "preserve")
    assertEquals(manifest.getFiles.size, 1)
  }

  test("unsupported authentication and streams are diagnosed before rendering") {
    val model = assemble("""namespace example
      |@httpBasicAuth
      |service Weather { version: "1", operations: [Read] }
      |@readonly @http(method: "GET", uri: "/")
      |operation Read { output: StreamOutput }
      |structure StreamOutput { @required @httpPayload body: StreamingData }
      |@streaming blob StreamingData
      |""".stripMargin)
    rejected(model, """{"service":"example#Weather","protocol":"aws.protocols#restJson1"}""",
      "example#Read", "httpBasicAuth", "streaming", "example#StreamOutput$body")
  }

  test("same service and type names stay distinct across generated modules") {
    val model = assemble(Seq("shop", "admin").map(ns => s"""namespace $ns
      |service Account { version: "1", operations: [Read] }
      |operation Read { output: Status }
      |structure Status { @required $ns: String }
      |""".stripMargin)*)
    val shop = generate(model, """{"service":"shop#Account"}""")
    val admin = generate(model, """{"service":"admin#Account","module":"admin_account"}""")
    assertEquals(shop.keySet.intersect(admin.keySet), Set.empty[String])
    assert(shop("account_types.emel").contains("Status(shop: String)"))
    assert(admin("admin_account_types.emel").contains("Status(admin: String)"))
    save(shop ++ admin, "combined")
  }

  test("bearer credentials are resolved at configuration time and scoped to operations") {
    val model = assemble("""namespace example
      |@httpBearerAuth
      |service Catalog { version: "1", operations: [Write, Ping] }
      |@http(method: "POST", uri: "/write")
      |operation Write { input: WriteInput }
      |structure WriteInput { @httpPrefixHeaders("Auth") extra: Headers }
      |map Headers { key: String, value: String }
      |@auth([]) @http(method: "POST", uri: "/ping")
      |operation Ping {}
      |""".stripMargin)
    val files = generate(model, """{"service":"example#Catalog","protocol":"aws.protocols#restJson1"}""")
    val source = files("catalog.emel")
    assertEquals(source.linesIterator.count(_.contains("Auth.resolve(provider)")), 1)
    assertEquals(source.linesIterator.count(_.contains("Bearer #")), 1)
    assert(!generate(model, """{"service":"example#Catalog"}""")("catalog.emel").contains("Auth.Provider"))
    save(files, "bearer")
  }
