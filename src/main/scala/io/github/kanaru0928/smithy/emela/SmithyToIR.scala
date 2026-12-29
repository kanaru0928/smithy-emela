package io.github.kanaru0928.smithy.emela

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.Try
import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.knowledge.{EventStreamIndex, NullableIndex, ServiceIndex, TopDownIndex}
import software.amazon.smithy.model.node.{Node, ObjectNode}
import software.amazon.smithy.model.shapes.*
import software.amazon.smithy.model.traits.*

private[emela] final class Diagnostics:
  private val messages = mutable.SortedSet.empty[String]
  def add(target: Any, message: String): Unit = messages += s"$target: $message"
  def validate(): Unit =
    if messages.nonEmpty then throw SmithyBuildException(messages.mkString("\n"))

private[emela] object SmithyToIR:
  // Operations verified against the endpoint rules supported by AwsRuntime.
  private val signedOperations = Map(
    "com.amazonaws.lambda#AWSGirApiService" -> ("GetFunction", "lambda"),
    "com.amazonaws.s3#AmazonS3" -> ("ListObjectsV2", "s3"),
    "com.amazonaws.dynamodb#DynamoDB_20120810" -> ("GetItem", "dynamodb"),
    "com.amazonaws.secretsmanager#secretsmanager" -> ("GetSecretValue", "secretsmanager"),
    "com.amazonaws.sts#AWSSecurityTokenServiceV20110615" -> ("GetCallerIdentity", "sts"),
    "com.amazonaws.ec2#AmazonEC2" -> ("DescribeInstances", "ec2"),
    "com.amazonaws.cloudwatch#GraniteServiceVersion20100801" -> ("ListMetrics", "monitoring")
  )
  private val sigV4Id = ShapeId.from("aws.auth#sigv4")
  private val sigV4aId = ShapeId.from("aws.auth#sigv4a")

  private val protocols = Set(
    "aws.protocols#restJson1", "aws.protocols#restXml", "aws.protocols#awsJson1_0",
    "aws.protocols#awsJson1_1", "aws.protocols#awsQuery", "aws.protocols#ec2Query",
    "smithy.protocols#rpcv2Cbor"
  )

  def apply(model: Model, settings: ObjectNode): CompilationUnit =
    val problems = Diagnostics()
    val awsSdk = settings.getMember("awsSdk").toScala.exists { node =>
      if !node.isBooleanNode then problems.add("awsSdk", "provide a boolean")
      node.asBooleanNode.toScala.exists(_.getValue)
    }
    val stringOptions = settings.getStringMap.asScala.toMap -- Set("operations", "awsSdk")
    val options = stringOptions.flatMap { (key, node) =>
      if !Set("service", "module", "protocol")(key) then
        problems.add(key, "unknown setting, use service, module, operations, protocol or awsSdk")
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
    val protocol = options.get("protocol").orElse {
      if awsSdk then declared.find(protocols) else declared.headOption
    }
    if awsSdk && protocol.isEmpty then
      problems.add(id, s"no supported protocol among ${declared.mkString(", ")}, specify a service protocol")
    if !awsSdk && declared.size > 1 && !options.contains("protocol") then
      problems.add(id, s"select one protocol from ${declared.mkString(", ")}")
    protocol.foreach { p =>
      if !protocols(p) || (declared.nonEmpty && !declared.contains(p)) then
        problems.add(id, s"unsupported or undeclared protocol $p, select a supported service protocol")
    }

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
    lazy val signingName = service.findTrait(sigV4Id).toScala.flatMap(
      _.toNode.expectObjectNode().getStringMember("name").toScala.map(_.getValue).filterNot(_.isBlank))
    val eventStreams = Option.when(awsSdk)(EventStreamIndex.of(model))
    def contextParams(op: OperationShape, traitId: String, key: String): Vector[(String, String)] =
      if !awsSdk then Vector.empty
      else op.findTrait(traitId).toScala.toVector.flatMap { t =>
        t.toNode.expectObjectNode().getStringMap.asScala.toVector.sortBy(_._1).map { (name, entry) =>
          val value = entry.expectObjectNode().expectMember(key)
          name -> value.asStringNode.toScala.map(_.getValue).getOrElse(Node.printJson(value))
        }
      }

    val operations = ops.map { op =>
      val errors = op.getErrors(service).asScala.toVector.distinct.sortBy(_.toString)
      val auth = ServiceIndex.of(model).getEffectiveAuthSchemes(service, op).keySet.asScala.toSet
      val sigV4 = protocol.isDefined && auth(sigV4Id) && (awsSdk || auth.size == 1 ||
        (id.getNamespace == "com.amazonaws.sts" && auth == Set(sigV4Id, sigV4aId)))
      val bearer = !sigV4 && auth(HttpBearerAuthTrait.ID) && (awsSdk || auth.size == 1)
      val unsigned = op.hasTrait("aws.auth#unsignedPayload")
      if sigV4 then
        if awsSdk then
          if signingName.isEmpty then problems.add(op.getId, "provide a SigV4 signing name")
        else
          val supported = signedOperations.get(id.toString).exists { (operation, name) =>
            op.getId == ShapeId.fromParts(id.getNamespace, operation) && signingName.contains(name)
          }
          if !supported || unsigned then
            problems.add(op.getId, "unsupported SigV4 endpoint or signing requirements")
      else if protocol.isDefined && auth.nonEmpty && !bearer then
        val ids = auth.toVector.map(_.toString).sorted.mkString(", ")
        problems.add(op.getId, s"unsupported authentication $ids, configure a compatible runtime")
      Operation(op.getId, Names.value(service.getContextualName(op)), op.getInputShape,
        op.getOutputShape, errors, bearer, sigV4,
        protocol.flatMap(HttpOperation.resolve(model, op, errors, _, problems, awsSdk)),
        op.getTrait(classOf[EndpointTrait]).toScala.map(_.getHostPrefix.toString),
        unsignedPayload = awsSdk && unsigned,
        checksumRequired = awsSdk && (op.hasTrait(HttpChecksumRequiredTrait.ID) ||
          op.findTrait("aws.protocols#httpChecksum").toScala.exists(
            _.toNode.expectObjectNode().getBooleanMemberOrDefault("requestChecksumRequired"))),
        eventStream = eventStreams.exists(index => index.getInputInfo(op).isPresent || index.getOutputInfo(op).isPresent),
        staticContextParams = contextParams(op, "smithy.rules#staticContextParams", "value"),
        operationContextParams = contextParams(op, "smithy.rules#operationContextParams", "path"))
    }

    if !awsSdk && operations.exists(_.sigV4) then
      operations.filterNot(_.sigV4).foreach(op =>
        problems.add(op.id, "select SigV4 operations separately from other authentication schemes"))

    def xml(s: Shape): XmlInfo = XmlInfo(
      s.getTrait(classOf[XmlNameTrait]).toScala.map(_.getValue),
      s.getMemberTrait(model, classOf[XmlNamespaceTrait]).toScala.map(_.getUri),
      s.hasTrait(XmlAttributeTrait.ID), s.hasTrait(XmlFlattenedTrait.ID),
      s.findTrait("aws.protocols#ec2QueryName").toScala.map(_.toNode.expectStringNode().getValue)
    )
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
        member.getMemberTrait(model, classOf[TimestampFormatTrait]).toScala.map(_.getValue), xml(member),
        member.findTrait("smithy.rules#contextParam").toScala.filter(_ => awsSdk).map(
          _.toNode.expectObjectNode().expectStringMember("name").getValue))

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
          shape.hasTrait(ErrorTrait.ID), xml(shape),
          shape.findTrait("aws.protocols#awsQueryError").toScala.flatMap(
            _.toNode.expectObjectNode().getStringMember("code").toScala.map(_.getValue)))
    problems.validate()
    val effect = if Names.validType(id.getName) then id.getName else Names.typeName(id.getName)
    CompilationUnit(id, module.get, effect, operations, types.result().sortBy(_.id.toString), protocol,
      service.getVersion, xml(service).namespace,
      service.findTrait("aws.protocols#restXml").toScala.exists(
        _.toNode.expectObjectNode().getBooleanMemberOrDefault("noErrorWrapping")),
      service.hasTrait("aws.protocols#awsQueryCompatible"), if awsSdk then signingName else None,
      service.findTrait("smithy.rules#endpointRuleSet").toScala.filter(_ => awsSdk).map(t => Node.printJson(t.toNode)),
      awsSdk)
