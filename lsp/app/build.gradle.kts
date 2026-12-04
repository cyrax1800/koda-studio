import java.time.Duration
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.commons.ClassRemapper
import org.jetbrains.org.objectweb.asm.commons.Remapper

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    application
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
        optIn.addAll(
            "org.jetbrains.kotlin.analysis.api.KaPlatformInterface",
            "org.jetbrains.kotlin.analysis.api.KaExperimentalApi",
            "org.jetbrains.kotlin.analysis.api.KaImplementationDetail",
            "org.jetbrains.kotlin.analysis.api.KaIdeApi",
            "org.jetbrains.kotlin.analysis.api.KaNonPublicApi",
            "org.jetbrains.kotlin.analysis.api.KaSpiExtensionPoint",
            "org.jetbrains.kotlin.analysis.low.level.api.fir.LLFirInternals",
            "org.jetbrains.kotlin.config.CompilerConfiguration.Internals",
            "org.jetbrains.kotlin.CoreEnvironmentDeprecation",
            "org.jetbrains.kotlin.K1Deprecation",
            "org.jetbrains.kotlin.psi.KtImplementationDetail",
            "org.jetbrains.kotlin.psi.KtPlatformInterface",
        )
    }
}

application {
    applicationName = "kotlin-lsp"
    mainClass = "org.kotlinlsp.MainKt"
    version = "2.0"
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
        "-XX:+UseG1GC",
        "-XX:+UseStringDeduplication",
    )
}

val analysisApiVersion = "2.5.0"
val intellijVersion = "261.24374.151"

repositories {
    mavenCentral()
    maven(url = "https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
    maven(url = "https://www.jetbrains.com/intellij-repository/releases")
    maven(url = "https://cache-redirector.jetbrains.com/intellij-third-party-dependencies")
    maven(url = "https://repo.gradle.org/gradle/libs-releases")
}

val intellijOriginal: Configuration = configurations.create("intellijOriginal") { isTransitive = false }
val compilerPlugins: Configuration = configurations.create("compilerPlugins") { isTransitive = false }
val formatter: Configuration = configurations.create("formatter")

@CacheableTask
abstract class TransformIntellijDeps : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val inputJars: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun transform() {
        val marker = "IntellijCoroutines".toByteArray(Charsets.US_ASCII)
        val remapper = object : Remapper() {
            override fun map(internalName: String): String =
                if (internalName == "kotlinx/coroutines/internal/intellij/IntellijCoroutines") "com/intellij/util/IntelliJCoroutinesFacade"
                else super.map(internalName)
        }
        val out = outputDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        inputJars.forEach { jarFile ->
            val target = out.resolve(jarFile.name)
            var needsRewrite = false
            ZipFile(jarFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.endsWith(".class")) {
                        val bytes = zip.getInputStream(entry).readBytes()
                        if (containsSubarray(bytes, marker)) {
                            needsRewrite = true
                            break
                        }
                    }
                }
            }
            if (!needsRewrite) {
                jarFile.copyTo(target, overwrite = true)
                return@forEach
            }
            ZipOutputStream(target.outputStream()).use { zos ->
                ZipFile(jarFile).use { zip ->
                    for (entry in zip.entries()) {
                        zos.putNextEntry(ZipEntry(entry.name))
                        if (!entry.isDirectory) {
                            val bytes = zip.getInputStream(entry).readBytes()
                            zos.write(
                                if (entry.name.endsWith(".class") && containsSubarray(bytes, marker)) {
                                    val writer = ClassWriter(0)
                                    ClassReader(bytes).accept(ClassRemapper(writer, remapper), 0)
                                    writer.toByteArray()
                                } else bytes
                            )
                        }
                        zos.closeEntry()
                    }
                }
            }
        }
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        val limit = haystack.size - needle.size
        if (limit < 0) return false
        val first = needle[0]
        var i = 0
        while (i <= limit) {
            if (haystack[i] == first) {
                var matched = true
                for (j in 1 until needle.size) {
                    if (haystack[i + j] != needle[j]) {
                        matched = false
                        break
                    }
                }
                if (matched) return true
            }
            i++
        }
        return false
    }
}

val transformedIntellijDeps = tasks.register<TransformIntellijDeps>("transformedIntellijDeps") {
    inputJars.from(intellijOriginal)
    outputDir.set(layout.buildDirectory.dir("transformedIntellijDeps"))
}

dependencies {
    listOf(
        "com.jetbrains.intellij.platform:util-rt",
        "com.jetbrains.intellij.platform:util-class-loader",
        "com.jetbrains.intellij.platform:util-text-matching",
        "com.jetbrains.intellij.platform:util",
        "com.jetbrains.intellij.platform:util-base",
        "com.jetbrains.intellij.platform:util-base-multiplatform",
        "com.jetbrains.intellij.platform:util-multiplatform",
        "com.jetbrains.intellij.platform:util-coroutines",
        "com.jetbrains.intellij.platform:util-progress",
        "com.jetbrains.intellij.platform:util-jdom",
        "com.jetbrains.intellij.platform:util-xml-dom",
        "com.jetbrains.intellij.platform:util-diff",
        "com.jetbrains.intellij.platform:core",
        "com.jetbrains.intellij.platform:core-impl",
        "com.jetbrains.intellij.platform:extensions",
        "com.jetbrains.intellij.platform:diagnostic",
        "com.jetbrains.intellij.platform:diagnostic-telemetry",
        "com.jetbrains.intellij.platform:eel",
        "com.jetbrains.intellij.platform:plugin-system-parser-impl",
        "com.jetbrains.intellij.platform:syntax",
        "com.jetbrains.intellij.platform:syntax-extensions",
        "com.jetbrains.intellij.platform:syntax-psi",
        "com.jetbrains.intellij.platform:syntax-i18-n",
        "com.jetbrains.intellij.platform:syntax-util",
        "com.jetbrains.intellij.java:java-frontback-psi",
        "com.jetbrains.intellij.java:java-frontback-psi-impl",
        "com.jetbrains.intellij.java:java-psi",
        "com.jetbrains.intellij.java:java-psi-impl",
        "com.jetbrains.intellij.java:java-syntax",
        "com.jetbrains.intellij.java:java-indexing-impl",
    ).forEach { intellijOriginal("$it:$intellijVersion") }
    implementation(files(transformedIntellijDeps.map { it.outputDir.asFileTree }))

    listOf(
        "org.jetbrains.kotlin:analysis-api-k2-for-ide",
        "org.jetbrains.kotlin:analysis-api-for-ide",
        "org.jetbrains.kotlin:low-level-api-fir-for-ide",
        "org.jetbrains.kotlin:analysis-api-platform-interface-for-ide",
        "org.jetbrains.kotlin:symbol-light-classes-for-ide",
        "org.jetbrains.kotlin:analysis-api-standalone-for-ide",
        "org.jetbrains.kotlin:analysis-api-impl-base-for-ide",
        "org.jetbrains.kotlin:kotlin-compiler-common-for-ide",
        "org.jetbrains.kotlin:kotlin-compiler-fir-for-ide",
        "org.jetbrains.kotlin:kotlin-compiler-fe10-for-ide",
        "org.jetbrains.kotlin:kotlin-compiler-ir-for-ide",
    ).forEach { implementation("$it:$analysisApiVersion") { isTransitive = false } }
    listOf(
        "org.jetbrains.kotlin:compose-compiler-plugin-for-ide",
        "org.jetbrains.kotlin:kotlinx-serialization-compiler-plugin-for-ide",
        "org.jetbrains.kotlin:parcelize-compiler-plugin-for-ide",
    ).forEach { compilerPlugins("$it:$analysisApiVersion") }
    formatter(project(":formatter"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:$analysisApiVersion")
    implementation("org.jetbrains.kotlin:kotlin-reflect:$analysisApiVersion")
    implementation("org.vineflower:vineflower:1.12.0")

    implementation("org.jetbrains.kotlinx:kotlinx-collections-immutable-jvm:0.5.1")
    implementation("com.google.guava:guava:33.8.0-jre")
    implementation("one.util:streamex:0.7.2")
    implementation("org.jetbrains.intellij.deps:asm-all:9.0")
    implementation("org.codehaus.woodstox:stax2-api:4.2.1") { isTransitive = false }
    implementation("com.fasterxml:aalto-xml:1.3.0") { isTransitive = false }
    implementation("com.github.ben-manes.caffeine:caffeine:2.9.3")
    implementation("org.jetbrains.intellij.deps.jna:jna:5.9.0.26") { isTransitive = false }
    implementation("org.jetbrains.intellij.deps.jna:jna-platform:5.9.0.26") { isTransitive = false }
    implementation("org.jetbrains.intellij.deps:trove4j:1.0.20200330") { isTransitive = false }
    implementation("org.jetbrains.intellij.deps:log4j:1.2.17.2") { isTransitive = false }
    implementation("org.jetbrains.intellij.deps:jdom:2.0.6") { isTransitive = false }
    implementation("javax.inject:javax.inject:1")
    implementation("org.lz4:lz4-java:1.7.1") { isTransitive = false }
    implementation("org.jetbrains.intellij.deps.fastutil:intellij-deps-fastutil:8.5.14-jb1") { isTransitive = false }
    implementation("org.jetbrains:annotations:24.1.0")
    implementation("io.opentelemetry:opentelemetry-api:1.34.1") { isTransitive = false }

    implementation("org.eclipse.lsp4j:org.eclipse.lsp4j:1.0.0")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("org.rocksdb:rocksdbjni:11.14.0")
    implementation("org.gradle:gradle-tooling-api:9.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-protobuf:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.mockito:mockito-core:5.25.0")
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile>().configureEach { options.release = 21 }

tasks.test {
    listOf("libres.modules", "libres.file").forEach { key -> project.findProperty(key)?.let { systemProperty(key, it) } }
    systemProperty("kotlinlsp.compilerPlugins", compilerPlugins.asPath)
    systemProperty("kotlinlsp.formatter", formatter.asPath)
    systemProperty("koda.native.dir", layout.buildDirectory.dir("native").get().asFile.absolutePath)
    val isCI = project.findProperty("isCI") as? String
    if (!isCI.isNullOrBlank()) {
        useJUnitPlatform {
            includeTags("CI")
        }
    } else {
        useJUnitPlatform()
    }

    forkEvery = 1
    maxParallelForks = 1
    timeout = Duration.ofMinutes(8)
    jvmArgs("-XX:+EnableDynamicAgentLoading", "--enable-native-access=ALL-UNNAMED")

    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
        showStandardStreams = true

        events("passed", "skipped", "failed")
    }
}

tasks.jar {
    manifest {
        attributes(
            "Implementation-Version" to project.version
        )
    }
}

distributions {
    main {
        contents {
            into("license") {
                from("../LICENSE")
                from("../NOTICE")
            }
            into("license/thirdparty") {
                from("../licenses")
            }
            into("plugins") {
                from(compilerPlugins)
            }
            into("formatter") {
                from(formatter)
            }
            into("native") {
                from(layout.buildDirectory.dir("native")) {
                    include("libkoda_wordindex.*")
                }
            }
        }
    }
}
