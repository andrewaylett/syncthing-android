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
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

/**
 * A running Syncthing that talks to nothing except other nodes on this machine.
 *
 * @param discoveryPort if given, it looks for other devices on the local network, on this port.
 */
internal class Node(
  directory: Path,
  discoveryPort: Int? = null,
) {
  val folder: Path = directory.resolve("folder").createDirectories()
  val home: Path = directory.resolve("home")
  private val guiPort = freePort()
  private val syncPort = freePort()
  private val log = ConcurrentLinkedQueue<String>()
  private val exit = CompletableFuture<Int>()

  // This does not reuse connections. Syncthing closes one that has been idle for 15 seconds, and a
  // request that is sent just then fails.
  val api = SyncthingApi(guiPort, API_KEY)

  val hasStopped get() = exit.isDone

  val address = "tcp://127.0.0.1:$syncPort"
  val id: String by lazy {
    val status = api.get("system/status")
    checkNotNull(Regex(""""myID": "([^"]+)"""").find(status)) { status }.groupValues[1]
  }

  /** Syncthing does not announce an address that only works on this machine. */
  private fun listenAddress(discoveryPort: Int?) =
    if (discoveryPort == null) address else "tcp://0.0.0.0:$syncPort"

  init {
    val config = home.createDirectories().resolve("config.xml")
    // On a restart, there is one already.
    if (!config.exists()) {
      config.writeText(
        configuration(listenAddress(discoveryPort), discoveryPort),
      )
    }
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

    await("the REST API") { api.isReady() }
  }

  fun shareWith(other: Node) {
    api.post(
      "config/devices",
      """{"deviceID": "${other.id}", "addresses": ["${other.address}"]}""",
    )
    api.post("config/folders", folder(folder, other.id))
  }

  fun scan() = api.post("db/scan?folder=test")

  /** Asks Syncthing to stop, and returns its exit status. */
  fun shutDown(): Int {
    api.post("system/shutdown")
    return exit.get(1, TimeUnit.MINUTES)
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

    /** A configuration to write before starting, so as never to use the public servers. */
    fun configuration(
      listenAddress: String,
      discoveryPort: Int? = null,
    ) = """
      <configuration version="52">
        <options>
          <listenAddress>$listenAddress</listenAddress>
          <globalAnnounceEnabled>false</globalAnnounceEnabled>
          <localAnnounceEnabled>${discoveryPort != null}</localAnnounceEnabled>
          <localAnnouncePort>${discoveryPort ?: 0}</localAnnouncePort>
          <localAnnounceMCAddr>[ff12::8384]:${discoveryPort ?: 0}</localAnnounceMCAddr>
          <relaysEnabled>false</relaysEnabled>
          <natEnabled>false</natEnabled>
          <crashReportingEnabled>false</crashReportingEnabled>
          <urAccepted>-1</urAccepted>
        </options>
      </configuration>
      """

    /**
     * The configuration of a folder that is shared with another device.
     *
     * @param pullerDelay how many seconds to wait after a change before fetching it.
     */
    fun folder(
      path: Path,
      device: String,
      pullerDelay: Int = 1,
    ) = """
      {
        "id": "test",
        "path": "$path",
        "devices": [{"deviceID": "$device"}],
        "fsWatcherEnabled": false,
        "pullerDelayS": $pullerDelay
      }
      """

    private fun freePort(): Int =
      ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use {
        it.localPort
      }
  }
}
