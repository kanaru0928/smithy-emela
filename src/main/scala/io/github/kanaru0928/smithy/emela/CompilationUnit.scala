package io.github.kanaru0928.smithy.emela

import software.amazon.smithy.model.SourceLocation
import software.amazon.smithy.model.node.Node
import software.amazon.smithy.model.shapes.{ShapeId, ShapeType}
import software.amazon.smithy.model.traits.UnitTypeTrait

private[emela] case class Field(
    id: ShapeId,
    name: String,
    wireName: String,
    target: ShapeId,
    optional: Boolean,
    default: Option[Node],
    enumValue: Option[String | Int],
    source: SourceLocation,
    timestamp: Option[String],
    xml: XmlInfo,
    contextParam: Option[String] = None
)

private[emela] case class DataType(
    id: ShapeId,
    name: String,
    kind: ShapeType,
    fields: Vector[Field],
    error: Boolean,
    xml: XmlInfo,
    queryError: Option[String],
    unknown: String = "Unknown"
):
  def declared: Boolean =
    kind != ShapeType.LIST && kind != ShapeType.MAP && id.getNamespace != "smithy.api" &&
      !Primitive.names.get(kind).contains(name)

private[emela] case class Operation(
    id: ShapeId,
    name: String,
    input: ShapeId,
    output: ShapeId,
    errors: Vector[ShapeId],
    bearer: Boolean,
    sigV4: Boolean,
    http: Option[HttpOperation],
    hostPrefix: Option[String] = None,
    unsignedPayload: Boolean = false,
    checksumRequired: Boolean = false,
    eventStream: Boolean = false,
    staticContextParams: Vector[(String, String)] = Vector.empty,
    operationContextParams: Vector[(String, String)] = Vector.empty
):
  def references: Vector[ShapeId] = Vector(input, output) ++ errors

private[emela] case class CompilationUnit(
    service: ShapeId,
    module: String,
    effect: String,
    operations: Vector[Operation],
    types: Vector[DataType],
    protocol: Option[String],
    version: String,
    namespace: Option[String],
    noWrapping: Boolean,
    queryCompatible: Boolean,
    signingName: Option[String] = None,
    endpointRules: Option[String] = None,
    awsSdk: Boolean = false
):
  def sigV4 = operations.exists(_.sigV4)
  def bearer = operations.exists(_.bearer)
  lazy val byId = types.map(t => t.id -> t).toMap
  def declarations = types.filter(_.declared)
  def typeModule = Names.pascal(module) + "Types"
  def client = effect + "Client"
  def config = client + "Config"

private[emela] object Primitive:
  import ShapeType.*
  val unit = UnitTypeTrait.UNIT
  val names = Map(
    BOOLEAN -> "Bool", STRING -> "String", BYTE -> "Int", SHORT -> "Int",
    INTEGER -> "Int", LONG -> "Int64", FLOAT -> "Float", DOUBLE -> "Float",
    BLOB -> "Bytes", TIMESTAMP -> "Instant", DOCUMENT -> "Dynamic"
  )
