package koda.sync

import com.android.builder.model.v2.ide.AbstractArtifact
import com.android.builder.model.v2.ide.AndroidArtifact
import com.android.builder.model.v2.ide.BasicArtifact
import com.android.builder.model.v2.ide.BasicVariant
import com.android.builder.model.v2.ide.SourceProvider
import com.android.builder.model.v2.ide.SourceSetContainer
import com.android.builder.model.v2.ide.Variant
import com.android.builder.model.v2.models.AndroidProject
import com.android.builder.model.v2.models.BasicAndroidProject
import com.android.builder.model.v2.models.ModelBuilderParameter
import com.android.builder.model.v2.models.ProjectGraph
import com.android.builder.model.v2.models.Versions
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.gradle.tooling.BuildAction
import org.gradle.tooling.BuildController
import org.gradle.tooling.model.build.BuildEnvironment
import org.gradle.tooling.model.gradle.BasicGradleProject
import org.gradle.tooling.model.gradle.GradleBuild
import java.io.File
import java.util.Collections

internal data class ProjectNode(
  val modelPath: String,
  val buildPath: String,
  val buildRootDir: String,
  val buildName: String,
  val projectPath: String,
)

internal data class VariantInfo(
  val name: String,
  val buildType: String?,
  val productFlavors: List<String>,
)

internal data class ProjectVariantSpec(
  val node: ProjectNode,
  val projectType: String?,
  val variants: List<VariantInfo>,
)

internal data class ResolvedGraphEntry(
  val buildId: String?,
  val projectPath: String,
  val variant: String,
)

internal fun parseLegacyGraphKey(key: String): Pair<String?, String> {
  val sep = key.indexOf("@@")
  return if (sep >= 0) key.substring(0, sep) to key.substring(sep + 2) else null to key
}

internal fun resolveProjectNode(
  buildId: String?,
  projectPath: String,
  nodes: Collection<ProjectNode>,
): ProjectNode? {
  val byPath = nodes.filter { it.projectPath == projectPath }
  if (byPath.isEmpty()) {
    return if (buildId == null) nodes.firstOrNull { it.modelPath == projectPath } else null
  }
  if (buildId == null) {
    return byPath.firstOrNull { it.buildPath == ":" } ?: byPath.singleOrNull()
  }
  val trimmed = buildId.trim()
  byPath.firstOrNull { samePath(it.buildRootDir, trimmed) }?.let { return it }
  if (trimmed.isEmpty() || trimmed == ":") {
    byPath.firstOrNull { it.buildPath == ":" }?.let { return it }
  }
  val normalizedBuildPath = if (trimmed.startsWith(":")) trimmed else ":$trimmed"
  byPath.firstOrNull { it.buildPath == normalizedBuildPath }?.let { return it }
  val stripped = trimmed.removePrefix(":")
  byPath.firstOrNull { it.buildPath != ":" && (it.buildName == stripped || File(it.buildRootDir).name == stripped) }
    ?.let { return it }
  return byPath.singleOrNull { it.buildName == stripped || File(it.buildRootDir).name == stripped }
}

private fun samePath(a: String, b: String): Boolean {
  if (a == b) return true
  if (a.isEmpty() || b.isEmpty()) return false
  val fileA = File(a)
  val fileB = File(b)
  if (!fileA.isAbsolute || !fileB.isAbsolute) return false
  return try {
    fileA.canonicalPath == fileB.canonicalPath
  } catch (_: Exception) {
    false
  }
}

internal fun resolveVariants(
  specs: Map<String, ProjectVariantSpec>,
  requestedVariant: String?,
  queryGraphs: (List<Pair<String, String>>) -> List<List<ResolvedGraphEntry>>,
): Map<String, String> {
  val selected = LinkedHashMap<String, String>()
  val primaryRoots = specs.values.filter { it.projectType == "APPLICATION" || it.projectType == "DYNAMIC_FEATURE" }
  val testRoots = specs.values.filter { it.projectType == "TEST" }
  val roots = primaryRoots + testRoots

  for (root in roots) {
    defaultVariant(root.variants, requestedVariant)?.let { selected[root.node.modelPath] = it }
  }

  val rootPairs = roots.mapNotNull { root -> selected[root.node.modelPath]?.let { root.node.modelPath to it } }
  if (rootPairs.isNotEmpty()) {
    val allNodes = specs.values.map { it.node }
    for (entries in queryGraphs(rootPairs)) {
      for (entry in entries) {
        val node = resolveProjectNode(entry.buildId, entry.projectPath, allNodes)
        if (node != null) selected.putIfAbsent(node.modelPath, entry.variant)
      }
    }
  }

  if (roots.isEmpty() && requestedVariant != null) {
    for (spec in specs.values) {
      if (spec.variants.any { it.name == requestedVariant }) {
        selected.putIfAbsent(spec.node.modelPath, requestedVariant)
      }
    }
  }

  val reference = primaryRoots.firstNotNullOfOrNull { root ->
    selected[root.node.modelPath]?.let { name -> root.variants.firstOrNull { it.name == name } }
  } ?: testRoots.firstNotNullOfOrNull { root ->
    selected[root.node.modelPath]?.let { name -> root.variants.firstOrNull { it.name == name } }
  } ?: specs.values.firstNotNullOfOrNull { spec ->
    selected[spec.node.modelPath]?.let { name -> spec.variants.firstOrNull { it.name == name } }
  }

  for (spec in specs.values) {
    if (spec.node.modelPath in selected) continue
    matchVariant(spec.variants, reference, requestedVariant)?.let { selected[spec.node.modelPath] = it }
  }
  return selected
}

private fun defaultVariant(variants: List<VariantInfo>, requested: String?): String? {
  if (requested != null && variants.any { it.name == requested }) return requested
  return (variants.firstOrNull { it.buildType == "debug" } ?: variants.firstOrNull())?.name
}

private fun matchVariant(variants: List<VariantInfo>, reference: VariantInfo?, requested: String?): String? {
  if (requested != null && variants.any { it.name == requested }) return requested
  if (reference != null) {
    variants.firstOrNull { it.name == reference.name }?.let { return it.name }
    val sameBuildType = variants.filter { it.buildType == reference.buildType }
    sameBuildType.firstOrNull { reference.productFlavors.containsAll(it.productFlavors) }?.let { return it.name }
    sameBuildType.firstOrNull()?.let { return it.name }
  }
  return defaultVariant(variants, requested)
}

class SyncAction(private val requestedVariant: String?) : BuildAction<String> {

  private class ProjectEntry(
    val node: ProjectNode,
    val project: BasicGradleProject,
  )

  private class AndroidModels(
    val entry: ProjectEntry,
    val versions: Versions,
    val basic: BasicAndroidProject,
    val android: AndroidProject,
  )

  private val projectGraphKeys: MutableList<String> = Collections.synchronizedList(mutableListOf())

  override fun execute(controller: BuildController): String {
    val rootBuild = controller.buildModel
    val entries = collectProjects(rootBuild)
    val problems = JsonArray()
    val buildEnvironment = safe { controller.findModel(BuildEnvironment::class.java) }

    val androidModels: Map<String, AndroidModels> = runAll(controller, entries) { c, entry ->
      fetchAndroidModels(c, entry, problems)
    }.filterNotNull().associateBy { it.entry.node.modelPath }

    val selected = selectVariants(controller, androidModels, problems)

    val extras: List<String?> = runAll(controller, entries) { c, entry ->
      fetchExtras(c, entry, selected[entry.node.modelPath], problems)
    }

    var gradleVersion: String? = safe { buildEnvironment?.gradle?.gradleVersion }
    val javaHome: String = safe { buildEnvironment?.java?.javaHome?.absolutePath }
      ?: System.getProperty("java.home")

    val result = JsonObject()
    result.addProperty("schemaVersion", 1)
    result.addProperty("rootDir", rootBuild.rootProject.projectDirectory.absolutePath)
    result.addProperty("rootProjectName", rootBuild.rootProject.name)
    requestedVariant?.let { result.addProperty("requestedVariant", it) }

    val projectsJson = JsonArray()
    entries.forEachIndexed { index, entry ->
      val json = JsonObject()
      json.addProperty("path", entry.node.modelPath)
      json.addProperty("name", entry.project.name)
      json.addProperty("dir", entry.project.projectDirectory.absolutePath)
      if (entry.node.buildPath != ":") {
        json.addProperty("buildPath", entry.node.buildPath)
        json.addProperty("projectPath", entry.node.projectPath)
      }
      androidModels[entry.node.modelPath]?.let { models ->
        val variant = selected[entry.node.modelPath]
        if (variant != null) json.add("android", androidJson(models, variant))
      }
      extras[index]?.let { text ->
        runCatching { JsonParser.parseString(text).asJsonObject }
          .onSuccess { extrasObj ->
            if (gradleVersion == null) {
              gradleVersion = extrasObj.get("gradleVersion")?.takeIf { !it.isJsonNull }?.asString
            }
            json.add("extras", extrasObj)
          }
          .onFailure { problems.add(problem(entry.node.modelPath, "extras", "unparsable extras: ${it.message}")) }
      }
      projectsJson.add(json)
    }
    gradleVersion?.let { result.addProperty("gradleVersion", it) }
    result.addProperty("javaHome", javaHome)
    result.add("projects", projectsJson)
    result.add("problems", problems)
    result.add("selectedVariants", JsonObject().apply { selected.forEach { (k, v) -> addProperty(k, v) } })
    result.add("projectGraphKeys", strings(projectGraphKeys))
    return result.toString()
  }

  private fun collectProjects(rootBuild: GradleBuild): List<ProjectEntry> {
    val result = mutableListOf<ProjectEntry>()
    val visitedBuilds = LinkedHashSet<File>()
    val queue = ArrayDeque<Pair<GradleBuild, Boolean>>()
    queue.add(rootBuild to true)

    while (queue.isNotEmpty()) {
      val (build, isRoot) = queue.removeFirst()
      val buildRootDir = safe { build.buildIdentifier.rootDir.canonicalFile }
        ?: build.rootProject.projectDirectory.canonicalFile
      if (!visitedBuilds.add(buildRootDir)) continue

      val buildName = build.rootProject.name
      val buildPath = if (isRoot) {
        ":"
      } else {
        safe { build.rootProject.buildTreePath }?.takeIf { it.isNotBlank() && it != ":" }
          ?: ":$buildName"
      }

      for (project in build.projects) {
        val modelPath = if (isRoot) {
          project.path
        } else {
          safe { project.buildTreePath }?.takeIf { it.isNotBlank() }
            ?: if (project.path == ":") buildPath else "$buildPath${project.path}"
        }
        result += ProjectEntry(
          node = ProjectNode(
            modelPath = modelPath,
            buildPath = buildPath,
            buildRootDir = buildRootDir.absolutePath,
            buildName = buildName,
            projectPath = project.path,
          ),
          project = project,
        )
      }

      safe { build.includedBuilds }?.forEach { queue.add(it to false) }
      safe { build.editableBuilds }?.forEach { queue.add(it to false) }
    }
    return result
  }

  private fun <I, T> runAll(
    controller: BuildController,
    items: List<I>,
    body: (BuildController, I) -> T,
  ): List<T> {
    val actions = items.map { item -> BuildAction { c -> body(c, item) } }
    return try {
      controller.run(actions)
    } catch (_: UnsupportedOperationException) {
      items.map { body(controller, it) }
    }
  }

  private fun fetchAndroidModels(c: BuildController, entry: ProjectEntry, problems: JsonArray): AndroidModels? {
    val versions = try {
      c.findModel(entry.project, Versions::class.java)
    } catch (_: Exception) {
      null
    } ?: return null
    return try {
      AndroidModels(
        entry,
        versions,
        c.getModel(entry.project, BasicAndroidProject::class.java),
        c.getModel(entry.project, AndroidProject::class.java),
      )
    } catch (e: Exception) {
      synchronized(problems) { problems.add(problem(entry.node.modelPath, "android-models", e.describe())) }
      null
    }
  }

  private fun fetchExtras(c: BuildController, entry: ProjectEntry, variant: String?, problems: JsonArray): String? =
    try {
      c.findModel(entry.project, KodaExtras::class.java, KodaExtrasParameter::class.java) {
        it.variant = variant
      }?.json
    } catch (e: Exception) {
      synchronized(problems) { problems.add(problem(entry.node.modelPath, "extras", e.describe())) }
      null
    }

  private fun selectVariants(
    controller: BuildController,
    models: Map<String, AndroidModels>,
    problems: JsonArray,
  ): Map<String, String> {
    val specs = models.mapValues { (_, model) ->
      ProjectVariantSpec(
        node = model.entry.node,
        projectType = safe { model.basic.projectType.name },
        variants = model.basic.variants.map { v ->
          VariantInfo(
            name = v.name,
            buildType = safe { v.buildType },
            productFlavors = safe { v.productFlavors.toList() } ?: emptyList(),
          )
        },
      )
    }

    return resolveVariants(specs, requestedVariant) { rootPairs ->
      runAll(controller, rootPairs) { c, (modelPath, variant) ->
        val project = models[modelPath]?.entry?.project ?: return@runAll emptyList()
        try {
          val graph = c.findModel(project, ProjectGraph::class.java, ModelBuilderParameter::class.java) { p ->
            p.configure(variant)
          } ?: return@runAll emptyList()
          extractGraphEntries(graph)
        } catch (e: Exception) {
          synchronized(problems) { problems.add(problem(modelPath, "project-graph", e.describe())) }
          emptyList()
        }
      }
    }
  }

  @Suppress("DEPRECATION")
  private fun extractGraphEntries(graph: ProjectGraph): List<ResolvedGraphEntry> {
    val withInfo = safe { graph.resolvedVariantsWithProjectInfo }
    if (!withInfo.isNullOrEmpty()) {
      return withInfo.mapNotNull { (info, variant) ->
        val projectPath = safe { info.projectPath } ?: return@mapNotNull null
        val buildId = safe { info.buildId }
        projectGraphKeys.add("${buildId.orEmpty()}@@$projectPath")
        ResolvedGraphEntry(buildId = buildId, projectPath = projectPath, variant = variant)
      }
    }
    val legacy = safe { graph.resolvedVariants } ?: return emptyList()
    return legacy.map { (key, variant) ->
      projectGraphKeys.add(key)
      val (buildId, projectPath) = parseLegacyGraphKey(key)
      ResolvedGraphEntry(buildId = buildId, projectPath = projectPath, variant = variant)
    }
  }

  private fun ModelBuilderParameter.configure(variant: String) {
    variantName = variant
    dontBuildRuntimeClasspath = true
    dontBuildUnitTestRuntimeClasspath = true
    dontBuildAndroidTestRuntimeClasspath = true
    dontBuildTestFixtureRuntimeClasspath = true
    dontBuildScreenshotTestRuntimeClasspath = true
    dontBuildHostTestRuntimeClasspath = mapOf("UnitTest" to true, "ScreenshotTest" to true)
    additionalArtifactsInModel = false
  }

  @Suppress("DEPRECATION")
  private fun androidJson(models: AndroidModels, variantName: String): JsonObject {
    val basic = models.basic
    val basicVariant = basic.variants.firstOrNull { it.name == variantName }
    val variant = models.android.variants.firstOrNull { it.name == variantName }
    val json = JsonObject()
    json.addProperty("agpVersion", models.versions.agp)
    json.addProperty("projectType", safe { basic.projectType.name } ?: "UNKNOWN")
    json.addProperty("namespace", safe { models.android.namespace })
    json.addProperty("buildFolder", safe { basic.buildFolder.absolutePath })
    json.addProperty("selectedVariant", variantName)
    json.add("bootClasspath", files(safe { basic.bootClasspath }))
    safe { models.android.javaCompileOptions }?.let { options ->
      json.add("javaCompileOptions", JsonObject().apply {
        addProperty("sourceCompatibility", options.sourceCompatibility)
        addProperty("targetCompatibility", options.targetCompatibility)
      })
    }
    json.add("variants", JsonArray().apply {
      for (v in basic.variants) add(JsonObject().apply {
        addProperty("name", v.name)
        addProperty("buildType", v.buildType)
        add("productFlavors", strings(v.productFlavors))
      })
    })

    val components = JsonObject()
    if (basicVariant != null && variant != null) {
      components.add("main", componentJson(
        providers = mainProviders(basic, basicVariant),
        artifact = variant.mainArtifact,
      ))
      val unitTestArtifact = safe { variant.hostTestArtifacts["UnitTest"] } ?: safe { variant.unitTestArtifact }
      if (unitTestArtifact != null) {
        components.add("unitTest", componentJson(
          providers = testProviders(basic, basicVariant, device = false),
          artifact = unitTestArtifact,
        ))
      }
      val androidTestArtifact = safe { variant.deviceTestArtifacts["AndroidTest"] } ?: safe { variant.androidTestArtifact }
      if (androidTestArtifact != null) {
        components.add("androidTest", componentJson(
          providers = testProviders(basic, basicVariant, device = true),
          artifact = androidTestArtifact,
        ))
      }
      val testFixturesArtifact = safe { variant.testFixturesArtifact }
      if (testFixturesArtifact != null) {
        components.add("testFixtures", componentJson(
          providers = testFixturesProviders(basic, basicVariant),
          artifact = testFixturesArtifact,
        ))
      }
    }
    json.add("components", components)
    return json
  }

  private fun mainProviders(basic: BasicAndroidProject, variant: BasicVariant): List<SourceProvider> = buildList {
    safe { basic.mainSourceSet?.sourceProvider }?.let(::add)
    for (flavor in variant.productFlavors) {
      basic.productFlavorSourceSets.findContainer(flavor)?.let { safe { it.sourceProvider } }?.let(::add)
    }
    variant.buildType?.let { basic.buildTypeSourceSets.findContainer(it) }?.let { safe { it.sourceProvider } }?.let(::add)
    safe { variant.mainArtifact.multiFlavorSourceProvider }?.let(::add)
    safe { variant.mainArtifact.variantSourceProvider }?.let(::add)
  }.distinctBy { it.name }

  @Suppress("DEPRECATION")
  private fun testProviders(basic: BasicAndroidProject, variant: BasicVariant, device: Boolean): List<SourceProvider> {
    fun SourceSetContainer.testProvider(): SourceProvider? =
      if (device) safe { deviceTestSourceProviders["AndroidTest"] } ?: safe { androidTestSourceProvider }
      else safe { hostTestSourceProviders["UnitTest"] } ?: safe { unitTestSourceProvider }
    val artifact: BasicArtifact? =
      if (device) safe { variant.deviceTestArtifacts["AndroidTest"] } ?: safe { variant.androidTestArtifact }
      else safe { variant.hostTestArtifacts["UnitTest"] } ?: safe { variant.unitTestArtifact }
    return buildList {
      safe { basic.mainSourceSet }?.testProvider()?.let(::add)
      for (flavor in variant.productFlavors) basic.productFlavorSourceSets.findContainer(flavor)?.testProvider()?.let(::add)
      variant.buildType?.let { basic.buildTypeSourceSets.findContainer(it) }?.testProvider()?.let(::add)
      artifact?.let { a ->
        safe { a.multiFlavorSourceProvider }?.let(::add)
        safe { a.variantSourceProvider }?.let(::add)
      }
    }.distinctBy { it.name }
  }

  private fun testFixturesProviders(basic: BasicAndroidProject, variant: BasicVariant): List<SourceProvider> {
    val artifact: BasicArtifact? = safe { variant.testFixturesArtifact }
    return buildList {
      safe { basic.mainSourceSet?.testFixturesSourceProvider }?.let(::add)
      for (flavor in variant.productFlavors) {
        basic.productFlavorSourceSets.findContainer(flavor)?.let { safe { it.testFixturesSourceProvider } }?.let(::add)
      }
      variant.buildType?.let { basic.buildTypeSourceSets.findContainer(it) }?.let { safe { it.testFixturesSourceProvider } }?.let(::add)
      artifact?.let { a ->
        safe { a.multiFlavorSourceProvider }?.let(::add)
        safe { a.variantSourceProvider }?.let(::add)
      }
    }.distinctBy { it.name }
  }

  private fun Collection<SourceSetContainer>.findContainer(name: String): SourceSetContainer? =
    firstOrNull { safe { it.sourceProvider?.name } == name }

  private fun componentJson(providers: List<SourceProvider>, artifact: AbstractArtifact): JsonObject {
    val json = JsonObject()
    json.add("sourceProviders", JsonArray().apply {
      for (provider in providers) add(JsonObject().apply {
        addProperty("name", provider.name)
        add("java", files(safe { provider.javaDirectories }))
        add("kotlin", files(safe { provider.kotlinDirectories }))
        add("resources", files(safe { provider.resourcesDirectories }))
        add("aidl", files(safe { provider.aidlDirectories }))
      })
    })
    json.add("generatedSourceFolders", files(safe { artifact.generatedSourceFolders }))
    json.add("classesFolders", files(safe { artifact.classesFolders }))
    json.add("generatedClassPaths", JsonObject().apply {
      safe { artifact.generatedClassPaths }?.forEach { (key, file) -> addProperty(key, file.absolutePath) }
    })
    json.addProperty("compileTaskName", safe { artifact.compileTaskName })
    json.add("ideSetupTaskNames", strings(safe { artifact.ideSetupTaskNames }))
    (artifact as? AndroidArtifact)?.let { android ->
      json.addProperty("sourceGenTaskName", safe { android.sourceGenTaskName })
    }
    return json
  }

  private fun files(files: Collection<File>?): JsonArray =
    JsonArray().apply { files?.forEach { add(it.absolutePath) } }

  private fun strings(values: Collection<String>?): JsonArray =
    JsonArray().apply { values?.forEach { add(it) } }

  private fun problem(path: String, stage: String, message: String) = JsonObject().apply {
    addProperty("project", path)
    addProperty("stage", stage)
    addProperty("message", message)
  }

  private inline fun <T> safe(block: () -> T): T? = try {
    block()
  } catch (_: Exception) {
    null
  }

  private fun Throwable.describe(): String =
    generateSequence(this) { it.cause }.joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }.take(2000)
}
