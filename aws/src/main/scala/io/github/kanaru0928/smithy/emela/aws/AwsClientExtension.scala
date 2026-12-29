package io.github.kanaru0928.smithy.emela.aws

import io.github.kanaru0928.smithy.emela.*
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.knowledge.{EventStreamIndex, ServiceIndex}
import software.amazon.smithy.model.node.{Node, ObjectNode}
import software.amazon.smithy.model.shapes.{OperationShape, ServiceShape, ShapeId}
import software.amazon.smithy.model.traits.*

private[emela] final class AwsClientExtensionProvider extends ClientExtensionProvider:
  override val settings = Set("awsSdk", "pomeService")

  override def create(model: Model, service: ServiceShape, operations: Vector[OperationShape],
      protocols: Set[String], settings: ObjectNode, problems: Diagnostics): Option[ClientExtension] =
    val sdk = settings.getMember("awsSdk").toScala.exists { node =>
      if !node.isBooleanNode then problems.add("awsSdk", "provide a boolean")
      node.asBooleanNode.toScala.exists(_.getValue)
    }
    val pomeService = settings.getMember("pomeService").toScala.flatMap { node =>
      if !sdk then problems.add("pomeService", "requires awsSdk: true")
      val name = node.asStringNode.toScala.map(_.getValue)
        .filter(s => s.length >= 2 && s.matches("[a-z0-9]+(-[a-z0-9]+)*"))
      if name.isEmpty then problems.add("pomeService", "expected a lowercase AWS model filename without .json")
      name
    }
    val required = protocols.exists(AwsClientExtension.protocols) ||
      service.hasTrait(AwsClientExtension.sigV4Id) || service.hasTrait("aws.protocols#awsQueryCompatible")
    Option.when(sdk || (protocols.nonEmpty && required)) {
      new AwsClientExtension(model, service, operations, sdk, pomeService, problems)
    }

private[emela] case class AwsOperation(
    sigV4: Boolean,
    hostPrefix: Option[String],
    unsignedPayload: Boolean,
    checksumRequired: Boolean,
    eventStream: Boolean,
    staticContextParams: Vector[(String, String)],
    operationContextParams: Vector[(String, String)]
)

private object AwsClientExtension:
  val protocols = Set("aws.protocols#restXml", "aws.protocols#awsJson1_0", "aws.protocols#awsJson1_1",
    "aws.protocols#awsQuery", "aws.protocols#ec2Query")
  val sigV4Id = ShapeId.from("aws.auth#sigv4")
  val sigV4aId = ShapeId.from("aws.auth#sigv4a")

  // Legacy mode must stay within the original runtime's endpoint support.
  val signedOperations = Map(
    "com.amazonaws.lambda#AWSGirApiService" -> ("GetFunction", "lambda"),
    "com.amazonaws.s3#AmazonS3" -> ("ListObjectsV2", "s3"),
    "com.amazonaws.dynamodb#DynamoDB_20120810" -> ("GetItem", "dynamodb"),
    "com.amazonaws.secretsmanager#secretsmanager" -> ("GetSecretValue", "secretsmanager"),
    "com.amazonaws.sts#AWSSecurityTokenServiceV20110615" -> ("GetCallerIdentity", "sts"),
    "com.amazonaws.ec2#AmazonEC2" -> ("DescribeInstances", "ec2"),
    "com.amazonaws.cloudwatch#GraniteServiceVersion20100801" -> ("ListMetrics", "monitoring")
  )

private[emela] final class AwsClientExtension(
    model: Model, service: ServiceShape, operations: Vector[OperationShape], val awsSdk: Boolean,
    pomeService: Option[String], problems: Diagnostics
) extends ClientExtension:
  import AwsClientExtension.*

  override def pomeManifest(protocol: String) = pomeService.map(AwsPome.manifest(_, protocol))
  override def flexibleNames = awsSdk
  override def automaticProtocol = awsSdk
  override def handlesHttpTraits = awsSdk
  override def supportedProtocols = super.supportedProtocols ++ protocols
  override def usesHttpBindings(protocol: String) = super.usesHttpBindings(protocol) || protocol == "aws.protocols#restXml"
  override def httpClient(unit: CompilationUnit, ref: String => String, runtime: String): HttpClient =
    new AwsHttpClient(unit, ref, runtime, this)

  val signingName = service.findTrait(sigV4Id).toScala.flatMap(
    _.toNode.expectObjectNode().getStringMember("name").toScala.map(_.getValue).filterNot(_.isBlank))
  val endpointRules = service.findTrait("smithy.rules#endpointRuleSet").toScala.filter(_ => awsSdk)
    .map(t => Node.printJson(t.toNode))
  val noWrapping = service.findTrait("aws.protocols#restXml").toScala.exists(
    _.toNode.expectObjectNode().getBooleanMemberOrDefault("noErrorWrapping"))
  val queryCompatible = service.hasTrait("aws.protocols#awsQueryCompatible")
  lazy val namespace = xml(service.getId).namespace

  def xml(id: ShapeId): XmlInfo =
    val s = model.expectShape(id)
    XmlInfo(
      s.getTrait(classOf[XmlNameTrait]).toScala.map(_.getValue),
      s.getMemberTrait(model, classOf[XmlNamespaceTrait]).toScala.map(_.getUri),
      s.hasTrait(XmlAttributeTrait.ID), s.hasTrait(XmlFlattenedTrait.ID),
      s.findTrait("aws.protocols#ec2QueryName").toScala.map(_.toNode.expectStringNode().getValue)
    )

  def queryError(id: ShapeId): Option[String] =
    model.expectShape(id).findTrait("aws.protocols#awsQueryError").toScala.flatMap(
      _.toNode.expectObjectNode().getStringMember("code").toScala.map(_.getValue))

  def contextParam(id: ShapeId): Option[String] =
    model.expectShape(id).findTrait("smithy.rules#contextParam").toScala.filter(_ => awsSdk).map(
      _.toNode.expectObjectNode().expectStringMember("name").getValue)

  private def contextParams(op: OperationShape, traitId: String, key: String): Vector[(String, String)] =
    if !awsSdk then Vector.empty
    else op.findTrait(traitId).toScala.toVector.flatMap { t =>
      t.toNode.expectObjectNode().getStringMap.asScala.toVector.sortBy(_._1).map { (name, entry) =>
        val value = entry.expectObjectNode().expectMember(key)
        name -> value.asStringNode.toScala.map(_.getValue).getOrElse(Node.printJson(value))
      }
    }

  private val eventStreams = Option.when(awsSdk)(EventStreamIndex.of(model))
  val operation: Map[ShapeId, AwsOperation] = operations.map { op =>
    val auth = ServiceIndex.of(model).getEffectiveAuthSchemes(service, op).keySet.asScala.toSet
    val id = service.getId
    val signed = auth(sigV4Id) && (awsSdk || auth.size == 1 ||
      (id.getNamespace == "com.amazonaws.sts" && auth == Set(sigV4Id, sigV4aId)))
    val unsigned = op.hasTrait("aws.auth#unsignedPayload")
    if signed then
      if awsSdk then
        if signingName.isEmpty then problems.add(op.getId, "provide a SigV4 signing name")
      else
        val supported = signedOperations.get(id.toString).exists { (operation, name) =>
          op.getId == ShapeId.fromParts(id.getNamespace, operation) && signingName.contains(name)
        }
        if !supported || unsigned then
          problems.add(op.getId, "unsupported SigV4 endpoint or signing requirements")
    op.getId -> AwsOperation(signed, op.getTrait(classOf[EndpointTrait]).toScala.map(_.getHostPrefix.toString),
      unsignedPayload = awsSdk && unsigned,
      checksumRequired = awsSdk && (op.hasTrait(HttpChecksumRequiredTrait.ID) ||
        op.findTrait("aws.protocols#httpChecksum").toScala.exists(
          _.toNode.expectObjectNode().getBooleanMemberOrDefault("requestChecksumRequired"))),
      eventStream = eventStreams.exists(index => index.getInputInfo(op).isPresent || index.getOutputInfo(op).isPresent),
      staticContextParams = contextParams(op, "smithy.rules#staticContextParams", "value"),
      operationContextParams = contextParams(op, "smithy.rules#operationContextParams", "path"))
  }.toMap

  val sigV4 = operation.values.exists(_.sigV4)
  if !awsSdk && sigV4 then
    operation.foreach { (id, op) =>
      if !op.sigV4 then problems.add(id, "select SigV4 operations separately from other authentication schemes")
    }

  override def bearer(id: ShapeId, auth: Set[ShapeId], diagnostics: Diagnostics): Boolean =
    if operation(id).sigV4 then false
    else if awsSdk && auth(HttpBearerAuthTrait.ID) then true
    else super.bearer(id, auth, diagnostics)
