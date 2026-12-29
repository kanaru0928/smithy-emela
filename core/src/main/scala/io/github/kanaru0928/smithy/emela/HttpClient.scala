package io.github.kanaru0928.smithy.emela

import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.knowledge.HttpBinding.Location.*
import software.amazon.smithy.model.shapes.{ShapeId, ShapeType}

private[emela] class HttpClient(
    unit: CompilationUnit, ref: String => String, runtime: String, protected val xml: Boolean = false
):
  import WireCodec.*
  protected val wire = WireCodec(unit, ref, xml)
  import wire.*

  protected def protocolImports: Vector[String] =
    if cbor then Vector("CborEmela", "SmithyEmelaRuntime.Protocol.RpcV2Cbor")
    else Vector("SmithyEmelaRuntime.Protocol.RestJson1")

  protected def authImports: Vector[String] =
    Option.when(unit.bearer)("SmithyEmelaRuntime.Auth").toVector

  def imports: Vector[String] =
    (protocolImports ++ authImports ++ Vector("Client", "SmithyEmelaRuntime.Http",
      "SmithyEmelaRuntime.Scalar", "Std.Bytes", "Std.Dynamic", "Std.Dynamic.Number",
      "Std.Http.Request", "Std.Map", "Std.Json")).map("import " + _)

  protected def queryCompatible: String = "False"

  protected def encodeDocument(id: ShapeId, value: String): (String, String) =
    (s"RestJson1.encode_document($value)", "application/json")

  private def field(b: Binding): Field =
    unit.byId(b.member.withoutMember).fields.find(_.id == b.member).get

  private def input(f: Field, context: String): String =
    val v = s"input.${f.name}"
    if f.optional then s"Option.map($v, |item| ${encode(f, "item", context)})"
    else s"Some(${encode(f, v, context)})"

  private def dateList(t: DataType): Boolean =
    t.kind == ShapeType.LIST && unit.byId(t.fields.head.target).kind == ShapeType.TIMESTAMP &&
      t.fields.head.timestamp.forall(_ == "http-date")

  protected def restRequest(op: Operation, h: HttpOperation): String =
    def at(loc: software.amazon.smithy.model.knowledge.HttpBinding.Location) =
      h.request.filter(_.location == loc)
    val uri = h.uri.split("\\?", 2)
    var path = literal(if uri.head.isEmpty then "/" else uri.head)
    val labels = at(LABEL).zipWithIndex.map { (b, i) =>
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
          case _ => encodeDocument(f.target, "v")
        s"""Option.or(Option.map(${input(f, "payload")}, |v| ($bytes, Some("$media"))), (Bytes.empty(), None))"""
      case None if docs.nonEmpty =>
        val (bytes, media) = encodeDocument(op.input, entries(docs, "input"))
        s"""($bytes, Some("$media"))"""
      case None => "(Bytes.empty(), None)"
    if (docs.nonEmpty || at(PAYLOAD).nonEmpty) && Set("GET", "HEAD")(h.method) then
      throw SmithyBuildException(s"${op.id}: ${h.method} cannot carry an HTTP request body")
    val method = h.method.toLowerCase(java.util.Locale.ROOT).capitalize
    (labels ++ Vector(s"url = wire_url(endpoint, $path, $fixed, $query, $extra)",
      s"(body, media) = $body",
      s"Client.Request(method: Request.$method, url:, headers: wire_headers($all, media), body:)")).mkString("\n  ")

  protected def requestBody(op: Operation): String =
    if cbor then
      val hasInput = op.input != Primitive.unit
      def inputDoc = s"${codec(unit.byId(op.input), true)}(input)"
      val bytes = if hasInput then s"cbor_bytes(cbor_write($inputDoc))" else "Bytes.empty()"
      s"""path = RpcV2Cbor.path("${unit.service.getName}", "${op.id.getName}")
         |  headers = RpcV2Cbor.headers(${hasInput.toString.capitalize}, $queryCompatible)
         |  Client.Request(method: Request.Post, url: Http.join_endpoint(endpoint, path), headers:, body: $bytes)""".stripMargin
    else restRequest(op, op.http.get)

  private def request(op: Operation): String =
    val args = if op.input == Primitive.unit then "" else s", input: ${data(op.input)}"
    val body = requestBody(op)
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

  protected def readDocument(op: Operation, target: ShapeId, error: Boolean): String =
    val errorDoc = "Option.or_fail(document, InvalidWire)"
    if cbor then
      val value = if error then errorDoc else "cbor_parse(response.body)"
      s"cbor_read($value)"
    else if error then errorDoc else "RestJson1.parse_document(response.body)"

  private def response(op: Operation, id: ShapeId, error: Boolean): String =
    if id == Primitive.unit then return "()"
    val t = unit.byId(id)
    val bindings = op.http.toVector.flatMap(h => if error then h.errors(id) else h.response)
    val needsDoc = bindings.exists(_.location == DOCUMENT)
    def document = readDocument(op, id, error)
    if t.fields.isEmpty then return construct(t, Vector.empty)
    if bindings.forall(_.location == DOCUMENT) then return s"${codec(t, false)}($document)"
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
            case _ => readDocument(op, f.target, error)
          member(f, s"Some($raw)", "payload")
        case _ => throw SmithyBuildException(s"${b.member}: unexpected response binding ${b.location}")
    }
    val result = construct(t, args)
    if needsDoc then s"{ doc = $document\n      $result }" else result

  protected def errorName(id: ShapeId): String = if cbor then id.toString else id.getName

  protected def identify: String =
    if cbor then
      """document = Some(cbor_parse(response.body)) escape { _ -> None }
        |      code = Option.and_then(document, RpcV2Cbor.error_id)""".stripMargin
    else
      """header = List.head(Client.header_values(response, "x-amzn-errortype"))
        |      document = Some(RestJson1.parse_document(response.body)) escape { _ -> None }
        |      code = RestJson1.error_code(header, document)""".stripMargin

  protected def authorize(op: Operation, inputArg: String, failure: String => String): String =
    val prepare = s"""request_${op.name}(self.config.endpoint$inputArg) escape { _ -> ${failure("Input")} }"""
    if !op.bearer then prepare else
      s"""{
         |      raw = $prepare
         |      if List.any(raw.headers, |(k, _)| String.to_ascii_lowercase(k) == "authorization") { ${failure("Auth")} }
         |      headers = [("Authorization", "Bearer #{self.config.token}"), ..raw.headers]
         |      Client.Request(headers:, ..raw)
         |    }""".stripMargin

  protected def unsupported(op: Operation): Boolean = false

  private def method(op: Operation): String =
    val (params, inputArg) = if op.input == Primitive.unit then ("resume", "") else ("input, resume", ", input")
    def failure(kind: String) =
      s"""fail $runtime(operation: "${op.id.getName}", kind: SmithyEmelaRuntime.$kind)"""
    if unsupported(op) then
      val unused = if op.input == Primitive.unit then "resume" else "_input, resume"
      return s"""  suspend fn ${op.name}($unused) {
                |    ${failure("Input")}
                |  }""".stripMargin
    val decode = failure("Decode(status: response.status)")
    val unknown = failure("UnknownServiceError(status: response.status, code: code)")
    val success = if op.output == Primitive.unit then "resume(())" else
      val recover = if unit.byId(op.output).fields.isEmpty then "" else s" escape { _ -> $decode }"
      s"""output = ${response(op, op.output, false)}$recover
         |      resume(output)""".stripMargin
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
    val authorized = authorize(op, inputArg, failure)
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

  protected def configuration: String = basicConfiguration("endpoint")

  protected def basicConfiguration(address: String): String =
    val config = unit.config
    if !unit.bearer then s"pub type $config($address: String)" else
      s"""pub opaque type $config($address: String, token: String)
         |
         |pub fn make_config($address: String, provider: Auth.Provider[String]) -> $config
         |  fails Auth.ConfigError uses { ProcessHost, Async } {
         |  token = Auth.resolve(provider)
         |  if String.trim(token) == "" { fail Auth.ConfigError }
         |  Http.validate_header("Authorization", token) escape { _ -> fail Auth.ConfigError }
         |  $config($address:, token:)
         |}""".stripMargin

  protected def resource(name: String): String =
    scala.util.Using.resource(scala.io.Source.fromResource(s"emela/$name.emel", getClass.getClassLoader))(_.mkString.trim)

  protected def helpers: Vector[String] =
    (Vector("wire") ++ Option.when(cbor)("cbor")).map(resource)

  def render: String =
    val requests = unit.operations.filterNot(unsupported).map(request)
    val methods = unit.operations.map(method)
    val config = unit.config
    val handler =
      s"""$configuration
         |
         |pub handler ${unit.client}(config: $config): ${unit.effect} {
         |  init(config: $config) { Self(config: config) }
         |
         |${methods.mkString("\n\n")}
         |}""".stripMargin
    val sections = helpers ++ functions.values ++ requests
    "\n" + (sections :+ handler).mkString("\n\n") + "\n"
