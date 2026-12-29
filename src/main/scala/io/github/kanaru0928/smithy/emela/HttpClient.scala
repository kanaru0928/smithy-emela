package io.github.kanaru0928.smithy.emela

import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.knowledge.HttpBinding.Location.*
import software.amazon.smithy.model.shapes.{ShapeId, ShapeType}

private[emela] object HttpClient:
  def imports(unit: CompilationUnit): Vector[String] =
    Vector("Client", "SmithyEmelaRuntime.Http", "SmithyEmelaRuntime.Protocol.RestJson1",
      "SmithyEmelaRuntime.Scalar", "Std.Bytes", "Std.Dynamic", "Std.Dynamic.Number",
      "Std.Http.Request", "Std.Map", "Std.Json").map("import " + _) ++
      Option.when(unit.protocol.exists(_.contains("#awsJson")))("import SmithyEmelaRuntime.Protocol.AwsJson")

private[emela] final class HttpClient(unit: CompilationUnit, ref: String => String, runtime: String):
  import WireCodec.*
  private val wire = WireCodec(unit, ref)
  import wire.*
  private val awsJson = protocol.startsWith("awsJson")

  private def field(b: Binding): Field =
    unit.byId(b.member.withoutMember).fields.find(_.id == b.member).get

  private def input(f: Field, context: String): String =
    val v = s"input.${f.name}"
    if f.optional then s"Option.map($v, |item| ${encode(f, "item", context)})"
    else s"Some(${encode(f, v, context)})"

  private def restRequest(op: Operation, h: HttpOperation): String =
    def at(loc: software.amazon.smithy.model.knowledge.HttpBinding.Location) =
      h.request.filter(_.location == loc)
    val uri = h.uri.split("\\?", 2)
    var path = literal(uri.head)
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
      s"""Option.map(${input(field(b), "http-date")}, |v| (${literal(b.name)}, wire_header(v)))"""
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
          case _ => ("RestJson1.encode_document(v)", "application/json")
        s"""Option.or(Option.map(${input(f, "payload")}, |v| ($bytes, Some("$media"))), (Bytes.empty(), None))"""
      case None if docs.nonEmpty =>
        s"""(RestJson1.encode_document(${entries(docs, "input")}), Some("application/json"))"""
      case None => "(Bytes.empty(), None)"
    val method = h.method.toLowerCase(java.util.Locale.ROOT).capitalize
    (labels ++ Vector(s"url = wire_url(endpoint, $path, $fixed, $query, $extra)",
      s"(body, media) = $body",
      s"Client.Request(method: Request.$method, url:, headers: wire_headers($all, media), body:)")).mkString("\n  ")

  private def request(op: Operation): String =
    val args = if op.input == Primitive.unit then "" else s", input: ${data(op.input)}"
    val body = if awsJson then
      val version = if protocol.endsWith("_0") then "Json10" else "Json11"
      val doc = if op.input == Primitive.unit then "Dynamic.object([])" else s"${codec(unit.byId(op.input), true)}(input)"
      s"""headers = AwsJson.headers(AwsJson.$version, "${unit.service.getName}", "${op.id.getName}", False)
         |  Client.Request(method: Request.Post, url: Http.join_endpoint(endpoint, "/"), headers:, body: RestJson1.encode_document($doc))""".stripMargin
    else restRequest(op, op.http.get)
    s"""fn request_${op.name}(endpoint: String$args) {
       |  $body
       |}""".stripMargin

  private def header(f: Field, name: String): String =
    val t = unit.byId(f.target)
    val mode = if t.kind != ShapeType.LIST then "single"
      else if unit.byId(t.fields.head.target).kind == ShapeType.TIMESTAMP then "dates" else "list"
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
    val document = if error then "Option.or_fail(document, InvalidWire)" else "RestJson1.parse_document(response.body)"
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
            case _ => document
          member(f, s"Some($raw)", "payload")
        case _ => throw SmithyBuildException(s"${b.member}: unexpected response binding ${b.location}")
    }
    val result = construct(t, args)
    if needsDoc then s"{ doc = $document\n      $result }" else result

  private def method(op: Operation): String =
    val (params, inputArg) = if op.input == Primitive.unit then ("resume", "") else ("input, resume", ", input")
    def failure(kind: String) =
      s"""fail $runtime(operation: "${op.id.getName}", kind: SmithyEmelaRuntime.$kind)"""
    val decode = failure("Decode(status: response.status)")
    val unknown = failure("UnknownServiceError(status: response.status, code: code)")
    val success = if op.output == Primitive.unit then "resume(())" else
      s"""output = ${response(op, op.output, false)} escape { _ -> $decode }
         |      resume(output)""".stripMargin
    val counts = op.errors.groupMapReduce(_.getName)(_ => 1)(_ + _)
    val cases = op.errors.filter(id => counts(id.getName) == 1).map { id =>
      val result = response(op, id, true)
      s"""        Some("${id.getName}") -> {
         |          modeled = $result escape { _ -> $decode }
         |          fail modeled
         |        }
         |""".stripMargin
    }.mkString
    val error = if cases.isEmpty then unknown else
      s"""code match {
         |$cases        _ -> $unknown
         |      }""".stripMargin
    s"""  suspend fn ${op.name}($params) {
       |    request = request_${op.name}(self.config.endpoint$inputArg) escape { _ -> ${failure("Input")} }
       |    client <- Client.Http
       |    response = client.send(request) escape { _ -> ${failure("Transport")} }
       |    if response.status >= 200 && response.status < 300 {
       |      $success
       |    } else {
       |      header = List.head(Client.header_values(response, "x-amzn-errortype"))
       |      document = Some(RestJson1.parse_document(response.body)) escape { _ -> None }
       |      code = RestJson1.error_code(header, document)
       |      $error
       |    }
       |  }""".stripMargin

  def render: String =
    val requests = unit.operations.map(request)
    val methods = unit.operations.map(method)
    val config = unit.config
    val handler =
      s"""pub type $config(endpoint: String)
         |
         |pub handler ${unit.client}(config: $config): ${unit.effect} {
         |  init(config: $config) { Self(config: config) }
         |
         |${methods.mkString("\n\n")}
         |}""".stripMargin
    "\n" + (Vector(resource("wire")) ++ functions.values ++ requests :+ handler).mkString("\n\n") + "\n"
