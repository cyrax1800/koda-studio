plugins {
    kotlin("jvm")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

repositories {
    mavenCentral()
}

val ktlintVersion = "1.8.0"

dependencies {
    implementation("com.pinterest.ktlint:ktlint-rule-engine:$ktlintVersion")
    implementation("com.pinterest.ktlint:ktlint-ruleset-standard:$ktlintVersion")
    runtimeOnly("org.slf4j:slf4j-nop:2.0.20")
}
