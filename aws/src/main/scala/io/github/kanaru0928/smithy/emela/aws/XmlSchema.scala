package io.github.kanaru0928.smithy.emela.aws

import io.github.kanaru0928.smithy.emela.*
import scala.collection.mutable
import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.shapes.{ShapeId, ShapeType}

private[emela] case class XmlInfo(
    name: Option[String],
    namespace: Option[String],
    attribute: Boolean,
    flat: Boolean,
    ec2Name: Option[String]
)

private[emela] final class XmlSchema(unit: CompilationUnit, aws: AwsClientExtension):
  import WireCodec.literal
  import ShapeType.*
  val definitions = mutable.LinkedHashMap.empty[String, String]

  def root(id: ShapeId): String =
    val info = aws.xml(id)
    val ns = info.namespace.orElse(aws.namespace).getOrElse("")
    s"XmlEmela.Name(${literal(ns)}, ${literal(info.name.getOrElse(id.getName))})"

  def shape(id: ShapeId, ec2: Boolean = false): String =
    if id == Primitive.unit then return "|| RecordFields([])"
    val t = unit.byId(id)
    def field(f: Field): String =
      val info = aws.xml(f.id)
      val key = f.id.getMember.get
      val base = info.name.getOrElse(key)
      val local = if ec2 then info.ec2Name.getOrElse(base.capitalize)
        else if info.flat && unit.byId.get(f.target).exists(_.kind == LIST) then
          aws.xml(unit.byId(f.target).fields.head.id).name.getOrElse(base)
        else base
      val uri = info.namespace.map(v => s"Some(${literal(v)})").getOrElse("None")
      val attr = info.attribute.toString.capitalize
      val flat = info.flat.toString.capitalize
      s"XmlField(${literal(key)}, ${literal(local)}, $uri, $attr, $flat, ${shape(f.target, ec2)})"
    t.kind match
      case STRUCTURE | UNION | LIST | MAP =>
        val name = (if ec2 then "ec2_" else "xml_shape_") + Names.snake(t.name)
        if !definitions.contains(name) then
          definitions(name) = ""
          val body = t.kind match
            case LIST => s"SequenceField(${field(t.fields.head)})"
            case MAP if ec2 => throw SmithyBuildException(s"$id: EC2 Query input cannot contain a map")
            case MAP => t.fields.sortBy(_.id.getMember.get).map(field).mkString("DictionaryFields(", ", ", ")")
            case _ =>
              val kind = if t.kind == UNION then "ChoiceFields" else "RecordFields"
              t.fields.map(field).mkString(s"$kind([\n    ", ",\n    ", "\n  ])")
          definitions(name) = s"fn $name() -> XmlShape {\n  $body\n}"
        name
      case INTEGER | LONG | BYTE | SHORT | INT_ENUM => "|| ScalarNumber"
      case FLOAT | DOUBLE => "|| ScalarFloat"
      case BOOLEAN => "|| ScalarBool"
      case DOCUMENT => throw SmithyBuildException(s"$id: XML cannot represent a document")
      case _ => "|| ScalarText"
