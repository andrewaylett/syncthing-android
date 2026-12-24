import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import uk.aylett.syncthing.build.SyncthingWasmTask

plugins {
  alias(libs.plugins.kotlin.jvm)
  id("uk.aylett.syncthing.wasm")
}

val syncthingWasm by tasks.registering(SyncthingWasmTask::class) {
  goDirectory = layout.projectDirectory.dir("go")
  checkout = layout.buildDirectory.dir("syncthing/source")
  goOverlay = layout.buildDirectory.dir("syncthing/go")
  wasmFile = layout.buildDirectory.file("syncthing/syncthing.wasm")
  buildTags =
    listOf(
      "noupgrade",
      // Upstream's way of leaving out its default SQLite driver, so that we can supply one.
      "wazero",
    )
}

wasm {
  wasmFile = syncthingWasm.flatMap { it.wasmFile }
  moduleName = "uk.aylett.syncthing.engine.wasm.SyncthingModule"
  // Each of these runs once, at start-up, to fill in a table.
  interpreted =
    listOf(
      "buf.build_go_protovalidate.init",
      "cel.dev_cel_go_common_stdlib.initStandard",
      "github.com_syncthing_syncthing_lib_api_auto.Assets",
      "unicode.map.init.2",
    )
}

kotlin {
  compilerOptions {
    jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
  }
}

tasks.withType<JavaCompile>().configureEach {
  options.release = 17
}

dependencies {
  api(libs.kotlinx.coroutines.core)
  implementation(libs.endive.runtime)
  implementation(libs.endive.wasi)
  implementation(libs.kotlinx.serialization.json)
  implementation(project(":sqlite"))

  testImplementation(libs.junit.jupiter)
  testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
  useJUnitPlatform()
  // Enough for two Syncthings.
  maxHeapSize = "2g"
  // The reports cannot be seen from a job's log.
  testLogging { exceptionFormat = TestExceptionFormat.FULL }
}
