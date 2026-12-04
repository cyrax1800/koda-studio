package koda.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VariantResolutionTest {

  private fun node(
    projectPath: String,
    buildPath: String = ":",
    buildRootDir: String = "/repo",
    buildName: String = "root",
  ): ProjectNode {
    val modelPath = if (buildPath == ":") projectPath else if (projectPath == ":") buildPath else "$buildPath$projectPath"
    return ProjectNode(
      modelPath = modelPath,
      buildPath = buildPath,
      buildRootDir = buildRootDir,
      buildName = buildName,
      projectPath = projectPath,
    )
  }

  private fun variant(name: String, buildType: String, vararg flavors: String) =
    VariantInfo(name = name, buildType = buildType, productFlavors = flavors.toList())

  @Test
  fun `suffix collision between ui and feature ui resolves exact project`() {
    val app = node(":app")
    val ui = node(":ui")
    val featureUi = node(":feature:ui")
    val specs = linkedMapOf(
      app.modelPath to ProjectVariantSpec(app, "APPLICATION", listOf(variant("freeDebug", "debug", "free"))),
      ui.modelPath to ProjectVariantSpec(ui, "LIBRARY", listOf(variant("debug", "debug"), variant("staging", "staging"))),
      featureUi.modelPath to ProjectVariantSpec(featureUi, "LIBRARY", listOf(variant("debug", "debug"), variant("staging", "staging"))),
    )

    val resolved = resolveVariants(specs, requestedVariant = "freeDebug") { roots ->
      assertEquals(listOf(":app" to "freeDebug"), roots)
      val (buildA, pathA) = parseLegacyGraphKey("/repo@@:feature:ui")
      val (buildB, pathB) = parseLegacyGraphKey("/repo@@:ui")
      listOf(
        listOf(
          ResolvedGraphEntry(buildA, pathA, "staging"),
          ResolvedGraphEntry(buildB, pathB, "debug"),
        ),
      )
    }

    assertEquals("freeDebug", resolved[":app"])
    assertEquals("staging", resolved[":feature:ui"])
    assertEquals("debug", resolved[":ui"])
  }

  @Test
  fun `composite build keys distinguish root core from included build core`() {
    val app = node(":app")
    val rootCore = node(":core", buildPath = ":", buildRootDir = "/repo", buildName = "root")
    val otherCore = node(":core", buildPath = ":other", buildRootDir = "/repo/other", buildName = "other")
    val specs = linkedMapOf(
      app.modelPath to ProjectVariantSpec(app, "APPLICATION", listOf(variant("debug", "debug"))),
      rootCore.modelPath to ProjectVariantSpec(rootCore, "LIBRARY", listOf(variant("debug", "debug"), variant("release", "release"))),
      otherCore.modelPath to ProjectVariantSpec(otherCore, "LIBRARY", listOf(variant("debug", "debug"), variant("release", "release"))),
    )

    val resolved = resolveVariants(specs, requestedVariant = "debug") {
      val (otherBuild, otherPath) = parseLegacyGraphKey("other@@:core")
      val (rootBuild, rootPath) = parseLegacyGraphKey(":@@:core")
      listOf(
        listOf(
          ResolvedGraphEntry(otherBuild, otherPath, "release"),
          ResolvedGraphEntry(rootBuild, rootPath, "debug"),
        ),
      )
    }

    assertEquals("debug", resolved[":core"])
    assertEquals("release", resolved[":other:core"])
  }

  @Test
  fun `resolveProjectNode matches ProjectInfo buildId by rootDir and rejects unknown builds`() {
    val rootCore = node(":core", buildPath = ":", buildRootDir = "/repo", buildName = "root")
    val otherCore = node(":core", buildPath = ":other", buildRootDir = "/repo/other", buildName = "other")
    val nodes = listOf(rootCore, otherCore)

    assertEquals(otherCore, resolveProjectNode("/repo/other", ":core", nodes))
    assertEquals(otherCore, resolveProjectNode(":other", ":core", nodes))
    assertEquals(otherCore, resolveProjectNode("other", ":core", nodes))
    assertEquals(rootCore, resolveProjectNode("/repo", ":core", nodes))
    assertEquals(rootCore, resolveProjectNode(":", ":core", nodes))
    assertNull(resolveProjectNode("unknown-build", ":core", nodes))
  }

  @Test
  fun `library only repo honors requested variant and propagates buildType to sibling`() {
    val libA = node(":lib-a")
    val libB = node(":lib-b")
    val specs = linkedMapOf(
      libA.modelPath to ProjectVariantSpec(
        libA,
        "LIBRARY",
        listOf(
          variant("freeDebug", "debug", "free"),
          variant("paidRelease", "release", "paid"),
        ),
      ),
      libB.modelPath to ProjectVariantSpec(
        libB,
        "LIBRARY",
        listOf(
          variant("debug", "debug"),
          variant("release", "release"),
        ),
      ),
    )

    val resolved = resolveVariants(specs, requestedVariant = "paidRelease") { emptyList() }

    assertEquals("paidRelease", resolved[":lib-a"])
    assertEquals("release", resolved[":lib-b"])
  }

  @Test
  fun `android test only repo honors requested variant and queries project graph`() {
    val bench = node(":benchmark")
    val core = node(":core")
    val specs = linkedMapOf(
      bench.modelPath to ProjectVariantSpec(
        bench,
        "TEST",
        listOf(variant("debug", "debug"), variant("benchmark", "benchmark")),
      ),
      core.modelPath to ProjectVariantSpec(
        core,
        "LIBRARY",
        listOf(variant("debug", "debug"), variant("benchmark", "benchmark")),
      ),
    )

    val resolved = resolveVariants(specs, requestedVariant = "benchmark") { roots ->
      assertEquals(listOf(":benchmark" to "benchmark"), roots)
      listOf(listOf(ResolvedGraphEntry("/repo", ":core", "benchmark")))
    }

    assertEquals("benchmark", resolved[":benchmark"])
    assertEquals("benchmark", resolved[":core"])
  }
}
