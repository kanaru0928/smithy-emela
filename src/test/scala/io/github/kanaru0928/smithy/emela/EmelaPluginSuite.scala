package io.github.kanaru0928.smithy.emela

import software.amazon.smithy.build.{MockManifest, PluginContext, SmithyBuildPlugin}
import software.amazon.smithy.model.Model

class EmelaPluginSuite extends munit.FunSuite:
  test("Smithy discovers and runs emela without generating files") {
    val lookup = SmithyBuildPlugin.createServiceFactory(getClass.getClassLoader)
    val plugin = lookup.apply("emela").orElseThrow()
    assert(plugin.isInstanceOf[EmelaPlugin])

    val manifest = new MockManifest()
    val context = PluginContext.builder()
      .model(Model.builder().build())
      .fileManifest(manifest)
      .build()

    plugin.execute(context)
    assert(manifest.getFiles().isEmpty)
  }
