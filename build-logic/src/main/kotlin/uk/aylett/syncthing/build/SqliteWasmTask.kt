/*
 * Copyright 2026 Andrew Aylett
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package uk.aylett.syncthing.build

import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

/** Compiles SQLite's C source, with our VFS, to a WASM module. Needs `go` and `zig`. */
@CacheableTask
abstract class SqliteWasmTask : DefaultTask() {
  /** Our C code, and the go.mod that pins SQLite's. */
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val nativeDirectory: DirectoryProperty

  /** Names of the C functions to export. */
  @get:Input
  abstract val exports: ListProperty<String>

  /** SQLite's compile-time options, without the `-D`. */
  @get:Input
  abstract val defines: ListProperty<String>

  @get:OutputFile
  abstract val wasmFile: RegularFileProperty

  @get:Inject
  abstract val exec: ExecOperations

  @TaskAction
  fun compile() {
    val native = nativeDirectory.get().asFile
    val download = ByteArrayOutputStream()
    exec.exec {
      workingDir = native
      commandLine("go", "mod", "download", "-json", "github.com/mattn/go-sqlite3")
      standardOutput = download
    }
    val module = JsonSlurper().parse(download.toByteArray()) as Map<*, *>
    val upstream = File(module["Dir"] as String)

    // go-sqlite3 renames the amalgamation; our code includes it by its usual name.
    val include = temporaryDir.resolve("include").apply { mkdirs() }
    upstream.resolve("sqlite3-binding.h").copyTo(include.resolve("sqlite3.h"), overwrite = true)

    exec.exec {
      environment("ZIG_GLOBAL_CACHE_DIR", temporaryDir.resolve("zig-cache").path)
      environment("ZIG_LOCAL_CACHE_DIR", temporaryDir.resolve("zig-cache").path)
      commandLine(
        listOf(
          "zig",
          "cc",
          "--target=wasm32-wasi",
          "-mexec-model=reactor",
          // Optimising for size halves the biggest functions, which the JVM limits to 64KB each.
          "-Os",
          "-s",
          "-I$include",
          "-Wl,-z,stack-size=1048576",
          "-o",
          wasmFile.get().asFile.path,
          upstream.resolve("sqlite3-binding.c").path,
          native.resolve("vfs.c").path,
        ) + defines.get().map { "-D$it" } + exports.get().map { "-Wl,--export=$it" },
      )
    }
  }
}
