import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  kotlin("jvm") version "2.5.0"
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
  options.release.set(17)
}

kotlin {
  compilerOptions {
    jvmTarget.set(JvmTarget.JVM_17)
    freeCompilerArgs.add("-Xjdk-release=17")
  }
}

dependencies {
  implementation("org.gradle:gradle-tooling-api:9.9.3")
  implementation("com.android.tools.build:builder-model:9.5.3")
  implementation("com.google.code.gson:gson:2.15.0")
  testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }

tasks.jar {
  archiveFileName.set("koda-sync.jar")
  manifest {
    attributes(
      "Main-Class" to "koda.sync.MainKt",
      "Multi-Release" to "true",
    )
  }
  dependsOn(configurations.runtimeClasspath)
  from(configurations.runtimeClasspath.map { files -> files.map { if (it.isDirectory) it else zipTree(it) } })
  duplicatesStrategy = DuplicatesStrategy.EXCLUDE
  exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/*/module-info.class", "module-info.class")
}

val copyToServer = tasks.register<Copy>("copyToServer") {
  from(tasks.jar)
  into(layout.projectDirectory.dir("../server"))
}
tasks.assemble { dependsOn(copyToServer) }
