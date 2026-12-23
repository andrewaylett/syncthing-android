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

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import java.util.Properties
import javax.inject.Inject

/** Builds upstream Syncthing, with our changes, as a WASI program. Needs `git` and `go`. */
@CacheableTask
abstract class SyncthingWasmTask : DefaultTask() {
  /**
   * What to build: `upstream.properties` names the commit, `patches` are applied to it in order,
   * and `files` are copied over the result.
   */
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val goDirectory: DirectoryProperty

  @get:Input
  abstract val buildTags: ListProperty<String>

  /** Upstream's repository, kept between builds to save fetching it again. */
  @get:LocalState
  abstract val checkout: DirectoryProperty

  @get:OutputFile
  abstract val wasmFile: RegularFileProperty

  @get:Inject
  abstract val exec: ExecOperations

  @TaskAction
  fun compile() {
    val source = checkout.get().asFile
    val go = goDirectory.get().asFile
    val upstream =
      Properties().apply { go.resolve("upstream.properties").inputStream().use(::load) }

    checkOut(source, upstream.getProperty("commit"))
    go
      .resolve("patches")
      .listFiles { file -> file.extension == "patch" }
      .orEmpty()
      .sorted()
      .forEach { run(source, "git", "apply", it.path) }
    go.resolve("files").copyRecursively(source, overwrite = true)

    // Packs the web GUI into Go source. This runs on the build machine, so is not cross-compiled.
    run(source, "go", "run", "build.go", "assets")

    val variables =
      listOf("Version" to upstream.getProperty("version"), "User" to "syncthing-android")
        .joinToString(" ") { (name, value) ->
          "-X github.com/syncthing/syncthing/lib/build.$name=$value"
        }
    run(
      source,
      "go",
      "build",
      "-trimpath",
      "-tags=${buildTags.get().joinToString(",")}",
      // Function names are kept (there is no -s) as TranslateWasmTask reports problems with them.
      "-ldflags=-w $variables",
      "-o",
      wasmFile.get().asFile.path,
      "./cmd/syncthing-wasm",
      environment = mapOf("GOOS" to "wasip1", "GOARCH" to "wasm"),
    )
  }

  private fun checkOut(
    source: File,
    commit: String,
  ) {
    source.mkdirs()
    if (!source.resolve(".git").exists()) {
      run(source, "git", "init", "--quiet")
    }
    // Naming the commit rather than a tag means that git verifies what it fetches.
    run(source, "git", "fetch", "--quiet", "--depth=1", UPSTREAM, commit)
    run(source, "git", "checkout", "--quiet", "--force", "--detach", commit)
    run(source, "git", "clean", "--quiet", "-ffdx")
  }

  private fun run(
    directory: File,
    vararg command: String,
    environment: Map<String, String> = emptyMap(),
  ) {
    exec.exec {
      workingDir = directory
      commandLine(*command)
      environment(environment)
    }
  }

  private companion object {
    const val UPSTREAM = "https://github.com/syncthing/syncthing"
  }
}
