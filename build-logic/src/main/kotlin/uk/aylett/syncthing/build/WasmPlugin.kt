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

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.bundling.Jar

/**
 * Translates a WASM module and adds the result to a JVM library's main source set.
 *
 * The function bodies are packaged as a jar and added as a dependency, as they are bytecode
 * already.
 */
class WasmPlugin : Plugin<Project> {
  override fun apply(project: Project): Unit =
    with(project) {
      pluginManager.apply("java-library")
      val extension = extensions.create("wasm", WasmExtension::class.java)

      val translate =
        tasks.register("translateWasm", TranslateWasmTask::class.java) {
          wasmFile.set(extension.wasmFile)
          moduleName.set(extension.moduleName)
          moduleInterface.set(extension.moduleInterface)
          interpreted.set(extension.interpreted)
          classesDirectory.set(layout.buildDirectory.dir("wasm/classes"))
          sourcesDirectory.set(layout.buildDirectory.dir("wasm/sources"))
          resourcesDirectory.set(layout.buildDirectory.dir("wasm/resources"))
        }

      val jar =
        tasks.register("translatedJar", Jar::class.java) {
          from(translate.flatMap { it.classesDirectory })
          from(translate.flatMap { it.resourcesDirectory })
          archiveBaseName.set("translated")
          destinationDirectory.set(layout.buildDirectory.dir("wasm/jar"))
        }

      extensions
        .getByType(JavaPluginExtension::class.java)
        .sourceSets
        .getByName("main")
        .java
        .srcDir(translate.flatMap { it.sourcesDirectory })
      dependencies.add("implementation", files(jar))
    }
}

abstract class WasmExtension {
  abstract val wasmFile: RegularFileProperty
  abstract val moduleName: Property<String>
  abstract val moduleInterface: Property<String>
  abstract val interpreted: SetProperty<String>
}
