package io.github.kanaru0928.smithy.emela.aws

import io.github.kanaru0928.smithy.emela.*
import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.knowledge.HttpBinding.Location.*
import software.amazon.smithy.model.shapes.{ShapeId, ShapeType}

private[aws] final class ServiceEndpoints(unit: CompilationUnit, aws: AwsClientExtension):
  import WireCodec.literal

  private val s3 = aws.sigV4 && unit.service.getNamespace == "com.amazonaws.s3"

  def route(op: Operation, h: HttpOperation): HttpOperation =
    if !s3 then return h
    // AwsRuntime already placed the bucket in the host or the endpoint path.
    if !aws.awsSdk && h.uri.takeWhile(_ != '?') != "/{Bucket}" then
      throw SmithyBuildException(s"${op.id}: unsupported S3 bucket path")
    h.copy(
      uri = h.uri.stripPrefix("/{Bucket}"),
      request = h.request.filterNot(b => b.location == LABEL && b.name == "Bucket")
    )

  private def memberField(id: ShapeId, name: String): Field =
    unit.byId(id).fields.find(_.id.getMember.get == name).getOrElse(
      throw SmithyBuildException(s"$id: missing endpoint member $name"))

  private def stringValue(f: Field, value: String): String =
    if unit.byId(f.target).declared then s"$value.value" else value

  private def requiredInput(f: Field): String =
    if f.optional then s"Option.or_fail(input.${f.name}, InvalidWire)" else s"input.${f.name}"

  // These are the four JMESPath expressions used by the AWS DynamoDB model.
  private def dynamoDbValues(op: Operation, path: String): String =
    def table(id: ShapeId, value: String): String =
      val f = memberField(id, "TableName")
      stringValue(f, s"$value.${f.name}")
    path match
      case "keys(RequestItems)" =>
        s"Map.keys(${requiredInput(memberField(op.input, "RequestItems"))})"
      case "TableCreationParameters.TableName" =>
        val f = memberField(op.input, "TableCreationParameters")
        s"[${table(f.target, requiredInput(f))}]"
      case "TransactItems[*].Get.TableName" |
          "TransactItems[*].[ConditionCheck.TableName, Put.TableName, Delete.TableName, Update.TableName][]" =>
        val items = memberField(op.input, "TransactItems")
        val id = unit.byId(items.target).fields.head.target
        if path.endsWith(".Get.TableName") then
          val f = memberField(id, "Get")
          s"List.map(${requiredInput(items)}, |item| ${table(f.target, s"item.${f.name}")})"
        else
          val tables = Vector("ConditionCheck", "Put", "Delete", "Update").map { name =>
            val f = memberField(id, name)
            s"Option.map(item.${f.name}, |v| ${table(f.target, "v")})"
          }
          s"List.flat_map(${requiredInput(items)}, |item| List.filter_map([${tables.mkString(", ")}], |v| v))"
      case _ => throw SmithyBuildException(s"${op.id}: unsupported endpoint parameter path $path")

  def parameters(op: Operation): String =
    val fixed = aws.operation(op.id).staticContextParams.map { (name, value) => s"Some((${literal(name)}, ${literal(value)}))" }
    val members = unit.byId.get(op.input).toVector.flatMap(_.fields).flatMap { f =>
      aws.contextParam(f.id).map { name =>
        val bucketLabel = s3 && name == "Bucket" && op.http.exists(_.uri.startsWith("/{Bucket}"))
        if f.optional && !bucketLabel then
          s"Option.map(input.${f.name}, |x| (${literal(name)}, ${stringValue(f, "x")}))"
        else s"Some((${literal(name)}, ${stringValue(f, requiredInput(f))}))"
      }
    }
    val pairs = fixed ++ members
    val base = if pairs.isEmpty then "[]" else pairs.mkString("List.filter_map([", ", ", "], |p| p)")
    aws.operation(op.id).operationContextParams.foldLeft(base) { case (acc, (name, path)) =>
      s"List.append($acc, List.map(${dynamoDbValues(op, path)}, |v| (${literal(name)}, v)))"
    }

  // S3 Control rules resolve account hosts and ARN-specific exceptions themselves.
  def prefix(op: Operation): Option[String] =
    aws.operation(op.id).hostPrefix.filterNot(_ => unit.service.getNamespace == "com.amazonaws.s3control")

  def rewriteHost(op: Operation, invalid: String): Option[String] =
    prefix(op).map { template =>
      val value = raw"\{([^}]+)\}".r.replaceAllIn(literal(template), m =>
        val f = memberField(op.input, m.group(1))
        s"#{host_label(${stringValue(f, requiredInput(f))})}")
      s"endpoint = prefix_endpoint(endpoint, $value) escape { _ -> $invalid }"
    }

  def legacyParameters(op: Operation, invalid: String): String =
    def endpointField(name: String): String =
      val member = unit.byId.get(op.input).flatMap(_.fields.find(_.id.getMember.get == name))
        .filter(f => unit.byId(f.target).kind == ShapeType.STRING)
        .getOrElse(throw SmithyBuildException(s"${op.id}: expected a string endpoint parameter $name"))
      val suffix = if unit.byId(member.target).declared then ".value" else ""
      if member.optional then s"Option.map(input.${member.name}, |v| v$suffix)"
      else s"Some(input.${member.name}$suffix)"

    if s3 then
      s"""bucket = Option.or_fail(${endpointField("Bucket")}, InvalidWire) escape { _ -> $invalid }
         |      prefix = Option.map(${endpointField("Prefix")}, |p| ("Prefix", p))
         |      parameters = List.filter_map([Some(("Bucket", bucket)), prefix], |p| p)""".stripMargin
    else if unit.service.getNamespace == "com.amazonaws.dynamodb" then
      // Account-based endpoint routing is not supported by AwsRuntime.
      s"""table = Option.or_fail(${endpointField("TableName")}, InvalidWire) escape { _ -> $invalid }
         |      if String.starts_with(table, "arn:") { $invalid }
         |      parameters = []""".stripMargin
    else "parameters = []"
