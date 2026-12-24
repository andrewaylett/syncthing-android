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

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

/** A running Syncthing that talks to nothing except other nodes on this machine. */
internal class Node(
  directory: Path,
) {
  val folder: Path = directory.resolve("folder").createDirectories()
  val home: Path = directory.resolve("home")
  private val guiPort = freePort()
  private val syncPort = freePort()
  private val log = ConcurrentLinkedQueue<String>()
  private val exit = CompletableFuture<Int>()
  private val http = HttpClient.newHttpClient()

  val hasStopped get() = exit.isDone

  val address = "tcp://127.0.0.1:$syncPort"
  val id: String by lazy {
    val status = request("GET", "system/status")
    checkNotNull(Regex(""""myID": "([^"]+)"""").find(status)) { status }.groupValues[1]
  }

  init {
    val config = home.createDirectories().resolve("config.xml")
    // On a restart, there is one already.
    if (!config.exists()) config.writeText(CONFIG.format(address))
    val syncthing =
      Syncthing(
        home = home,
        folders = listOf(folder),
        guiAddress = "127.0.0.1:$guiPort",
        apiKey = API_KEY,
        log = log::add,
      )
    Syncthing
      .thread {
        try {
          exit.complete(syncthing.run())
        } catch (e: Throwable) {
          exit.completeExceptionally(e)
        }
      }.apply { isDaemon = true }
      .start()

    await("the REST API") { runCatching { request("GET", "system/ping") }.isSuccess }
  }

  fun shareWith(other: Node) {
    request(
      "POST",
      "config/devices",
      """{"deviceID": "${other.id}", "addresses": ["${other.address}"]}""",
    )
    request("POST", "config/folders", folder(folder, other.id))
  }

  fun scan() = request("POST", "db/scan?folder=test")

  /** Asks Syncthing to stop, and returns its exit status. */
  fun shutDown(): Int {
    request("POST", "system/shutdown")
    return exit.get(1, TimeUnit.MINUTES)
  }

  fun request(
    method: String,
    path: String,
    body: String = "",
  ): String {
    val request =
      HttpRequest
        .newBuilder(URI("http://127.0.0.1:$guiPort/rest/$path"))
        .header("X-API-Key", API_KEY)
        .timeout(Duration.ofSeconds(30))
        .method(method, HttpRequest.BodyPublishers.ofString(body))
        .build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofString())
    check(response.statusCode() == 200) {
      "$method $path: ${response.statusCode()} ${response.body()}"
    }
    return response.body()
  }

  fun await(
    what: String,
    condition: () -> Boolean,
  ) {
    val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1)
    while (!condition()) {
      check(!exit.isDone) { "Syncthing stopped: ${runCatching { exit.get() }}\n$logged" }
      check(System.nanoTime() < deadline) { "timed out waiting for $what:\n$logged" }
      Thread.sleep(100)
    }
  }

  private val logged get() = log.joinToString("\n")

  companion object {
    private const val API_KEY = "test"

    // Written before starting, so as never to use the public servers.
    const val CONFIG =
      """
      <configuration version="52">
        <options>
          <listenAddress>%s</listenAddress>
          <globalAnnounceEnabled>false</globalAnnounceEnabled>
          <localAnnounceEnabled>false</localAnnounceEnabled>
          <relaysEnabled>false</relaysEnabled>
          <natEnabled>false</natEnabled>
          <crashReportingEnabled>false</crashReportingEnabled>
          <urAccepted>-1</urAccepted>
        </options>
      </configuration>
      """

    /** The configuration of a folder that is shared with another device. */
    fun folder(
      path: Path,
      device: String,
    ) = """
      {
        "id": "test",
        "path": "$path",
        "devices": [{"deviceID": "$device"}],
        "fsWatcherEnabled": false
      }
      """

    private fun freePort(): Int =
      ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use {
        it.localPort
      }
  }
}
