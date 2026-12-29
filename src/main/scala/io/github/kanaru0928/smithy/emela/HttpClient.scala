package io.github.kanaru0928.smithy.emela

import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.knowledge.HttpBinding.Location.*
import software.amazon.smithy.model.shapes.{ShapeId, ShapeType}

private[emela] object HttpClient:
  def imports(unit: CompilationUnit): Vector[String] =
    if unit.awsSdk && unit.sigV4 && unit.bearer then
      throw SmithyBuildException(s"${unit.service}: select SigV4 and Bearer operations separately")
    val extra = unit.protocol.get.split("#").last match
      case "rpcv2Cbor" => Vector("CborEmela", "SmithyEmelaRuntime.Protocol.RpcV2Cbor")
      case "restXml" => Vector("XmlEmela", "SmithyEmelaRuntime.Protocol.RestXml")
      case "awsQuery" | "ec2Query" =>
        Vector("XmlEmela", "SmithyEmelaRuntime.Protocol.RestXml", "SmithyEmelaRuntime.Protocol.Query")
      case "restJson1" => Vector("SmithyEmelaRuntime.Protocol.RestJson1")
      case _ => Vector("SmithyEmelaRuntime.Protocol.RestJson1", "SmithyEmelaRuntime.Protocol.AwsJson")
    val aws = Option.when(unit.awsSdk || unit.sigV4)("AwsRuntime").toVector ++
      Option.when(unit.sigV4)("Std.Clock")
    (extra ++ aws ++ Option.when(unit.bearer || unit.sigV4)("SmithyEmelaRuntime.Auth") ++ Vector("Client", "SmithyEmelaRuntime.Http",
      "SmithyEmelaRuntime.Scalar", "Std.Bytes", "Std.Dynamic", "Std.Dynamic.Number",
      "Std.Http.Request", "Std.Map", "Std.Json")).map("import " + _)

private[emela] final class HttpClient(unit: CompilationUnit, ref: String => String, runtime: String):
  import WireCodec.*
  private val wire = WireCodec(unit, ref)
  import wire.*
  private val awsJson = protocol.startsWith("awsJson")

  private val s3 = unit.sigV4 && unit.service.getNamespace == "com.amazonaws.s3"
  private val query = protocol.endsWith("Query")
  private val ec2 = protocol == "ec2Query"
  private val style = if ec2 then "Query.Ec2" else "Query.Aws"
  private val schema = XmlSchema(unit)
  private val compat = unit.queryCompatible.toString.capitalize

  private def field(b: Binding): Field =
    unit.byId(b.member.withoutMember).fields.find(_.id == b.member).get

  private def input(f: Field, context: String): String =
    val v = s"input.${f.name}"
    if f.optional then s"Option.map($v, |item| ${encode(f, "item", context)})"
    else s"Some(${encode(f, v, context)})"

  private def dateList(t: DataType): Boolean =
    t.kind == ShapeType.LIST && unit.byId(t.fields.head.target).kind == ShapeType.TIMESTAMP &&
      t.fields.head.timestamp.forall(_ == "http-date")

  private def restRequest(op: Operation, h: HttpOperation): String =
    def at(loc: software.amazon.smithy.model.knowledge.HttpBinding.Location) =
      h.request.filter(_.location == loc)
    val uri = h.uri.split("\\?", 2)
    // AwsRuntime already placed the bucket in the host or the endpoint path.
    if s3 && !unit.awsSdk && uri.head != "/{Bucket}" then
      throw SmithyBuildException(s"${op.id}: unsupported S3 bucket path")
    val suffix = if s3 then uri.head.stripPrefix("/{Bucket}") else uri.head
    var path = literal(if suffix.isEmpty then "/" else suffix)
    val labels = at(LABEL).filterNot(b => s3 && b.name == "Bucket").zipWithIndex.map { (b, i) =>
      val f = field(b)
      val greedy = path.contains(s"{${b.name}+}")
      val kind = if greedy then "Greedy" else "Normal"
      path = path.replace("{" + b.name + (if greedy then "+}" else "}"), s"#{label$i}")
      val raw = if !f.optional && f.target.toString == "smithy.api#String" then s"input.${f.name}"
        else s"""wire_text(Option.or_fail(${input(f, "date-time")}, InvalidWire))"""
      s"label$i = Http.encode_label($raw, Http.$kind)"
    }
    val fixed = literal(uri.lift(1).getOrElse(""))
    val query = at(QUERY).map { b =>
      val values = s"""Option.or(Option.map(${input(field(b), "date-time")}, wire_values), [])"""
      s"(${literal(b.name)}, $values)"
    }.mkString("[", ", ", "]")
    val extra = at(QUERY_PARAMS).headOption.map { b =>
      s"""Option.or(Option.map(${input(field(b), "date-time")}, |v| Map.map_values(wire_fields(v), |x| wire_values(x))), Map.empty())"""
    }.getOrElse("Map.empty()")
    val headers = at(HEADER).map { b =>
      val f = field(b)
      val value = if dateList(unit.byId(f.target)) then """String.join(wire_values(v), ", ")""" else "wire_header(v)"
      s"""Option.map(${input(f, "http-date")}, |v| (${literal(b.name)}, $value))"""
    }
    val direct = if headers.isEmpty then "[]" else headers.mkString("List.filter_map([", ", ", "], |p| p)")
    val all = at(PREFIX_HEADERS).headOption.map { b =>
      val v = input(field(b), "http-date")
      val pairs = s"List.map(Map.to_list(wire_fields(x)), |(k, item)| (String.append(${literal(b.name)}, k), wire_header(item)))"
      s"List.append($direct, Option.or(Option.map($v, |x| $pairs), []))"
    }.getOrElse(direct)
    val docs = at(DOCUMENT).map(field)
    val body = at(PAYLOAD).headOption match
      case Some(b) =>
        val f = field(b)
        val (bytes, media) = unit.byId(f.target).kind match
          case ShapeType.BLOB => ("Dynamic.bytes(v)", "application/octet-stream")
          case ShapeType.STRING | ShapeType.ENUM => ("Bytes.encode_utf8(Dynamic.string(v))", "text/plain")
          case _ if xml => (s"xml_body(${schema.root(f.target)}, v, ${schema.shape(f.target)}())", "application/xml")
          case _ => ("RestJson1.encode_document(v)", "application/json")
        s"""Option.or(Option.map(${input(f, "payload")}, |v| ($bytes, Some("$media"))), (Bytes.empty(), None))"""
      case None if docs.nonEmpty && xml =>
        s"""(xml_body(${schema.root(op.input)}, ${entries(docs, "input")}, ${schema.shape(op.input)}()), Some("application/xml"))"""
      case None if docs.nonEmpty =>
        s"""(RestJson1.encode_document(${entries(docs, "input")}), Some("application/json"))"""
      case None => "(Bytes.empty(), None)"
    if (docs.nonEmpty || at(PAYLOAD).nonEmpty) && Set("GET", "HEAD")(h.method) then
      throw SmithyBuildException(s"${op.id}: ${h.method} cannot carry an HTTP request body")
    val method = h.method.toLowerCase(java.util.Locale.ROOT).capitalize
    (labels ++ Vector(s"url = wire_url(endpoint, $path, $fixed, $query, $extra)",
      s"(body, media) = $body",
      s"Client.Request(method: Request.$method, url:, headers: wire_headers($all, media), body:)")).mkString("\n  ")

  private def request(op: Operation): String =
    val args = if op.input == Primitive.unit then "" else s", input: ${data(op.input)}"
    val hasInput = op.input != Primitive.unit
    def inputDoc = s"${codec(unit.byId(op.input), true)}(input)"
    val body = if query then
      val pairs = if !hasInput then "[]" else
        s"""query_pairs("", $inputDoc, ${schema.shape(op.input, ec2)}(), False, ${ec2.toString.capitalize})"""
      s"""body = Query.encode_form("${op.id.getName}", ${literal(unit.version)}, $pairs)
         |  headers = [("Content-Type", "application/x-www-form-urlencoded")]
         |  Client.Request(method: Request.Post, url: Http.join_endpoint(endpoint, "/"), headers:, body:)""".stripMargin
    else if cbor then
      val bytes = if hasInput then s"cbor_bytes(cbor_write($inputDoc))" else "Bytes.empty()"
      s"""path = RpcV2Cbor.path("${unit.service.getName}", "${op.id.getName}")
         |  headers = RpcV2Cbor.headers(${hasInput.toString.capitalize}, $compat)
         |  Client.Request(method: Request.Post, url: Http.join_endpoint(endpoint, path), headers:, body: $bytes)""".stripMargin
    else if awsJson then
      val version = if protocol.endsWith("_0") then "Json10" else "Json11"
      val doc = if op.input == Primitive.unit then "Dynamic.object([])" else s"${codec(unit.byId(op.input), true)}(input)"
      s"""headers = AwsJson.headers(AwsJson.$version, "${unit.service.getName}", "${op.id.getName}", $compat)
         |  Client.Request(method: Request.Post, url: Http.join_endpoint(endpoint, "/"), headers:, body: RestJson1.encode_document($doc))""".stripMargin
    else restRequest(op, op.http.get)
    s"""fn request_${op.name}(endpoint: String$args) {
       |  $body
       |}""".stripMargin

  private def header(f: Field, name: String): String =
    val t = unit.byId(f.target)
    val mode = if t.kind != ShapeType.LIST then "single"
      else if dateList(t) then "dates" else "list"
    val raw = s"""header_value(response.headers, ${literal(name)}, "$mode")"""
    def convert(kind: ShapeType, v: String): String = kind match
      case ShapeType.STRING | ShapeType.ENUM | ShapeType.BLOB | ShapeType.TIMESTAMP => v
      case ShapeType.DOUBLE | ShapeType.FLOAT => s"Json.parse(Dynamic.string($v)) escape { _ -> $v }"
      case _ => s"Json.parse(Dynamic.string($v))"
    val value = if t.kind == ShapeType.LIST then
      s"Dynamic.Items(List.map(wire_items(v), |x| ${convert(unit.byId(t.fields.head.target).kind, "x")}))"
      else convert(t.kind, "v")
    s"Option.map($raw, |v| $value)"

  private def response(op: Operation, id: ShapeId, error: Boolean): String =
    if id == Primitive.unit then return "()"
    val t = unit.byId(id)
    val bindings = op.http.toVector.flatMap(h => if error then h.errors(id) else h.response)
    val needsDoc = awsJson || bindings.exists(_.location == DOCUMENT)
    def documentFor(target: ShapeId): String =
      val errorDoc = "Option.or_fail(document, InvalidWire)"
      if cbor then
        val value = if error then errorDoc else "cbor_parse(response.body)"
        s"cbor_read($value)"
      else if xml then
        val root = if error then errorDoc
          else if query then s"""Query.result($style, "${op.id.getName}", xml_parse(response.body))"""
          else "xml_parse(response.body)"
        s"xml_read($root, ${schema.shape(target)}())"
      else if error then errorDoc else "RestJson1.parse_document(response.body)"
    def document = documentFor(id)
    if t.fields.isEmpty then return construct(t, Vector.empty)
    if awsJson || bindings.forall(_.location == DOCUMENT) then return s"${codec(t, false)}($document)"
    val args = bindings.map { b =>
      val f = field(b)
      b.location match
        case DOCUMENT => member(f, s"wire_key(doc, ${literal(key(f))})")
        case RESPONSE_CODE => member(f, "Some(Dynamic.Number(Number.from_int(response.status)))")
        case HEADER => member(f, header(f, b.name), "http-date")
        case PREFIX_HEADERS => member(f, s"Some(Dynamic.object(wire_prefix(response.headers, ${literal(b.name)})))")
        case PAYLOAD =>
          val raw = unit.byId(f.target).kind match
            case ShapeType.BLOB => "Dynamic.Binary(response.body)"
            case ShapeType.STRING | ShapeType.ENUM => "Dynamic.Text(Option.or_fail(Bytes.decode_utf8(response.body), InvalidWire))"
            case _ => documentFor(f.target)
          member(f, s"Some($raw)", "payload")
        case _ => throw SmithyBuildException(s"${b.member}: unexpected response binding ${b.location}")
    }
    val result = construct(t, args)
    if needsDoc then s"{ doc = $document\n      $result }" else result

  private def memberField(id: ShapeId, name: String): Field =
    unit.byId(id).fields.find(_.id.getMember.get == name).getOrElse(
      throw SmithyBuildException(s"$id: missing endpoint member $name"))

  private def stringValue(f: Field, value: String): String =
    if unit.byId(f.target).declared then s"$value.value" else value

  private def requiredInput(f: Field): String =
    if f.optional then s"Option.or_fail(input.${f.name}, InvalidWire)" else s"input.${f.name}"

  // These are the four JMESPath expressions used by the AWS DynamoDB model.
  private def operationValues(op: Operation, path: String): String =
    def table(id: ShapeId, value: String): String =
      val f = memberField(id, "TableName")
      stringValue(f, s"$value.${f.name}")
    path match
      case "keys(RequestItems)" =>
        s"Map.keys(${requiredInput(memberField(op.input, "RequestItems"))})"
      case "TableCreationParameters.TableName" =>
        val f = memberField(op.input, "TableCreationParameters")
        s"[${table(f.target, requiredInput(f))}]"
      case "TransactItems[*].Get.TableName" |
          "TransactItems[*].[ConditionCheck.TableName, Put.TableName, Delete.TableName, Update.TableName][]" =>
        val items = memberField(op.input, "TransactItems")
        val id = unit.byId(items.target).fields.head.target
        if path.endsWith(".Get.TableName") then
          val f = memberField(id, "Get")
          s"List.map(${requiredInput(items)}, |item| ${table(f.target, s"item.${f.name}")})"
        else
          val tables = Vector("ConditionCheck", "Put", "Delete", "Update").map { name =>
            val f = memberField(id, name)
            s"Option.map(item.${f.name}, |v| ${table(f.target, "v")})"
          }
          s"List.flat_map(${requiredInput(items)}, |item| List.filter_map([${tables.mkString(", ")}], |v| v))"
      case _ => throw SmithyBuildException(s"${op.id}: unsupported endpoint parameter path $path")

  private def awsParameters(op: Operation): String =
    val fixed = op.staticContextParams.map { (name, value) => s"Some((${literal(name)}, ${literal(value)}))" }
    val members = unit.byId.get(op.input).toVector.flatMap(_.fields).flatMap { f =>
      f.contextParam.map { name =>
        val bucketLabel = s3 && name == "Bucket" && op.http.exists(_.uri.startsWith("/{Bucket}"))
        if f.optional && !bucketLabel then
          s"Option.map(input.${f.name}, |x| (${literal(name)}, ${stringValue(f, "x")}))"
        else s"Some((${literal(name)}, ${stringValue(f, requiredInput(f))}))"
      }
    }
    val pairs = fixed ++ members
    val base = if pairs.isEmpty then "[]" else pairs.mkString("List.filter_map([", ", ", "], |p| p)")
    op.operationContextParams.foldLeft(base) { case (acc, (name, path)) =>
      s"List.append($acc, List.map(${operationValues(op, path)}, |v| (${literal(name)}, v)))"
    }

  // S3 Control rules resolve account hosts and ARN-specific exceptions themselves.
  private def prefix(op: Operation): Option[String] =
    op.hostPrefix.filterNot(_ => unit.service.getNamespace == "com.amazonaws.s3control")

  private def awsHelpers: Vector[String] =
    val rules = unit.endpointRules.getOrElse(throw SmithyBuildException(s"${unit.service}: missing endpoint rules"))
    val resolve =
      s"""fn resolve_endpoint(region: String, parameters: List[(String, String)]) {
         |  AwsRuntime.resolve_rules(${literal(rules)}, ${literal(unit.signingName.getOrElse(""))}, region, parameters)
         |}""".stripMargin
    val prefixes = unit.operations.filterNot(_.eventStream).flatMap(prefix)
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
    val resolve = s"endpoint = resolve_endpoint(self.config.region, ${awsParameters(op)}) escape { _ -> $invalid }"
    val rewrite = prefix(op).map { template =>
      val value = raw"\{([^}]+)\}".r.replaceAllIn(literal(template), m =>
        val f = memberField(op.input, m.group(1))
        s"#{host_label(${stringValue(f, requiredInput(f))})}")
      s"endpoint = prefix_endpoint(endpoint, $value) escape { _ -> $invalid }"
    }
    val checksum = Option.when(op.checksumRequired)(
      s"headers = AwsRuntime.checksum_headers(headers, raw.body) escape { _ -> $auth }")
    val authorize = if op.sigV4 then
      val sign = if op.unsignedPayload then "sign_unsigned" else "sign"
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
      "headers = List.append(endpoint.headers, raw.headers)") ++ checksum ++ authorize :+
      "Client.Request(headers:, ..raw)"
    steps.mkString("{\n      ", "\n      ", "\n    }")

  private def method(op: Operation): String =
    val (params, inputArg) = if op.input == Primitive.unit then ("resume", "") else ("input, resume", ", input")
    def failure(kind: String) =
      s"""fail $runtime(operation: "${op.id.getName}", kind: SmithyEmelaRuntime.$kind)"""
    if unit.awsSdk && op.eventStream then
      val unused = if op.input == Primitive.unit then "resume" else "_input, resume"
      return s"""  suspend fn ${op.name}($unused) {
                |    ${failure("Input")}
                |  }""".stripMargin
    val decode = failure("Decode(status: response.status)")
    val unknown = failure("UnknownServiceError(status: response.status, code: code)")
    val success = if op.output == Primitive.unit then "resume(())" else
      val recover = if unit.awsSdk && unit.byId(op.output).fields.isEmpty then "" else s" escape { _ -> $decode }"
      s"""output = ${response(op, op.output, false)}$recover
         |      resume(output)""".stripMargin
    def errorName(id: ShapeId) =
      if cbor then id.toString
      else if protocol == "awsQuery" then unit.byId(id).queryError.getOrElse(id.getName)
      else id.getName
    val counts = op.errors.groupMapReduce(errorName)(_ => 1)(_ + _)
    val cases = op.errors.filter(id => counts(errorName(id)) == 1).map { id =>
      val result = response(op, id, true)
      val modeled = if unit.byId(id).fields.isEmpty then result else s"$result escape { _ -> $decode }"
      s"""        Some(${literal(errorName(id))}) -> {
         |          modeled = $modeled
         |          fail modeled
         |        }
         |""".stripMargin
    }.mkString
    val error = if cases.isEmpty then unknown else
      s"""code match {
         |$cases        _ -> $unknown
         |      }""".stripMargin
    val ok = if cbor then "response.status == 200" else "response.status >= 200 && response.status < 300"
    val check = if !cbor then "" else
      s"""RpcV2Cbor.check_protocol(List.head(Client.header_values(response, "smithy-protocol"))) escape {
         |      _ -> {
         |        if response.status == 200 { $decode }
         |        ${failure("UnknownServiceError(status: response.status, code: None)")}
         |      }
         |    }
         |    """.stripMargin
    val identify = if cbor then
      """document = Some(cbor_parse(response.body)) escape { _ -> None }
        |      code = Option.and_then(document, RpcV2Cbor.error_id)""".stripMargin
    else if xml then
      val element = if query then s"Query.error_element($style, xml_parse(response.body))"
        else s"RestXml.error_element(xml_parse(response.body), ${unit.noWrapping.toString.capitalize})"
      s"""document = $element escape { _ -> None }
         |      code = Option.and_then(document, RestXml.error_code)""".stripMargin
    else
      """header = List.head(Client.header_values(response, "x-amzn-errortype"))
        |      document = Some(RestJson1.parse_document(response.body)) escape { _ -> None }
        |      code = RestJson1.error_code(header, document)""".stripMargin
    val prepare = s"""request_${op.name}(self.config.endpoint$inputArg) escape { _ -> ${failure("Input")} }"""
    val authorized = if unit.awsSdk then awsRequest(op, inputArg, failure)
    else if op.sigV4 then
      def endpointField(name: String): String =
        val member = unit.byId.get(op.input).flatMap(_.fields.find(_.id.getMember.get == name))
          .filter(f => unit.byId(f.target).kind == ShapeType.STRING)
          .getOrElse(throw SmithyBuildException(s"${op.id}: expected a string endpoint parameter $name"))
        val suffix = if unit.byId(member.target).declared then ".value" else ""
        if member.optional then s"Option.map(input.${member.name}, |v| v$suffix)"
        else s"Some(input.${member.name}$suffix)"

      val parameters = if s3 then
        s"""bucket = Option.or_fail(${endpointField("Bucket")}, InvalidWire) escape { _ -> ${failure("Input")} }
           |      prefix = Option.map(${endpointField("Prefix")}, |p| ("Prefix", p))
           |      parameters = List.filter_map([Some(("Bucket", bucket)), prefix], |p| p)""".stripMargin
      else if unit.service.getNamespace == "com.amazonaws.dynamodb" then
        // Account-based endpoint routing is not supported by AwsRuntime.
        s"""table = Option.or_fail(${endpointField("TableName")}, InvalidWire) escape { _ -> ${failure("Input")} }
           |      if String.starts_with(table, "arn:") { ${failure("Input")} }
           |      parameters = []""".stripMargin
      else "parameters = []"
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
    else if !op.bearer then prepare else
      s"""{
         |      raw = $prepare
         |      if List.any(raw.headers, |(k, _)| String.to_ascii_lowercase(k) == "authorization") { ${failure("Auth")} }
         |      headers = [("Authorization", "Bearer #{self.config.token}"), ..raw.headers]
         |      Client.Request(headers:, ..raw)
         |    }""".stripMargin
    s"""  suspend fn ${op.name}($params) {
       |    request = $authorized
       |    client <- Client.Http
       |    response = client.send(request) escape { _ -> ${failure("Transport")} }
       |    ${check}if $ok {
       |      $success
       |    } else {
       |      $identify
       |      $error
       |    }
       |  }""".stripMargin

  def render: String =
    val requests = unit.operations.filterNot(op => unit.awsSdk && op.eventStream).map(request)
    val methods = unit.operations.map(method)
    val config = unit.config
    val configuration = if unit.sigV4 then
      s"""pub opaque type $config(region: String, credentials: AwsRuntime.Credentials)
         |
         |pub fn make_config(region: String, provider: Auth.Provider[AwsRuntime.Credentials]) -> $config
         |  fails Auth.ConfigError uses { ProcessHost, Async } {
         |  credentials = Auth.resolve(provider)
         |  $config(region:, credentials:)
         |}""".stripMargin
    else if unit.awsSdk && !unit.bearer then s"pub type $config(region: String)"
    else if !unit.bearer then s"pub type $config(endpoint: String)" else
      val address = if unit.awsSdk then "region" else "endpoint"
      s"""pub opaque type $config($address: String, token: String)
         |
         |pub fn make_config($address: String, provider: Auth.Provider[String]) -> $config
         |  fails Auth.ConfigError uses { ProcessHost, Async } {
         |  token = Auth.resolve(provider)
         |  if String.trim(token) == "" { fail Auth.ConfigError }
         |  Http.validate_header("Authorization", token) escape { _ -> fail Auth.ConfigError }
         |  $config($address:, token:)
         |}""".stripMargin
    val handler =
      s"""$configuration
         |
         |pub handler ${unit.client}(config: $config): ${unit.effect} {
         |  init(config: $config) { Self(config: config) }
         |
         |${methods.mkString("\n\n")}
         |}""".stripMargin
    val helpers = Vector("wire") ++ Option.when(xml)("xml") ++ Option.when(query)("query") ++ Option.when(cbor)("cbor")
    val sections = helpers.map(resource) ++ (if unit.awsSdk then awsHelpers else Vector.empty) ++ schema.definitions.values ++ functions.values ++ requests
    "\n" + (sections :+ handler).mkString("\n\n") + "\n"
