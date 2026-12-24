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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.net.URLEncoder

/** How far Syncthing has got. While two of these are equal, nothing has happened between them. */
internal data class SyncStatus(
  private val folders: List<Folder>,
) {
  /** @property peers the devices that share it and are connected. */
  data class Folder(
    val state: String,
    val sequence: Long,
    val need: Need,
    val isShared: Boolean,
    val peers: Map<String, Need>,
  )

  /** What a device does not have yet. The bytes include progress within a file. */
  data class Need(
    val items: Long,
    val bytes: Long,
  )

  val isBusy get() = folders.any { it.state != "idle" && it.state != "error" }

  /** Devices that are not connected do not count, unless that is all of them. */
  val isSynchronised
    get() =
      folders.all { folder ->
        folder.state == "idle" &&
          folder.need.items == 0L &&
          folder.peers.values.all { it.items == 0L } &&
          (folder.peers.isNotEmpty() || !folder.isShared)
      }

  companion object {
    fun read(api: SyncthingApi): SyncStatus {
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
