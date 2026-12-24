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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import uk.aylett.syncthing.engine.SyncthingRunner.State
import java.io.IOException
import java.net.URLEncoder
import kotlin.time.Duration.Companion.seconds

/** How far Syncthing has got. While two of these are equal, nothing has happened between them. */
@ConsistentCopyVisibility
data class SyncStatus internal constructor(
  private val folders: List<Folder>,
) {
  /** @property peers the devices that share it and are connected. */
  internal data class Folder(
    val state: String,
    val sequence: Long,
    val need: Need,
    val isShared: Boolean,
    val peers: Map<String, Need>,
  )

  /** What a device does not have yet. The bytes include progress within a file. */
  internal data class Need(
    val items: Long,
    val bytes: Long,
  )

  /** How many bytes this device does not have yet, that it knows of. */
  val bytesToReceive: Long get() = folders.sumOf { it.need.bytes }

  /** How many bytes connected devices do not have yet, counting each device separately. */
  val bytesToSend: Long get() = folders.sumOf { folder -> folder.peers.values.sumOf { it.bytes } }

  /** Whether a folder is being scanned or changed. */
  val isBusy: Boolean get() = folders.any { it.state != "idle" && it.state != "error" }

  /** Devices that are not connected do not count, unless that is all of them. */
  val isSynchronised: Boolean
    get() =
      folders.all { folder ->
        folder.state == "idle" &&
          folder.need.items == 0L &&
          folder.peers.values.all { it.items == 0L } &&
          (folder.peers.isNotEmpty() || !folder.isShared)
      }

  companion object {
    internal fun read(api: SyncthingApi): SyncStatus {
      val self = api.json("system/status").jsonObject.text("myID")
      val connections =
        api
          .json("system/connections")
          .jsonObject
          .getValue("connections")
          .jsonObject
      return SyncStatus(
        (api.json("config/folders") as JsonArray)
          .map { it.jsonObject }
          .filterNot { it.flag("paused") }
          .map { folder(api, it, self, connections) },
      )
    }

    private fun folder(
      api: SyncthingApi,
      config: JsonObject,
      self: String,
      connections: JsonObject,
    ): Folder {
      val id = config.text("id").encoded()
      val status = api.json("db/status?folder=$id").jsonObject
      val devices =
        config
          .getValue("devices")
          .jsonArray
          .map { it.jsonObject.text("deviceID") }
          .filter { it != self && connections[it]?.jsonObject?.flag("paused") == false }
      return Folder(
        state = status.text("state"),
        sequence = status.number("sequence"),
        need = Need(status.number("needTotalItems"), status.number("needBytes")),
        isShared = devices.isNotEmpty(),
        peers =
          devices
            .filter { connections.getValue(it).jsonObject.flag("connected") }
            .associateWith { device ->
              val completion = api.json("db/completion?folder=$id&device=$device").jsonObject
              Need(
                completion.number("needItems") + completion.number("needDeletes"),
                completion.number("needBytes"),
              )
            },
      )
    }

    private fun SyncthingApi.json(path: String): JsonElement = Json.parseToJsonElement(get(path))

    private fun String.encoded() = URLEncoder.encode(this, "UTF-8")

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long

    private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.boolean
  }
}

/**
 * How far Syncthing has got, from time to time while it is running. It does not know how much there
 * is to do until it has scanned its folders and connected to other devices.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun SyncthingRunner.progress(): Flow<SyncStatus?> =
  state.flatMapLatest { state ->
    flow {
      emit(null)
      while (state is State.Running) {
        try {
          emit(withContext(Dispatchers.IO) { SyncStatus.read(state.api) })
        } catch (e: IOException) {
          // It may be about to stop. Otherwise the next attempt will do.
        }
        delay(3.seconds)
      }
    }
  }
