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
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import run.endive.build.time.compiler.Config
import run.endive.build.time.compiler.Generator
import run.endive.compiler.InterpreterFallback
import run.endive.wasm.Parser

/**
 * Translates a WASM module into JVM bytecode.
 *
 * Endive can do this at runtime, but Android cannot load JVM bytecode it did not dex, so it has to
 * happen here, where the result can go through D8 with everything else.
 */
@CacheableTask
abstract class TranslateWasmTask : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val wasmFile: RegularFileProperty

  /** Fully-qualified name of the generated loader class. */
  @get:Input
  abstract val moduleName: Property<String>

  /**
   * Fully-qualified prefix of the generated classes that wrap the module's exports. Leave it unset
   * for none: Go imports some functions twice, which Endive turns into code that will not compile.
   */
  @get:Input
  @get:Optional
  abstract val moduleInterface: Property<String>

  /**
   * Names of functions that may be left to the interpreter, because they are too big for a JVM
   * method and too rarely run for it to matter. Any other such function fails the build: it would
   * be some fifty times slower, which is easy to miss.
   */
  @get:Input
  abstract val interpreted: SetProperty<String>

  /** Translated function bodies. These are already bytecode, so are jarred, not compiled. */
  @get:OutputDirectory
  abstract val classesDirectory: DirectoryProperty

  /** The loader and wrapper classes, which are plain Java and still need compiling. */
  @get:OutputDirectory
  abstract val sourcesDirectory: DirectoryProperty

  /** The stripped module, which the loader reads for types, memory layout and data segments. */
  @get:OutputDirectory
  abstract val resourcesDirectory: DirectoryProperty

  @TaskAction
  fun translate() {
    val outputs = listOf(classesDirectory, sourcesDirectory, resourcesDirectory)
    outputs.forEach { it.get().asFile.deleteRecursively() }

    val generator =
      Generator(
        Config
          .builder()
          .withWasmFile(wasmFile.get().asFile.toPath())
          .withName(moduleName.get())
          .withModuleInterface(moduleInterface.orNull)
          .withTargetClassFolder(classesDirectory.get().asFile.toPath())
          .withTargetSourceFolder(sourcesDirectory.get().asFile.toPath())
          .withTargetWasmFolder(resourcesDirectory.get().asFile.toPath())
          // We make our own mind up about these, below.
          .withInterpreterFallback(InterpreterFallback.SILENT)
          .build(),
      )
    val fallbacks = generator.generateResources()
    checkInterpreted(fallbacks)
    generator.generateSources()
    moduleInterface.orNull?.let(generator::generateModuleInterface)
    generator.generateMetaWasm(fallbacks)
  }

  private fun checkInterpreted(fallbacks: Set<Int>) {
    if (fallbacks.isEmpty()) return
    val names = Parser.parse(wasmFile.get().asFile).nameSection()
    val unexpected =
      fallbacks.map { names?.nameOfFunction(it) ?: "function $it" } - interpreted.get()
    if (unexpected.isNotEmpty()) {
      throw GradleException(
        "These functions are too big to translate, and would be interpreted: $unexpected",
      )
    }
  }
}
