package koda.sync

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GenerationTasksTest {

  private fun sampleModel() = JsonParser.parseString(
    """
    {
      "projects": [
        {
          "path": ":app",
          "android": {
            "selectedVariant": "debug",
            "components": {
              "main": {
                "classesFolders": [
                  "/repo/app/build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/debug/processDebugResources/R.jar"
                ],
                "sourceGenTaskName": "generateDebugSources",
                "ideSetupTaskNames": [
                  "generateDebugSources",
                  "generateSafeArgsDebug",
                  "compileDebugKotlin"
                ]
              },
              "unitTest": {
                "classesFolders": [],
                "sourceGenTaskName": "generateDebugUnitTestSources",
                "ideSetupTaskNames": ["generateDebugUnitTestSources"]
              },
              "androidTest": {
                "classesFolders": [],
                "sourceGenTaskName": "generateDebugAndroidTestSources",
                "ideSetupTaskNames": []
              }
            }
          },
          "extras": {
            "kind": "android",
            "tasks": [
              "generateDebugBuildConfig",
              "processDebugResources",
              "generateDebugRFile",
              "generateDebugSources",
              "kspDebugKotlin",
              "kspDebugUnitTestKotlin",
              "kaptDebugAndroidTestKotlin"
            ]
          }
        },
        {
          "path": ":domain",
          "extras": {
            "kind": "jvm",
            "tasks": [
              "kspKotlin",
              "kaptKotlin",
              "kspTestKotlin"
            ]
          }
        }
      ]
    }
    """.trimIndent(),
  ).asJsonObject

  @Test
  fun `none mode returns no tasks`() {
    assertEquals(emptyList(), generationTasks(sampleModel(), "none"))
  }

  @Test
  fun `light mode includes R, BuildConfig, safe ideSetup tasks and skips heavy sources and JVM KSP`() {
    val tasks = generationTasks(sampleModel(), "light")
    assertEquals(
      listOf(
        ":app:generateDebugBuildConfig",
        ":app:processDebugResources",
        ":app:generateSafeArgsDebug",
      ),
      tasks,
    )
  }

  @Test
  fun `full mode includes AGP sourceGen, ideSetup, Android main and test KSP kapt, and pure JVM KSP kapt`() {
    val tasks = generationTasks(sampleModel(), "full")
    assertTrue(":app:generateDebugBuildConfig" in tasks)
    assertTrue(":app:processDebugResources" in tasks)
    assertTrue(":app:generateSafeArgsDebug" in tasks)
    assertTrue(":app:generateDebugSources" in tasks)
    assertTrue(":app:generateDebugUnitTestSources" in tasks)
    assertTrue(":app:generateDebugAndroidTestSources" in tasks)
    assertTrue(":app:kspDebugKotlin" in tasks)
    assertTrue(":app:kspDebugUnitTestKotlin" in tasks)
    assertTrue(":app:kaptDebugAndroidTestKotlin" in tasks)
    assertTrue(":domain:kspKotlin" in tasks)
    assertTrue(":domain:kaptKotlin" in tasks)
    assertTrue(":domain:kspTestKotlin" in tasks)
    assertFalse(":app:compileDebugKotlin" in tasks)
    assertFalse(":app:generateDebugRFile" in tasks)
  }

  @Test
  fun `withParallelDefault enables parallel unless user explicitly configured it`() {
    assertEquals(
      listOf("-Dorg.gradle.parallel=true", "-Dorg.gradle.tooling.parallel=true"),
      withParallelDefault(emptyList()),
    )
    assertEquals(
      listOf("-Dorg.gradle.parallel=true", "-Dorg.gradle.tooling.parallel=true", "--offline"),
      withParallelDefault(listOf("--offline")),
    )
    assertEquals(listOf("--no-parallel"), withParallelDefault(listOf("--no-parallel")))
    assertEquals(listOf("-Dorg.gradle.parallel=false"), withParallelDefault(listOf("-Dorg.gradle.parallel=false")))
    assertEquals(
      listOf("-Dorg.gradle.tooling.parallel=true", "--parallel"),
      withParallelDefault(listOf("--parallel")),
    )
    assertEquals(
      listOf("-Dorg.gradle.parallel=true", "-Dorg.gradle.tooling.parallel=false"),
      withParallelDefault(listOf("-Dorg.gradle.tooling.parallel=false")),
    )
  }
}
