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
package uk.aylett.syncthing.engine

import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.wasi.WasiExitException
import run.endive.wasi.WasiOptions
import run.endive.wasi.WasiPreview1
import uk.aylett.syncthing.engine.wasm.SyncthingModule
import uk.aylett.syncthing.sqlite.Sqlite
import java.nio.file.Path
import kotlin.io.path.createDirectories

/**
 * Syncthing, compiled from Go to WASM and translated to JVM bytecode.
 *
 * @property home where Syncthing keeps its configuration, keys and database.
 * @property folders directories holding what is to be synchronised. Syncthing can reach nothing
 *   outside these and [home]. It suggests the first of them as the place for new folders.
 * @property guiAddress host and port for the web GUI and REST API.
 * @property apiKey the key that gives access to the REST API.
 * @property certificates directories of the certificate authorities to trust, for HTTPS.
 * @property deviceName what to call this device, if it has no name yet.
 * @property guiPassword password for the user `syncthing` in the web GUI, if it has none yet.
 * @property log receives each line that Syncthing logs.
 */
class Syncthing(
  private val home: Path,
  private val folders: List<Path>,
  private val guiAddress: String,
  private val apiKey: String,
  private val certificates: List<Path> = emptyList(),
  private val deviceName: String = "",
  private val guiPassword: String = "",
  private val log: (String) -> Unit,
) {
  /**
   * Runs Syncthing on the calling thread until it exits, and returns its exit status: 0 if it was
   * asked to stop, 3 if it was asked to restart, 1 if it failed.
   *
   * The thread needs a deep stack, as every Go call is a JVM call. [thread] makes a suitable one.
   */
  fun run(): Int {
    home.createDirectories()
    val output = LineOutputStream(log)
    // Go's memory is on the Java heap, and never gets smaller. Without GOMEMLIMIT it would let garbage
    // pile up until Java ran out. The limit is a soft one, so it leaves plenty of room.
    val options =
      WasiOptions
        .builder()
        .withStdout(output, false)
        .withStderr(output, false)
        .withArguments(listOf("syncthing"))
        .withEnvironment("HOME", (folders.firstOrNull() ?: home).toString())
        .withEnvironment("STHOMEDIR", home.toString())
        .withEnvironment("STGUIADDRESS", guiAddress)
        .withEnvironment("STGUIAPIKEY", apiKey)
        .withEnvironment("STDEVICENAME", deviceName)
        .withEnvironment("STGUIPASSWORD", guiPassword)
        .withEnvironment("SSL_CERT_DIR", certificates.joinToString(":"))
        .withEnvironment("GOMEMLIMIT", (Runtime.getRuntime().maxMemory() / 2).toString())
        // Not `+`, which would add each element of the path, as a Path is a collection of Paths.
        .apply { folders.plusElement(home).forEach { withDirectory(it.toString(), it) } }
        .apply { certificates.forEach { withReadOnlyDirectory(it.toString(), it) } }
        .build()

    return WasiPreview1.builder().withOptions(options).build().use { wasi ->
      Sqlite(home).use { sqlite ->
        Network().use { network ->
          val sockets = SocketHost(network)
          val imports =
            ImportValues
              .builder()
              .addFunction(*sockets.extend(wasi.toHostFunctions()))
              .addFunction(*sockets.functions)
              .addFunction(*SqliteHost(sqlite).functions)
              .addFunction(*CryptoHost().functions)
              .build()
          start(imports)
        }
      }
    }
  }

  private fun start(imports: ImportValues): Int {
    val instance =
      Instance
        .builder(SyncthingModule.load())
        .withMachineFactory(SyncthingModule::create)
        .withImportValues(imports)
        .withStart(false)
        .build()
    return try {
      instance.export("_start").apply()
      0
    } catch (e: WasiExitException) {
      e.exitCode()
    }
  }

  companion object {
    private const val STACK_BYTES = 64L * 1024 * 1024

    /** Makes a thread, not yet started, with room for Syncthing to run on it. */
    fun thread(body: () -> Unit): Thread = Thread(null, body, "syncthing", STACK_BYTES)
  }
}
