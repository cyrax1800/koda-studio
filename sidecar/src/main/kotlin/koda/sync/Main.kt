package koda.sync

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.gradle.tooling.CancellationTokenSource
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProgressListener
import org.gradle.tooling.ProjectConnection
import java.io.File
import java.io.PrintStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

private class Options(
  val projectDir: File,
  val initScript: File,
  val out: File,
  val variant: String?,
  val javaHome: File?,
  val generate: String,
  val gradleArgs: List<String>,
  val stopDaemon: Boolean,
  val downloadSources: Boolean,
)

private val events: PrintStream = PrintStream(System.out, true, Charsets.UTF_8)

private val ANDROID_COMPONENTS = listOf("main", "unitTest", "androidTest", "testFixtures")

private val JVM_FULL_TASKS = listOf(
  "kspKotlin",
  "kaptKotlin",
  "kspTestKotlin",
  "kaptTestKotlin",
  "kspKotlinJvm",
  "kspTestKotlinJvm",
  "kspCommonMainKotlinMetadata",
  "generateProto",
  "generateTestProto",
)

fun main(args: Array<String>) {
  val options = try {
    parseOptions(args)
  } catch (e: IllegalArgumentException) {
    emit("error", "stage" to "arguments", "message" to (e.message ?: "bad arguments"))
    exitProcess(2)
  }
  System.setOut(PrintStream(System.err, true, Charsets.UTF_8))

  val cancellation = GradleConnector.newCancellationTokenSource()
  val finished = CountDownLatch(1)
  val normalExit = AtomicBoolean(false)
  val shuttingDown = AtomicBoolean(false)

  Runtime.getRuntime().addShutdownHook(Thread {
    if (normalExit.get()) return@Thread
    shuttingDown.set(true)
    cancellation.cancel()
    finished.await(5, TimeUnit.SECONDS)
  })

  val connector = GradleConnector.newConnector().forProjectDirectory(options.projectDir)
  val exitCode = try {
    val connection = connector.connect()
    try {
      sync(connection, options, cancellation)
    } finally {
      if (options.stopDaemon) {
        emit("phase", "name" to "stop-daemon")
        runCatching { connector.disconnect() }.onFailure {
          emit("warning", "message" to "Could not stop the Gradle daemon: ${it.describe()}")
        }
      }
      try {
        connection.close()
      } catch (_: Throwable) {
      }
    }
  } catch (e: Throwable) {
    if (!shuttingDown.get()) {
      emit("error", "stage" to "sync", "message" to e.describe())
    }
    1
  } finally {
    normalExit.set(true)
    finished.countDown()
  }
  if (!shuttingDown.get()) {
    exitProcess(exitCode)
  }
}

private fun sync(
  connection: ProjectConnection,
  options: Options,
  cancellation: CancellationTokenSource,
): Int {
  emit("phase", "name" to "model")
  val parallelArgs = withParallelDefault(options.gradleArgs)
  val modelArguments = buildList {
    add("--init-script"); add(options.initScript.absolutePath)
    add("--no-configuration-cache")
    add("-Dorg.gradle.configureondemand=false")
    add("-Pandroid.injected.build.model.only=true")
    add("-Pandroid.injected.build.model.only.advanced=true")
    add("-Pandroid.injected.build.model.only.versioned=3")
    add("-Pandroid.injected.build.model.v2=true")
    add("-Pandroid.injected.invoked.from.ide=true")
    add("-Pandroid.injected.build.model.disable.src.download=true")
    if (options.downloadSources) add("-Pkoda.downloadSources=true")
    addAll(parallelArgs)
  }
  val modelJson = connection.action(SyncAction(options.variant)).also { action ->
    action.withArguments(modelArguments)
    options.javaHome?.let(action::setJavaHome)
    action.setStandardOutput(System.err)
    action.setStandardError(System.err)
    action.addProgressListener(ProgressListener { event -> progress(event.description) })
    action.withCancellationToken(cancellation.token())
  }.run()

  val model = JsonParser.parseString(modelJson).asJsonObject
  if (!model.has("javaHome") || model.get("javaHome").isJsonNull) {
    options.javaHome?.let { model.addProperty("javaHome", it.absolutePath) }
  }
  options.out.parentFile?.mkdirs()
  options.out.writeText(model.toString())
  emit("model", "path" to options.out.absolutePath)

  if (options.generate != "none") {
    val tasks = generationTasks(model, options.generate)
    emit("phase", "name" to "generate", "tasks" to tasks)
    if (tasks.isNotEmpty()) {
      try {
        connection.newBuild().also { build ->
          build.forTasks(*tasks.toTypedArray())
          build.withArguments(buildList { add("--continue"); addAll(parallelArgs) })
          options.javaHome?.let(build::setJavaHome)
          build.setStandardOutput(System.err)
          build.setStandardError(System.err)
          build.addProgressListener(ProgressListener { event -> progress(event.description) })
          build.withCancellationToken(cancellation.token())
        }.run()
      } catch (e: Exception) {
        emit("warning", "stage" to "generate", "message" to e.describe())
      }
    }
  }
  emit("done", "path" to options.out.absolutePath)
  return 0
}

internal fun withParallelDefault(gradleArgs: List<String>): List<String> {
  val parallelDisabled = gradleArgs.any { it == "--no-parallel" || it == "-Dorg.gradle.parallel=false" }
  val hasParallel = gradleArgs.any {
    it == "--no-parallel" || it == "--parallel" || it.startsWith("-Dorg.gradle.parallel=")
  }
  val hasToolingParallel = gradleArgs.any { it.startsWith("-Dorg.gradle.tooling.parallel=") }
  val prefix = buildList {
    if (!hasParallel) add("-Dorg.gradle.parallel=true")
    if (!hasToolingParallel && !parallelDisabled) add("-Dorg.gradle.tooling.parallel=true")
  }
  return prefix + gradleArgs
}

internal fun generationTasks(model: JsonObject, full: Boolean): List<String> =
  generationTasks(model, if (full) "full" else "light")

internal fun generationTasks(model: JsonObject, generate: String): List<String> {
  if (generate == "none") return emptyList()
  val full = generate == "full"
  val projects = model.getAsJsonArray("projects") ?: return emptyList()
  val tasks = mutableListOf<String>()

  for (projectElement in projects) {
    val project = projectElement.asJsonObject
    val path = project.get("path")?.takeIf { !it.isJsonNull }?.asString ?: continue
    val prefix = if (path == ":") "" else path
    val extras = project.getAsJsonObject("extras")
    val existing = extras?.getAsJsonArray("tasks")?.map { it.asString }?.toSet().orEmpty()
    val android = project.getAsJsonObject("android")

    if (android != null) {
      val variant = android.get("selectedVariant")?.takeIf { !it.isJsonNull }?.asString ?: continue
      val v = variant.replaceFirstChar { it.uppercaseChar() }
      val selected = LinkedHashSet<String>()

      val guessedLight = mutableListOf("generate${v}BuildConfig", "compile${v}Aidl", "dataBindingGenBaseClasses$v")
      val rTask = rTaskName(android)
      if (rTask != null) {
        guessedLight += rTask
      } else {
        guessedLight += "generate${v}RFile"
        guessedLight += "process${v}Resources"
      }
      for (name in guessedLight) {
        if (name in existing) selected += name
      }

      val components = android.getAsJsonObject("components")
      val mainComponent = components?.getAsJsonObject("main")
      val mainSourceGen = mainComponent?.get("sourceGenTaskName")?.takeIf { !it.isJsonNull }?.asString
      mainComponent?.getAsJsonArray("ideSetupTaskNames")?.forEach { elem ->
        val name = elem.asString
        if (isSafeTaskName(name) && name != mainSourceGen && !isHeavyTask(name)) {
          selected += name
        }
      }

      if (full) {
        for (kind in ANDROID_COMPONENTS) {
          val comp = components?.getAsJsonObject(kind) ?: continue
          comp.get("sourceGenTaskName")?.takeIf { !it.isJsonNull }?.asString?.let { name ->
            if (isSafeTaskName(name) && !isCompileTask(name)) selected += name
          }
          comp.getAsJsonArray("ideSetupTaskNames")?.forEach { elem ->
            val name = elem.asString
            if (isSafeTaskName(name) && !isCompileTask(name)) selected += name
          }
        }
        val guessedFull = listOf(
          "generate${v}Sources",
          "ksp${v}Kotlin",
          "kapt${v}Kotlin",
          "ksp${v}UnitTestKotlin",
          "kapt${v}UnitTestKotlin",
          "ksp${v}AndroidTestKotlin",
          "kapt${v}AndroidTestKotlin",
          "ksp${v}TestFixturesKotlin",
          "kapt${v}TestFixturesKotlin",
        )
        for (name in guessedFull) {
          if (name in existing) selected += name
        }
      }

      for (name in selected) tasks += "$prefix:$name"
    } else if (full && existing.isNotEmpty()) {
      for (name in JVM_FULL_TASKS) {
        if (name in existing) tasks += "$prefix:$name"
      }
    }
  }
  return tasks
}

private fun isSafeTaskName(name: String): Boolean =
  name.isNotBlank() && ':' !in name && name.none(Char::isWhitespace)

private fun isCompileTask(name: String): Boolean =
  name.startsWith("compile") && (name.endsWith("Kotlin") || name.endsWith("Java") || name.endsWith("JavaWithJavac"))

private fun isHeavyTask(name: String): Boolean =
  isCompileTask(name) || name.startsWith("ksp") || name.startsWith("kapt") ||
    (name.startsWith("generate") && name.endsWith("Sources"))

private fun rTaskName(android: JsonObject): String? {
  val folders: JsonArray = android.getAsJsonObject("components")?.getAsJsonObject("main")
    ?.getAsJsonArray("classesFolders") ?: return null
  return folders.map { File(it.asString) }.firstOrNull { it.name == "R.jar" }?.parentFile?.name
}

private fun parseOptions(args: Array<String>): Options {
  var projectDir: File? = null
  var initScript: File? = null
  var out: File? = null
  var variant: String? = null
  var javaHome: File? = null
  var generate = "light"
  var stopDaemon = false
  var downloadSources = false
  val gradleArgs = mutableListOf<String>()
  var i = 0
  fun value(): String = args.getOrNull(++i) ?: throw IllegalArgumentException("missing value for ${args[i - 1]}")
  while (i < args.size) {
    when (args[i]) {
      "--project-dir" -> projectDir = File(value())
      "--init-script" -> initScript = File(value())
      "--out" -> out = File(value())
      "--variant" -> variant = value().ifBlank { null }
      "--java-home" -> javaHome = File(value())
      "--generate" -> generate = value().also { require(it in setOf("none", "light", "full")) { "--generate must be none|light|full" } }
      "--gradle-arg" -> gradleArgs += value()
      "--stop-daemon" -> stopDaemon = true
      "--download-sources" -> downloadSources = true
      else -> throw IllegalArgumentException("unknown argument ${args[i]}")
    }
    i++
  }
  return Options(
    projectDir = projectDir ?: throw IllegalArgumentException("--project-dir is required"),
    initScript = initScript ?: throw IllegalArgumentException("--init-script is required"),
    out = out ?: throw IllegalArgumentException("--out is required"),
    variant = variant,
    javaHome = javaHome,
    generate = generate,
    gradleArgs = gradleArgs,
    stopDaemon = stopDaemon,
    downloadSources = downloadSources,
  )
}

private val lastProgress = AtomicLong(0L)

private fun progress(message: String) {
  if (message.isBlank()) return
  val now = System.currentTimeMillis()
  val prev = lastProgress.get()
  if (now - prev < 250 || !lastProgress.compareAndSet(prev, now)) return
  emit("progress", "message" to message)
}

private fun emit(event: String, vararg fields: Pair<String, Any?>) {
  val json = JsonObject()
  json.addProperty("event", event)
  for ((key, value) in fields) {
    when (value) {
      null -> {}
      is List<*> -> json.add(key, JsonArray().apply { value.forEach { add(it.toString()) } })
      else -> json.addProperty(key, value.toString())
    }
  }
  synchronized(events) { events.println(json.toString()) }
}

private fun Throwable.describe(): String =
  generateSequence(this) { it.cause }.joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }.take(4000)
