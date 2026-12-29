package io.github.kanaru0928.smithy.emela

import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.knowledge.{HttpBinding, HttpBindingIndex, ServiceIndex}
import software.amazon.smithy.model.shapes.{OperationShape, ServiceShape, ShapeId}
import software.amazon.smithy.model.traits.{EndpointTrait, HttpTrait, StreamingTrait}

private[emela] case class Binding(member: ShapeId, location: HttpBinding.Location, name: String)

private[emela] case class HttpOperation(
    method: String,
    uri: String,
    code: Int,
    request: Vector[Binding],
    response: Vector[Binding],
    errors: Map[ShapeId, Vector[Binding]]
)

private[emela] object HttpOperation:
  private val methods = Set("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")

  private def bindings(raw: java.util.Map[String, HttpBinding]): Vector[Binding] =
    raw.values.asScala.toVector.sortBy(_.getMemberName).map { b =>
      Binding(b.getMember.getId, b.getLocation, b.getLocationName)
    }

  def resolve(model: Model, service: ServiceShape, op: OperationShape, errors: Vector[ShapeId],
      protocol: String, problems: Diagnostics): Option[HttpOperation] =
    val auth = ServiceIndex.of(model).getEffectiveAuthSchemes(service, op)
    if !auth.isEmpty then
      val ids = auth.keySet.asScala.map(_.toString).toVector.sorted.mkString(", ")
      problems.add(op.getId, s"unsupported authentication $ids, configure a compatible runtime")
    if op.hasTrait(EndpointTrait.ID) then
      problems.add(op.getId, "host rewriting is unsupported, remove @endpoint")
    (Vector(op.getInputShape, op.getOutputShape) ++ errors).foreach { id =>
      model.expectShape(id).members.asScala.foreach { m =>
        if m.getMemberTrait(model, classOf[StreamingTrait]).isPresent then
          problems.add(op.getId, s"streaming ${m.getId} is unsupported, use a buffered payload")
      }
    }
    if !Set("aws.protocols#restJson1", "aws.protocols#restXml")(protocol) then return None

    val http = op.getTrait(classOf[HttpTrait]).toScala
    if http.isEmpty then problems.add(op.getId, s"add @http for $protocol")
    http.map { h =>
      if !methods(h.getMethod) then
        problems.add(op.getId, s"unsupported method ${h.getMethod}, choose a supported HTTP method")
      val index = HttpBindingIndex.of(model)
      val request = bindings(index.getRequestBindings(op))
      val labels = request.filter(_.location == HttpBinding.Location.LABEL)
      labels.foreach { b =>
        if h.getUri.getLabel(b.name).isEmpty then
          problems.add(b.member, s"add a matching URI placeholder for HTTP label ${b.name}")
      }
      h.getUri.getLabels.asScala.foreach { label =>
        if !labels.exists(_.name == label.getContent) then
          problems.add(op.getId, s"add @httpLabel for ${label.getContent}")
      }
      HttpOperation(h.getMethod, h.getUri.toString, h.getCode, request,
        bindings(index.getResponseBindings(op)),
        errors.map(id => id -> bindings(index.getResponseBindings(id))).toMap)
    }
