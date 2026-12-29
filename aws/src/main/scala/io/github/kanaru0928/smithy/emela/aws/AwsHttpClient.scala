package io.github.kanaru0928.smithy.emela.aws

import io.github.kanaru0928.smithy.emela.*
import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.shapes.ShapeId

private[emela] final class AwsHttpClient(
    unit: CompilationUnit, ref: String => String, runtime: String, aws: AwsClientExtension
) extends HttpClient(unit, ref, runtime, unit.protocol.exists(AwsHttpClient.xmlProtocols)):
  import WireCodec.*
  import wire.*

  private val endpoints = ServiceEndpoints(unit, aws)
  private val query = protocol.endsWith("Query")
  private val ec2 = protocol == "ec2Query"
  private val style = if ec2 then "Query.Ec2" else "Query.Aws"
  private val schema = XmlSchema(unit, aws)
  override protected def queryCompatible: String = aws.queryCompatible.toString.capitalize

  override protected def protocolImports: Vector[String] = protocol match
    case "restXml" => Vector("XmlEmela", "SmithyEmelaRuntime.Protocol.RestXml")
    case "awsQuery" | "ec2Query" =>
      Vector("XmlEmela", "SmithyEmelaRuntime.Protocol.RestXml", "SmithyEmelaRuntime.Protocol.Query")
    case "awsJson1_0" | "awsJson1_1" =>
      Vector("SmithyEmelaRuntime.Protocol.RestJson1", "SmithyEmelaRuntime.Protocol.AwsJson")
    case _ => super.protocolImports

  override protected def authImports: Vector[String] =
    if aws.awsSdk && aws.sigV4 && unit.bearer then
      throw SmithyBuildException(s"${unit.service}: select SigV4 and Bearer operations separately")
    Option.when(aws.awsSdk || aws.sigV4)("AwsRuntime").toVector ++
      Option.when(aws.sigV4)("Std.Clock") ++
      Option.when(unit.bearer || aws.sigV4)("SmithyEmelaRuntime.Auth")

  override protected def restRequest(op: Operation, h: HttpOperation): String =
    super.restRequest(op, endpoints.route(op, h))

  override protected def encodeDocument(id: ShapeId, value: String): (String, String) =
    if xml then (s"xml_body(${schema.root(id)}, $value, ${schema.shape(id)}())", "application/xml")
    else super.encodeDocument(id, value)

  override protected def requestBody(op: Operation): String =
    if query then
      val hasInput = op.input != Primitive.unit
      def inputDoc = s"${codec(unit.byId(op.input), true)}(input)"
      val pairs = if !hasInput then "[]" else
        s"""query_pairs("", $inputDoc, ${schema.shape(op.input, ec2)}(), False, ${ec2.toString.capitalize})"""
      s"""body = Query.encode_form("${op.id.getName}", ${literal(unit.version)}, $pairs)
         |  headers = [("Content-Type", "application/x-www-form-urlencoded")]
         |  Client.Request(method: Request.Post, url: Http.join_endpoint(endpoint, "/"), headers:, body:)""".stripMargin
    else if protocol.startsWith("awsJson") then
      val version = if protocol.endsWith("_0") then "Json10" else "Json11"
      val doc = if op.input == Primitive.unit then "Dynamic.object([])" else s"${codec(unit.byId(op.input), true)}(input)"
      s"""headers = AwsJson.headers(AwsJson.$version, "${unit.service.getName}", "${op.id.getName}", $queryCompatible)
         |  Client.Request(method: Request.Post, url: Http.join_endpoint(endpoint, "/"), headers:, body: RestJson1.encode_document($doc))""".stripMargin
    else super.requestBody(op)

  override protected def readDocument(op: Operation, target: ShapeId, error: Boolean): String =
    if !xml then return super.readDocument(op, target, error)
    val root = if error then "Option.or_fail(document, InvalidWire)"
      else if query then s"""Query.result($style, "${op.id.getName}", xml_parse(response.body))"""
      else "xml_parse(response.body)"
    s"xml_read($root, ${schema.shape(target)}())"

  override protected def errorName(id: ShapeId): String =
    if protocol == "awsQuery" then aws.queryError(id).getOrElse(id.getName)
    else super.errorName(id)

  override protected def identify: String =
    if xml then
      val element = if query then s"Query.error_element($style, xml_parse(response.body))"
        else s"RestXml.error_element(xml_parse(response.body), ${aws.noWrapping.toString.capitalize})"
      s"""document = $element escape { _ -> None }
         |      code = Option.and_then(document, RestXml.error_code)""".stripMargin
    else super.identify

  private def awsHelpers: Vector[String] =
    val rules = aws.endpointRules.getOrElse(throw SmithyBuildException(s"${unit.service}: missing endpoint rules"))
    val resolve =
      s"""fn resolve_endpoint(region: String, parameters: List[(String, String)]) {
         |  AwsRuntime.resolve_rules(${literal(rules)}, ${literal(aws.signingName.getOrElse(""))}, region, parameters)
         |}""".stripMargin
    val prefixes = unit.operations.filterNot(unsupported).flatMap(endpoints.prefix)
    Vector(resolve) ++ Option.when(prefixes.nonEmpty) {
      """fn prefix_endpoint(endpoint: AwsRuntime.Resolved, prefix: String) {
        |  String.split(endpoint.url, "://") match {
        |    ["https", host] -> AwsRuntime.Resolved(url: "https://#{prefix}#{host}", ..endpoint)
        |    _ -> fail InvalidWire
        |  }
        |}""".stripMargin
    } ++ Option.when(prefixes.exists(_.contains("{"))) {
      """fn host_label(value: String) {
        |  valid = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-"
        |  if (value == "" || String.length(value) > 63 || String.starts_with(value, "-")
        |    || String.ends_with(value, "-") || !List.all(String.chars(value), |c| String.contains(valid, c))) {
        |    fail InvalidWire
        |  }
        |  value
        |}""".stripMargin
    }

  private def awsRequest(op: Operation, inputArg: String, failure: String => String): String =
    val invalid = failure("Input")
    val auth = failure("Auth")
    val resolve = s"endpoint = resolve_endpoint(self.config.region, ${endpoints.parameters(op)}) escape { _ -> $invalid }"
    val rewrite = endpoints.rewriteHost(op, invalid)
    val operation = aws.operation(op.id)
    val checksum = Option.when(operation.checksumRequired)(
      s"headers = AwsRuntime.checksum_headers(headers, raw.body) escape { _ -> $auth }")
    val authorization = if operation.sigV4 then
      val sign = if operation.unsignedPayload then "sign_unsigned" else "sign"
      val verb = op.http.map(_.method).getOrElse("POST")
      Vector("clock <- Clock.Clock", "now = clock.now()",
        s"""AwsRuntime.expires_at(self.config.credentials) match {
           |        Some(end) where now >= end -> $auth
           |        _ -> ()
           |      }""".stripMargin,
        s"""headers = AwsRuntime.$sign(self.config.credentials, endpoint, now, "$verb", raw.url, headers, raw.body) escape { _ -> $auth }""")
    else if op.bearer then
      Vector(s"""if List.any(headers, |(k, _)| String.to_ascii_lowercase(k) == "authorization") { $auth }""",
        """headers = [("Authorization", "Bearer #{self.config.token}"), ..headers]""")
    else Vector.empty
    val steps = Vector(resolve) ++ rewrite ++ Vector(
      s"raw = request_${op.name}(endpoint.url$inputArg) escape { _ -> $invalid }",
      "headers = List.append(endpoint.headers, raw.headers)") ++ checksum ++ authorization :+
      "Client.Request(headers:, ..raw)"
    steps.mkString("{\n      ", "\n      ", "\n    }")

  override protected def unsupported(op: Operation): Boolean = aws.awsSdk && aws.operation(op.id).eventStream

  override protected def authorize(op: Operation, inputArg: String, failure: String => String): String =
    if aws.awsSdk then awsRequest(op, inputArg, failure)
    else if aws.operation(op.id).sigV4 then
      val parameters = endpoints.legacyParameters(op, failure("Input"))
      val method = op.http.map(_.method).getOrElse("POST")
      val auth = failure("Auth")
      s"""{
         |      $parameters
         |      endpoint = AwsRuntime.resolve(${literal(unit.service.toString)}, self.config.region, parameters)
         |        escape { _ -> ${failure("Input")} }
         |      raw = request_${op.name}(endpoint.url$inputArg) escape { _ -> ${failure("Input")} }
         |      combined = List.append(endpoint.headers, raw.headers)
         |      clock <- Clock.Clock
         |      now = clock.now()
         |      AwsRuntime.expires_at(self.config.credentials) match {
         |        Some(end) where now >= end -> $auth
         |        _ -> ()
         |      }
         |      headers = AwsRuntime.sign(self.config.credentials, endpoint, now, "$method", raw.url, combined, raw.body)
         |        escape { _ -> $auth }
         |      Client.Request(headers:, ..raw)
         |    }""".stripMargin
    else super.authorize(op, inputArg, failure)

  override protected def configuration: String =
    val config = unit.config
    if aws.sigV4 then
      s"""pub opaque type $config(region: String, credentials: AwsRuntime.Credentials)
         |
         |pub fn make_config(region: String, provider: Auth.Provider[AwsRuntime.Credentials]) -> $config
         |  fails Auth.ConfigError uses { ProcessHost, Async } {
         |  credentials = Auth.resolve(provider)
         |  $config(region:, credentials:)
         |}""".stripMargin
    else if aws.awsSdk then basicConfiguration("region")
    else super.configuration

  override protected def helpers: Vector[String] =
    val resources = if query then Vector("xml", "query") else if xml then Vector("xml") else Vector.empty
    super.helpers ++ resources.map(resource) ++
      (if aws.awsSdk then awsHelpers else Vector.empty) ++ schema.definitions.values

private object AwsHttpClient:
  val xmlProtocols = Set("aws.protocols#restXml", "aws.protocols#awsQuery", "aws.protocols#ec2Query")
