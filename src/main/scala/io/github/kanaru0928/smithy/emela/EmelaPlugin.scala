package io.github.kanaru0928.smithy.emela

import software.amazon.smithy.build.{PluginContext, SmithyBuildPlugin}

final class EmelaPlugin extends SmithyBuildPlugin:
  override def getName(): String = "emela"

  override def execute(context: PluginContext): Unit = ()
