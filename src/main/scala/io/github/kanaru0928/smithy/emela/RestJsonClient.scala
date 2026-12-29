package io.github.kanaru0928.smithy.emela

import scala.collection.mutable
import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.knowledge.HttpBinding.Location
import software.amazon.smithy.model.shapes.{ShapeId, ShapeType}

private[emela] object RestJsonClient:
  def imports(unit: CompilationUnit): Vector[String] =
    val needsDynamic = unit.operations.exists { op =>
      op.output != Primitive.unit || op.errors.exists(id => unit.byId(id).fields.nonEmpty)
    }
    Vector("import Client", "import SmithyEmelaRuntime.Http",
      "import SmithyEmelaRuntime.Protocol.RestJson1", "import Std.Bytes",
      "import Std.Http.Request") ++
      Option.when(needsDynamic)("import Std.Dynamic")

  private def literal(value: String): String =
    "\"" + value.flatMap {
      case c @ ('\\' | '"' | '#') => "\\" + c
      case c if c.isControl => "\\u{" + c.toInt.toHexString + "}"
      case c => c.toString
    } + "\""

  def apply(unit: CompilationUnit, ref: String => String, runtime: String): String =
    val decoders = mutable.LinkedHashMap.empty[ShapeId, String]

    def unsupported(id: ShapeId, reason: String): Nothing =
      throw SmithyBuildException(s"$id: unsupported restJson1 $reason")

    def decoder(id: ShapeId): String =
      val t = unit.byId(id)
      val name = "decode_" + Names.snake(t.name)
      if !decoders.contains(id) then
        // Register before descending into recursive structures.
        decoders(id) = ""
        val args = t.fields.map { f =>
          if f.default.nonEmpty then unsupported(f.id, "default")
          val target = unit.byId(f.target)
          val read = target.kind match
            case ShapeType.STRUCTURE => decoder(target.id)
            case ShapeType.STRING if !target.declared => "Dynamic.string"
            case ShapeType.BOOLEAN if !target.declared => "Dynamic.bool"
            case ShapeType.INTEGER if !target.declared => "Dynamic.int"
            case _ => unsupported(f.id, s"document target ${target.id}")
          val fn = if f.optional then s"Dynamic.optional($read)" else read
          s"${f.name}: Dynamic.field(value, ${literal(f.wireName)}, $fn)"
        }
        val result = ref(t.name)
        val constructor = result + args.mkString("(", ", ", ")")
        val check = if args.isEmpty then "  _ = Dynamic.lookup(value, \"\")\n" else ""
        decoders(id) =
          s"""fn $name(value: Dynamic.Dynamic) -> $result fails Dynamic.DecodeError {
             |$check  $constructor
             |}""".stripMargin
      name

    def method(op: Operation): String =
      val http = op.http.get
      (http.response ++ http.errors.values.flatten).foreach { b =>
        if b.location != Location.DOCUMENT then unsupported(b.member, s"response ${b.location}")
      }
      val params = if op.input == Primitive.unit then "resume" else "input, resume"
      def failure(kind: String) =
        s"""fail $runtime(operation: "${op.id.getName}", kind: SmithyEmelaRuntime.$kind)"""
      val invalid = failure("Input")
      val decode = failure("Decode(status: response.status)")
      val unknown = failure("UnknownServiceError(status: response.status, code: code)")
      val parts = http.uri.split("\\?", 2)
      var path = literal(parts.head)
      val labels = http.request.zipWithIndex.map { (binding, index) =>
        if binding.location != Location.LABEL then unsupported(binding.member, s"request ${binding.location}")
        val f = unit.byId(op.input).fields.find(_.id == binding.member).get
        val target = unit.byId(f.target)
        if target.kind != ShapeType.STRING || target.declared then unsupported(f.id, "label target")
        if f.default.nonEmpty then unsupported(f.id, "label default")
        val greedy = path.contains(s"{${binding.name}+}")
        val kind = if greedy then "Greedy" else "Normal"
        val placeholder = "{" + binding.name + (if greedy then "+}" else "}")
        path = path.replace(placeholder, s"#{label$index}")
        val input = if f.optional then s"Option.or_fail(input.${f.name}, Http.InvalidLabel)" else s"input.${f.name}"
        s"    label$index = Http.encode_label($input, Http.$kind) escape { _ -> $invalid }\n"
      }.mkString
      val url = if parts.length == 1 then "base" else "\"#{base}?" + literal(parts(1)).tail
      val success = if op.output == Primitive.unit then "resume(())" else
        s"""output = ${decoder(op.output)}(RestJson1.parse_document(response.body)) escape { _ -> $decode }
           |      resume(output)""".stripMargin
      // A wire name shared by multiple modeled errors cannot identify a shape.
      val counts = op.errors.groupMapReduce(_.getName)(_ => 1)(_ + _)
      val cases = op.errors.filter(id => counts(id.getName) == 1).map { id =>
        val value = if unit.byId(id).fields.isEmpty then ref(unit.byId(id).name) else
          s"${decoder(id)}(Option.or_fail(document, RestJson1.InvalidDocument)) escape { _ -> $decode }"
        s"""        Some("${id.getName}") -> {
           |          modeled = $value
           |          fail modeled
           |        }
           |""".stripMargin
      }.mkString
      val error = if cases.isEmpty then unknown else
        s"""code match {
           |$cases        _ -> $unknown
           |      }""".stripMargin
      s"""  suspend fn ${op.name}($params) {
         |$labels    base = Http.join_endpoint(self.config.endpoint, $path) escape { _ -> $invalid }
         |    request = Client.Request(method: Request.${http.method.toLowerCase(java.util.Locale.ROOT).capitalize}, url: $url, headers: [], body: Bytes.empty())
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
    "\n" + (decoders.values.toVector :+ handler).mkString("\n\n") + "\n"
