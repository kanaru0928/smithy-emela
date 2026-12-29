package io.github.kanaru0928.smithy.emela

import software.amazon.smithy.model.Model
import software.amazon.smithy.model.node.ObjectNode
import software.amazon.smithy.model.shapes.{OperationShape, ServiceShape, ShapeId}
import software.amazon.smithy.model.traits.HttpBearerAuthTrait

/** Loaded for each plugin execution. A provider claims only services it can extend. */
private[emela] trait ClientExtensionProvider:
  def settings: Set[String]
  def create(model: Model, service: ServiceShape, operations: Vector[OperationShape],
      protocols: Set[String], settings: ObjectNode, problems: Diagnostics): Option[ClientExtension]

private[emela] trait ClientExtension:
  def pomeManifest(protocol: String): Option[String] = None
  def flexibleNames: Boolean = false
  def automaticProtocol: Boolean = false
  def handlesHttpTraits: Boolean = false
  def supportedProtocols: Set[String] = Set("aws.protocols#restJson1", "smithy.protocols#rpcv2Cbor")
  def usesHttpBindings(protocol: String): Boolean = protocol == "aws.protocols#restJson1"

  def bearer(id: ShapeId, auth: Set[ShapeId], problems: Diagnostics): Boolean =
    val enabled = auth == Set(HttpBearerAuthTrait.ID)
    if auth.nonEmpty && !enabled then
      val ids = auth.toVector.map(_.toString).sorted.mkString(", ")
      problems.add(id, s"unsupported authentication $ids, configure a compatible runtime")
    enabled

  def httpClient(unit: CompilationUnit, ref: String => String, runtime: String): HttpClient =
    new HttpClient(unit, ref, runtime)

private[emela] object ClientExtension:
  val default: ClientExtension = new ClientExtension {}
