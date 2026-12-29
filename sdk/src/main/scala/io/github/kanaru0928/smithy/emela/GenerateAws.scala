package io.github.kanaru0928.smithy.emela

import io.github.kanaru0928.smithy.emela.aws.AwsPome
import java.nio.file.{Files, Path}
import java.util.logging.{Level, Logger}
import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters.*
import scala.util.Using
import software.amazon.smithy.build.{FileManifest, ProjectionResult, SmithyBuild}
import software.amazon.smithy.build.model.{ProjectionConfig, SmithyBuildConfig}
import software.amazon.smithy.model.knowledge.TopDownIndex
import software.amazon.smithy.model.node.Node

object GenerateAws:
  private val expectedServices = 459
  private val expectedOperations = 20985

  def main(args: Array[String]): Unit =
    val models = Path.of(sys.env.getOrElse("AWS_MODELS", "aws-models")).toAbsolutePath
    val traits = Path.of(sys.env.getOrElse("SMITHY_TRAITS", "traits")).toAbsolutePath
    val output = Path.of(sys.env.getOrElse("SDK_OUTPUT", "sdk/target/generated")).toAbsolutePath
    val inputs = Using.resource(Files.list(models)) { files =>
      files.iterator.asScala.filter(_.getFileName.toString.endsWith(".json")).toVector.sorted
    }
    require(inputs.size == expectedServices, s"expected $expectedServices AWS models, found ${inputs.size}")
    if sys.env.contains("SDK_OUTPUT") then
      Files.createDirectories(output.getParent)
      Files.createDirectory(output)
    val logger = Logger.getLogger("software.amazon.smithy.build")
    val previous = logger.getLevel
    val services = try
      logger.setLevel(Level.WARNING)
      generate(inputs, traits, output)
    finally logger.setLevel(previous)
    val total = services.values.sum
    require(total == expectedOperations, s"expected $expectedOperations operations, found $total")
    val entries = services.toVector.sorted.map { (name, count) => s"$name ${AwsPome.moduleName(name)} $count" }
    FileManifest.create(output).writeFile("scripts/services.txt", entries.mkString("", "\n", "\n"))
    println(s"Generated ${services.size} AWS services, $total operations")

  private def projection(input: Path): (String, ProjectionConfig) =
    val name = input.getFileName.toString.stripSuffix(".json")
    require(name.matches("[a-z0-9]+(-[a-z0-9]+)*") && name != "source", s"invalid SDK name '$name'")
    val shapes = Node.parse(Files.readString(input), input.toString).expectObjectNode().expectObjectMember("shapes")
    val ids = shapes.getStringMap.asScala.collect {
      case (id, shape) if shape.expectObjectNode().getStringMemberOrDefault("type", "") == "service" => id
    }
    require(ids.size == 1, s"$input: expected exactly one service")
    val settings = Node.objectNodeBuilder()
      .withMember("service", ids.head)
      .withMember("module", "sdk")
      .withMember("awsSdk", true)
      .withMember("pomeService", name)
      .build()
    name -> ProjectionConfig.builder()
      .imports(java.util.List.of(input.toString))
      .plugins(java.util.Map.of("emela", settings))
      .build()

  private[emela] def generate(inputs: Seq[Path], traits: Path, output: Path): Map[String, Int] =
    val projections = inputs.map(projection)
    val modules = projections.map((name, _) => AwsPome.moduleName(name))
    require(modules.distinct.size == inputs.size, "duplicate SDK module name")
    val config = SmithyBuildConfig.builder()
      .version(SmithyBuild.VERSION)
      .imports(java.util.List.of(traits.toString))
      .projections(projections.toMap.asJava)
      .build()
    // Consume each projection as it finishes instead of retaining every AWS model.
    val results = TrieMap.empty[String, (String, Int)]
    SmithyBuild.create(getClass.getClassLoader)
      .config(config)
      .projectionFilter(_ != "source")
      .pluginFilter(_ == "emela")
      .outputDirectory(output)
      .fileManifestFactory(path => FileManifest.create(if path.endsWith("emela") then path.getParent else path))
      .build(
        result => results.put(result.getProjectionName, verify(result)),
        (name, cause) => throw new IllegalStateException(s"$name: ${cause.getMessage}", cause)
      )
    require(results.size == inputs.size, "missing SDK projection")
    require(results.values.map(_._1).toSet.size == inputs.size, "duplicate service ID")
    results.iterator.map((name, service) => name -> service._2).toMap

  private def verify(result: ProjectionResult): (String, Int) =
    val name = result.getProjectionName
    require(!result.isBroken, s"$name: ${result.getEvents}")
    val manifest = result.getPluginManifest("emela").orElseThrow()
    val paths = Set("Pome.toml", "src/lib.emel", "src/types.emel").map(manifest.getBaseDir.resolve(_))
    require(manifest.getFiles.asScala.toSet == paths, s"$name: unexpected generated files: ${manifest.getFiles}")
    val model = result.getModel
    val service = model.getServiceShapes.iterator.next()
    val expected = TopDownIndex.of(model).getContainedOperations(service).size
    val actual = Using.resource(Files.lines(manifest.getBaseDir.resolve("src/lib.emel"))) { lines =>
      lines.iterator.asScala.dropWhile(!_.startsWith("pub effect ")).takeWhile(_ != "}")
        .count(_.startsWith("  suspend fn "))
    }
    require(actual == expected, s"$name: expected $expected operations, generated $actual")
    (service.getId.toString, actual)
