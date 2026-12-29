package io.github.kanaru0928.smithy.emela

import software.amazon.smithy.build.{PluginContext, SmithyBuildException, SmithyBuildPlugin}

final class EmelaPlugin extends SmithyBuildPlugin:
  override def getName(): String = "emela"

  override def execute(context: PluginContext): Unit =
    val model = context.getModel
    val settings = context.getSettings
    if !model.getShapeIds.isEmpty || !settings.getMembers.isEmpty then
      val loader = context.getPluginClassLoader.orElse(getClass.getClassLoader)
      val unit = CollisionAvoidance(SmithyToIR(model, settings, loader))
      val files = Renderer(unit)
      val manifest = context.getFileManifest
      files.find((path, _) => manifest.hasFile(path)).foreach { (path, _) =>
        throw SmithyBuildException(s"${unit.service}: $path already exists, specify another module")
      }
      files.foreach((path, source) => manifest.writeFile(path, source))
