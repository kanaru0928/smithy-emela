package io.github.kanaru0928.smithy.emela

import scala.collection.mutable
import software.amazon.smithy.model.node.Node
import software.amazon.smithy.model.shapes.{ShapeId, ShapeType}

private[emela] object WireCodec:
  def literal(value: String): String =
    "\"" + value.flatMap {
      case c @ ('\\' | '"' | '#') => "\\" + c
      case c if c.isControl => "\\u{" + c.toInt.toHexString + "}"
      case c => c.toString
    } + "\""

  def resource(name: String): String =
    scala.util.Using.resource(scala.io.Source.fromResource(s"emela/$name.emel"))(_.mkString.trim)

private[emela] final class WireCodec(unit: CompilationUnit, ref: String => String):
  import ShapeType.*
  import WireCodec.*
  val functions = mutable.LinkedHashMap.empty[String, String]
  val protocol = unit.protocol.get.split("#").last
  val xml = Set("restXml", "awsQuery", "ec2Query")(protocol)
  val cbor = protocol == "rpcv2Cbor"
  val restJson = protocol == "restJson1"
  def key(f: Field): String = if restJson then f.wireName else f.id.getMember.get
  def data(id: ShapeId): String = ref(unit.byId(id).name)

  private def checked(t: DataType, v: String) = t.kind match
    case BYTE => s"checked_integer($v, -128, 127)"
    case SHORT => s"checked_integer($v, -32768, 32767)"
    case _ => v

  private def format(f: Field, context: String) =
    f.timestamp.getOrElse(if xml && context == "epoch-seconds" then "date-time" else context) match
      case "http-date" => "HttpDate"
      case "epoch-seconds" => "EpochSeconds"
      case _ => "DateTime"

  def entries(fields: Vector[Field], value: String): String =
    val pairs = fields.map { f =>
      val k = literal(key(f))
      val v = s"$value.${f.name}"
      if f.optional then s"Option.map($v, |item| ($k, ${encode(f, "item")}))"
      else s"Some(($k, ${encode(f, v)}))"
    }
    if pairs.isEmpty then "Dynamic.object([])"
    else pairs.mkString("Dynamic.object(List.filter_map([\n    ", ",\n    ", "\n  ], |pair| pair))")

  private def element(t: DataType) = t.fields.find(_.id.getMember.get != "key").get

  def encode(f: Field, value: String, context: String = "epoch-seconds"): String =
    val t = unit.byId(f.target)
    val v = if t.declared then s"$value.value" else value
    t.kind match
      case STRING => s"Dynamic.Text($v)"
      case BOOLEAN => s"Dynamic.Bool($v)"
      case BYTE | SHORT | INTEGER => s"Dynamic.Number(Number.from_int(${checked(t, v)}))"
      case LONG => s"Dynamic.Number(Number.from_int64($v))"
      case FLOAT if cbor => s"cbor_leaf(CborEmela.Single($v))"
      case DOUBLE if cbor => s"cbor_leaf(CborEmela.Double($v))"
      case BLOB if cbor => s"cbor_leaf(CborEmela.Binary($v))"
      case TIMESTAMP if cbor => s"cbor_leaf(RpcV2Cbor.timestamp($v))"
      case FLOAT | DOUBLE => s"Scalar.encode_float($v)"
      case DOCUMENT => v
      case BLOB => if context == "payload" then s"Dynamic.Binary($v)" else s"Dynamic.Text(Bytes.to_base64($v))"
      case TIMESTAMP =>
        val fmt = format(f, context)
        val text = s"Scalar.format_timestamp($v, Scalar.$fmt)"
        if fmt == "EpochSeconds" then s"Dynamic.Number(Number.parse($text))" else s"Dynamic.Text($text)"
      case LIST | MAP =>
        val e = element(t)
        val item = if e.optional then s"Option.or(Option.map(x, |y| ${encode(e, "y", context)}), Dynamic.Null)"
          else encode(e, "x", context)
        if t.kind == LIST then s"Dynamic.Items(List.map($value, |x| $item))"
        else s"Dynamic.Fields(Map.map_values($value, |x| $item))"
      case _ => s"${codec(t, true)}($value)"

  def decode(f: Field, value: String, context: String = "epoch-seconds"): String =
    val t = unit.byId(f.target)
    val text = s"Dynamic.string($value)"
    val v = t.kind match
      case STRING => text
      case BOOLEAN => s"Dynamic.bool($value)"
      case BYTE | SHORT | INTEGER => checked(t, s"Dynamic.int($value)")
      case LONG => s"Dynamic.int64($value)"
      case FLOAT | DOUBLE if cbor => s"cbor_float($value)"
      case BLOB if cbor => s"cbor_blob($value)"
      case TIMESTAMP if cbor => s"RpcV2Cbor.read_timestamp(cbor_value($value))"
      case FLOAT | DOUBLE => s"Scalar.decode_float($value)"
      case DOCUMENT => value
      case BLOB =>
        if context == "payload" then s"Dynamic.bytes($value)"
        else s"Option.or_fail(Bytes.from_base64($text), InvalidWire)"
      case TIMESTAMP =>
        val fmt = format(f, context)
        val raw = if fmt == "EpochSeconds" && context != "http-date" && !xml then s"epoch_text($value)" else text
        s"Scalar.parse_timestamp($raw, Scalar.$fmt)"
      case LIST | MAP =>
        val e = element(t)
        val item = if e.optional then s"x match { Dynamic.Null -> None\n _ -> Some(${decode(e, "x", context)}) }"
          else decode(e, "x", context)
        if t.kind == LIST then s"List.map(wire_items($value), |x| $item)"
        else s"Map.map_values(wire_fields($value), |x| $item)"
      case _ => return s"${codec(t, false)}($value)"
    if t.declared then s"${data(t.id)}(value: $v)" else v

  def member(f: Field, option: String, context: String = "epoch-seconds"): String =
    val target = unit.byId(f.target)
    val present = if target.kind == DOCUMENT then option else s"without_null($option)"
    val fallback = f.default.filterNot(_.isNullNode).map(n => s"Json.parse(${literal(Node.printJson(n))})")
    val value = fallback match
      case Some(default) => s"Some(Option.or($present, $default))"
      case None => present
    val read = if f.optional then s"Option.map($value, |item| ${decode(f, "item", context)})"
      else decode(f, s"Option.or_fail($value, InvalidWire)", context)
    s"${f.name}: $read"

  def construct(t: DataType, fields: Vector[String]): String =
    if t.error && fields.isEmpty then data(t.id)
    else data(t.id) + fields.mkString("(\n    ", ",\n    ", "\n  )")

  private def variant(t: DataType, name: String) = s"${unit.typeModule}.${t.name}.$name"

  private def enumBody(t: DataType, writing: Boolean): String =
    val int = t.kind == INT_ENUM
    val selector = if writing then "value" else if int then checked(t, "Dynamic.int(value)") else "Dynamic.string(value)"
    def wrap(x: String) = if int then s"Dynamic.Number(Number.from_int(${checked(t, x)}))" else s"Dynamic.Text($x)"
    val arms = t.fields.map { f =>
      val raw = f.enumValue.get match
        case s: String => literal(s)
        case n: Int => n.toString
      val tag = variant(t, f.name)
      if writing then s"$tag -> ${wrap(raw)}" else s"$raw -> $tag"
    }
    val unknown = variant(t, t.unknown)
    val other = if writing then s"$unknown(raw) -> ${wrap("raw")}" else s"raw -> $unknown(raw)"
    (arms :+ other).mkString(s"$selector match {\n    ", "\n    ", "\n  }")

  private def unionBody(t: DataType, writing: Boolean): String =
    val arms = t.fields.map { f =>
      val k = literal(key(f))
      val tag = variant(t, f.name)
      if f.target == Primitive.unit then
        if writing then s"$tag -> Dynamic.object([($k, Dynamic.object([]))])"
        else s"($k, Dynamic.Fields(empty)) where Map.is_empty(empty) -> $tag\n    ($k, _) -> fail InvalidWire"
      else if writing then s"$tag(item) -> Dynamic.object([($k, ${encode(f, "item")})])"
      else s"($k, item) -> $tag(${decode(f, "item")})"
    }
    val unknown = variant(t, t.unknown)
    val other = if writing && cbor then s"$unknown(tag, item) -> Dynamic.object([(tag, cbor_read(cbor_value(item)))])"
      else if cbor then s"(tag, item) -> $unknown(tag, cbor_leaf(cbor_write(item)))"
      else if writing then s"$unknown(tag, item) -> Dynamic.object([(tag, item)])"
      else s"(tag, item) -> $unknown(tag, item)"
    val selector = if writing then "value" else "wire_variant(value)"
    (arms :+ other).mkString(s"$selector match {\n    ", "\n    ", "\n  }")

  private def mayFail(id: ShapeId): Boolean =
    if id == Primitive.unit then false
    else
      val target = unit.byId(id)
      target.kind match
        case LIST | MAP => mayFail(element(target).target)
        case FLOAT | DOUBLE | BLOB if cbor => true
        case BYTE | SHORT | TIMESTAMP | STRUCTURE | UNION => true
        case _ => false

  def codec(t: DataType, writing: Boolean): String =
    val name = (if writing then "encode_" else "decode_") + Names.snake(t.name)
    if !functions.contains(name) then
      // Reserve the name before following recursive member references.
      functions(name) = ""
      val body = t.kind match
        case UNION => unionBody(t, writing)
        case ENUM | INT_ENUM => enumBody(t, writing)
        case _ if writing => entries(t.fields, "value")
        case _ => construct(t, t.fields.map(f => member(f, s"wire_key(value, ${literal(key(f))})")))
      val (from, to) = if writing then (data(t.id), "Dynamic.Dynamic") else ("Dynamic.Dynamic", data(t.id))
      val needsEscape =
        if !writing then t.kind != STRUCTURE || t.fields.nonEmpty
        else if t.kind == ENUM || t.kind == INT_ENUM then false
        else (cbor && t.kind == UNION) || t.fields.exists(f => mayFail(f.target))
      val expression = if needsEscape then s"{ $body } escape { _ -> fail InvalidWire }" else body
      functions(name) = s"""fn $name(value: $from) -> $to fails InvalidWire {
                           |  $expression
                           |}""".stripMargin
    name
