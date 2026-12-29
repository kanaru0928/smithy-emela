package io.github.kanaru0928.smithy.emela

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal
import software.amazon.smithy.build.{FileManifest, PluginContext}
import software.amazon.smithy.model.Model
import software.amazon.smithy.model.knowledge.TopDownIndex
import software.amazon.smithy.model.node.Node
import software.amazon.smithy.model.shapes.ShapeId

object GenerateAws:
  private val expectedServices = 459
  private val expectedOperations = 20985

  def main(args: Array[String]): Unit =
    require(args.length == 3, "usage: GenerateAws <aws-models> <traits> <new-output-directory>")
    val inputs = Using.resource(Files.list(Path.of(args(0)))) { files =>
      files.iterator.asScala.filter(_.getFileName.toString.endsWith(".json")).toVector.sorted
    }
    require(inputs.size == expectedServices, s"expected $expectedServices AWS models, found ${inputs.size}")
    val traits = Model.assembler().addImport(Path.of(args(1))).assemble().unwrap()
    val output = Path.of(args(2)).toAbsolutePath.normalize()
    Files.createDirectories(output.getParent)
    Files.createDirectory(output)

    val services = scala.collection.mutable.Set.empty[ShapeId]
    var operations = 0
    var failures = 0
    inputs.foreach { input =>
      try
        val model = Model.assembler().addModel(traits).addImport(input).assemble().unwrap()
        require(model.getServiceShapes.size == 1, "expected exactly one service")
        val service = model.getServiceShapes.iterator.next()
        require(services.add(service.getId), s"duplicate service ${service.getId}")
        val name = input.getFileName.toString.stripSuffix(".json")
        require(name.matches("[a-z0-9-]+"), s"invalid SDK directory name '$name'")
        val src = output.resolve(name).resolve("src")
        val manifest = FileManifest.create(src)
        val settings = Node.objectNodeBuilder()
          .withMember("service", service.getId.toString)
          .withMember("module", "sdk")
          .withMember("awsSdk", true)
          .build()
        new EmelaPlugin().execute(PluginContext.builder().model(model)
          .settings(settings).fileManifest(manifest).build())

        val expected = TopDownIndex.of(model).getContainedOperations(service).size
        require(manifest.getFiles.asScala.toSet == Set(src.resolve("sdk.emel"), src.resolve("sdk_types.emel")),
          s"unexpected generated files: ${manifest.getFiles}")
        val actual = Using.resource(Files.lines(src.resolve("sdk.emel"))) { lines =>
          lines.iterator.asScala.dropWhile(!_.startsWith("pub effect ")).takeWhile(_ != "}")
            .count(_.startsWith("  suspend fn "))
        }
        require(actual == expected, s"expected $expected operations, generated $actual")
        operations += actual
      catch
        case NonFatal(error) =>
          failures += 1
          System.err.println(s"${input.getFileName}: ${error.getMessage}")
    }
    println(s"Generated ${inputs.size - failures}/${inputs.size} AWS services, $operations operations, $failures failures")
    require(failures == 0 && operations == expectedOperations,
      s"expected $expectedServices successful services and $expectedOperations operations")
