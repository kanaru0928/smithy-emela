package io.github.kanaru0928.smithy.emela

import software.amazon.smithy.build.{PluginContext, SmithyBuildPlugin}

final class EmelaPlugin extends SmithyBuildPlugin:
  override def getName(): String = "emela"

  override def execute(context: PluginContext): Unit =
    val model = context.getModel
    val settings = context.getSettings
    if !model.getShapeIds.isEmpty || !settings.getMembers.isEmpty then
      val unit = CollisionAvoidance(SmithyToIR(model, settings))
      val files = Renderer(unit)
      files.foreach((path, source) => context.getFileManifest.writeFile(path, source))
