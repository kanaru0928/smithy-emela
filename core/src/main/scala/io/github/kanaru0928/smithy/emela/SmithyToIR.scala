package io.github.kanaru0928.smithy.emela

import java.util.ServiceLoader
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.Try
import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.knowledge.{NullableIndex, ServiceIndex, TopDownIndex}
import software.amazon.smithy.model.node.ObjectNode
import software.amazon.smithy.model.shapes.*
import software.amazon.smithy.model.traits.*

private[emela] final class Diagnostics:
  private val messages = mutable.SortedSet.empty[String]
  def add(target: Any, message: String): Unit = messages += s"$target: $message"
  def validate(): Unit =
    if messages.nonEmpty then throw SmithyBuildException(messages.mkString("\n"))

private[emela] object SmithyToIR:
  def apply(model: Model, settings: ObjectNode, loader: ClassLoader = getClass.getClassLoader): CompilationUnit =
    val problems = Diagnostics()
    val providers = ServiceLoader.load(classOf[ClientExtensionProvider], loader).iterator.asScala.toVector
    val extensionKeys = providers.flatMap(_.settings).toSet
    val stringOptions = settings.getStringMap.asScala.toMap -- (extensionKeys + "operations")
    val options = stringOptions.flatMap { (key, node) =>
      if !Set("service", "module", "protocol")(key) then
        problems.add(key, "unknown setting, use service, module, operations, protocol or install the required extension")
        None
      else
        val value = node.asStringNode.toScala.map(_.getValue).filterNot(_.isBlank)
        if value.isEmpty then problems.add(key, "provide a non-empty string")
        value.map(key -> _)
    }.toMap

    val selected = options.get("service").flatMap { raw =>
      Try(ShapeId.from(raw)).toOption.flatMap(model.getShape(_).toScala)
        .flatMap(_.asServiceShape.toScala)
    }
    if selected.isEmpty then
      problems.add("service", s"expected an existing service ID (namespace#Name), got ${options.getOrElse("service", "<missing>")}")
    val module = options.get("module").orElse(selected.map(s => Names.snake(s.getId.getName)))
    module.filterNot(Names.validModule).foreach { name =>
      problems.add("module", s"invalid or reserved '$name', specify a non-reserved snake_case module")
    }
    problems.validate()
    val service = selected.get
    val id = service.getId
    val declared = ServiceIndex.of(model).getProtocols(service).keySet.asScala.toVector.map(_.toString).sorted
    val available = TopDownIndex.of(model).getContainedOperations(service).asScala.toVector.sortBy(_.getId.toString)
    val ops = settings.getMember("operations").toScala match
      case None => available
      case Some(node) =>
        val ids = available.map(_.getId.toString).toSet
        val requested = mutable.Set.empty[String]
        val entries = node.asArrayNode.toScala.toVector.flatMap(_.getElements.asScala)
        if entries.isEmpty then problems.add("operations", "provide a non-empty array of operation IDs")
        entries.zipWithIndex.foreach { (entry, index) =>
          val key = s"operations[$index]"
          entry.asStringNode.toScala.map(_.getValue) match
            case Some(value) if !ids(value) => problems.add(key, s"$value is not an operation of $id")
            case Some(value) =>
              if !requested.add(value) then problems.add(key, s"duplicate $value")
            case None => problems.add(key, "expected an operation ID string")
        }
        problems.validate()
        available.filter(op => requested(op.getId.toString))
    if ops.isEmpty then problems.add(id, "add an operation, Emela effects cannot be empty")

    val candidates = declared.toSet ++ options.get("protocol")
    val extensions = providers.flatMap(_.create(model, service, ops, candidates, settings, problems))
    if extensions.size > 1 then problems.add(id, "multiple client extensions matched this service")
    val extension = extensions.headOption.getOrElse(ClientExtension.default)
    val protocol = options.get("protocol").orElse {
      if extension.automaticProtocol then declared.find(extension.supportedProtocols) else declared.headOption
    }
    if extension.automaticProtocol && protocol.isEmpty then
      problems.add(id, s"no supported protocol among ${declared.mkString(", ")}, specify a service protocol")
    if !extension.automaticProtocol && declared.size > 1 && !options.contains("protocol") then
      problems.add(id, s"select one protocol from ${declared.mkString(", ")}")
    protocol.foreach { p =>
      if !extension.supportedProtocols(p) || (declared.nonEmpty && !declared.contains(p)) then
        problems.add(id, s"unsupported or undeclared protocol $p, select a supported service protocol")
    }

    val operations = ops.map { op =>
      val errors = op.getErrors(service).asScala.toVector.distinct.sortBy(_.toString)
      val auth = ServiceIndex.of(model).getEffectiveAuthSchemes(service, op).keySet.asScala.toSet
      val bearer = protocol.isDefined && extension.bearer(op.getId, auth, problems)
      Operation(op.getId, Names.value(service.getContextualName(op)), op.getInputShape,
        op.getOutputShape, errors, bearer,
        protocol.flatMap(HttpOperation.resolve(model, op, errors, _, problems, extension)))
    }

    val nullable = NullableIndex.of(model)
    def field(shape: Shape, member: MemberShape): Field =
      val raw = member.getMemberName
      val value = shape match
        case e: IntEnumShape => Some(e.getEnumValues.get(raw).intValue)
        case e: EnumShape => Some(e.getEnumValues.get(raw))
        case _ => None
      val variant = shape.isUnionShape || value.nonEmpty
      Field(member.getId, if variant then Names.typeName(raw) else Names.value(raw),
        member.getTrait(classOf[JsonNameTrait]).toScala.map(_.getValue).getOrElse(raw),
        member.getTarget, value.isEmpty && nullable.isMemberNullable(member, NullableIndex.CheckMode.CLIENT),
        member.getTrait(classOf[DefaultTrait]).toScala.map(_.toNode), value, member.getSourceLocation,
        member.getMemberTrait(model, classOf[TimestampFormatTrait]).toScala.map(_.getValue))

    val seen = mutable.Set(Primitive.unit)
    val queue = mutable.Queue.from(operations.flatMap(_.references))
    val types = Vector.newBuilder[DataType]
    while queue.nonEmpty do
      val target = queue.dequeue()
      if seen.add(target) then
        val shape = model.expectShape(target)
        val kind = shape.getType
        import ShapeType.*
        if !Primitive.names.contains(kind) && !Set(STRUCTURE, UNION, ENUM, INT_ENUM, LIST, MAP)(kind) then
          problems.add(target, s"unsupported $kind, use a supported data type")
        if shape.isMapShape && !model.expectShape(shape.asMapShape.get.getKey.getTarget).isStringShape then
          problems.add(target, "use a string map key")
        val fields = shape.members.asScala.toVector.map(field(shape, _))
        fields.filter(_.enumValue.isEmpty).foreach(f => queue.enqueue(f.target))
        types += DataType(target, Names.typeName(service.getContextualName(target)), kind, fields,
          shape.hasTrait(ErrorTrait.ID))
    problems.validate()
    val effect = if Names.validType(id.getName) then id.getName else Names.typeName(id.getName)
    CompilationUnit(id, module.get, effect, operations, types.result().sortBy(_.id.toString), protocol,
      service.getVersion, extension)
