package io.github.kanaru0928.smithy.emela.aws

object AwsPome:
  def moduleName(service: String): String = service match
    case "dynamodb" => "AwsDynamoDb"
    case "cloudwatch" => "AwsCloudWatch"
    case _ => "Aws" + service.split("-").map(_.capitalize).mkString

  private[aws] def manifest(service: String, protocol: String): String =
    val dependency =
      if AwsHttpClient.xmlProtocols(protocol) then "\"github.com/kanaru0928/xml-emela\" = \"v0.2.1\"\n"
      else if protocol == "smithy.protocols#rpcv2Cbor" then "\"github.com/kanaru0928/cbor-emela\" = \"v0.1.0\"\n"
      else ""

    s"""[pome]
       |name = "github.com/kanaru0928/aws-sdk-emela/$service"
       |version = "0.1.0"
       |module = "${moduleName(service)}"
       |emela = "0.29.2"
       |
       |[dependencies]
       |${dependency}"github.com/kanaru0928/smithy-emela-runtime" = "v0.1.0"
       |"github.com/kanaru0928/aws-emela-runtime" = "v0.1.0"
       |"github.com/kanaru0928/http-client-emela" = "v0.1.0"
       |
       |[replace]
       |"github.com/kanaru0928/aws-emela-runtime" = { path = "../target/aws-emela-runtime" }
       |"github.com/kanaru0928/aws-emela-runtime/sigv4" = { path = "../target/aws-emela-runtime/sigv4" }
       |
       |[external]
       |allow = ["github.com/kanaru0928/aws-emela-runtime/sigv4", "github.com/kanaru0928/http-client-emela"]
       |""".stripMargin
