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

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Syncthing's [REST API](https://docs.syncthing.net/dev/rest.html). Every call blocks. */
class SyncthingApi(
  port: Int,
  private val apiKey: String,
) {
  /** Where the web GUI is. */
  val address = "http://127.0.0.1:$port"

  fun get(path: String): String = request("GET", path).body

  fun post(
    path: String,
    json: String? = null,
  ): String = request("POST", path, json).body

  /** Whether Syncthing is ready to answer. */
  fun isReady(): Boolean =
    try {
      get("noauth/health")
      true
    } catch (e: IOException) {
      false
    }

  /**
   * Logs in to the web GUI, and returns the `Set-Cookie` headers that make a browser logged in too.
   *
   * @throws IOException if the password is wrong, among other reasons.
   */
  fun logIn(password: String): List<String> =
    request(
      "POST",
      "noauth/auth/password",
      """{"username": "syncthing", "password": "$password"}""",
    ).cookies

  private class Response(
    val body: String,
    val cookies: List<String>,
  )

  private fun request(
    method: String,
    path: String,
    json: String? = null,
  ): Response {
    val connection = URL("$address/rest/$path").openConnection() as HttpURLConnection
    return try {
      connection.connectTimeout = TIMEOUT_MILLIS
      connection.readTimeout = TIMEOUT_MILLIS
      connection.requestMethod = method
      connection.setRequestProperty("X-API-Key", apiKey)
      if (json != null) {
        connection.doOutput = true
        connection.outputStream.use { it.write(json.encodeToByteArray()) }
      }
      val status = connection.responseCode
      if (status !in 200..299) {
        val reason = connection.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
        throw IOException("$method $path: $status $reason")
      }
      Response(
        body = connection.inputStream.use { it.readBytes().decodeToString() },
        cookies = connection.headerFields["Set-Cookie"].orEmpty(),
      )
    } finally {
      connection.disconnect()
    }
  }

  private companion object {
    const val TIMEOUT_MILLIS = 30_000
  }
}
