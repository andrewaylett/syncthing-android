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

import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.aylett.syncthing.engine.Synchroniser.Outcome
import uk.aylett.syncthing.engine.SyncthingRunner.State
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Synchronises a device that is mostly off with one that is always on. */
class SynchroniserTest {
  @TempDir
  lateinit var directory: Path

  private lateinit var server: Node
  private val home by lazy { directory.resolve("phone/home").createDirectories() }
  private val folder by lazy { directory.resolve("phone/folder").createDirectories() }

  private val runner =
    SyncthingRunner { port, apiKey ->
      Syncthing(
        home = home,
        folders = listOf(folder),
        guiAddress = "127.0.0.1:$port",
        apiKey = apiKey,
        log = {},
      )
    }
  private val synchroniser = Synchroniser(runner, settled = 5.seconds, patience = 10.seconds)

  @BeforeEach
  fun configure() {
    server = Node(directory.resolve("server"))
    home.resolve("config.xml").writeText(Node.configuration("tcp://127.0.0.1:0"))
  }

  @AfterEach
  fun stop() {
    if (!server.hasStopped) server.shutDown()
    awaitStopped()
  }

  @Test
  fun `each run brings both sides up to date`() {
    share()
    val big = Random(1).nextBytes(20_000_000)
    folder.resolve("from the phone").writeBytes(big)
    server.folder.resolve("from the server").writeText("hello")
    server.scan()
    assertEquals(Outcome.SYNCHRONISED, synchronise())
    assertArrayEquals(big, server.folder.resolve("from the phone").readBytes())
    assertEquals("hello", folder.resolve("from the server").readText())

    folder.resolve("from the server").deleteExisting()
    server.folder.resolve("from the phone").writeText("changed")
    server.scan()
    assertEquals(Outcome.SYNCHRONISED, synchronise())
    assertFalse(server.folder.resolve("from the server").exists())
    assertEquals("changed", folder.resolve("from the phone").readText())
  }

  @Test
  fun `it says how much there is to do`() {
    // Long enough to be asked before anything has been fetched.
    share(pullerDelay = 10)
    val seen = mutableListOf<SyncStatus>()
    val progress = runner.progress().filterNotNull()
    val api = start()
    try {
      runBlocking {
        withTimeout(3.minutes) {
          progress.first { it.isSynchronised }
          folder.resolve("from the phone").writeBytes(Random(1).nextBytes(20_000_000))
          server.folder.resolve("from the server").writeBytes(Random(2).nextBytes(30_000_000))
          api.post("db/scan?folder=test")
          server.scan()
          progress.onEach(seen::add).first { it.isSynchronised }
        }
      }
    } finally {
      runner.stop(this)
    }
    assertEquals(20_000_000, seen.maxOf { it.bytesToSend })
    assertEquals(30_000_000, seen.maxOf { it.bytesToReceive })
    assertEquals(0, seen.last().bytesToReceive + seen.last().bytesToSend)
  }

  @Test
  fun `it gives up if there is nobody to synchronise with`() {
    share()
    server.shutDown()
    assertEquals(Outcome.STUCK, synchronise())
  }

  @Test
  fun `there may be nothing to do`() {
    assertEquals(Outcome.SYNCHRONISED, synchronise())
  }

  @Test
  fun `not being able to start is a failure`() {
    home.resolve("config.xml").writeText("nonsense")
    assertEquals(Outcome.FAILED, synchronise())
  }

  private fun synchronise(): Outcome =
    runBlocking { withTimeout(3.minutes) { synchroniser.synchronise() } }.also { awaitStopped() }

  private fun awaitStopped() =
    runBlocking {
      withTimeout(1.minutes) { runner.state.first { it is State.Stopped || it is State.Failed } }
    }

  private fun start(): SyncthingApi {
    runner.start(this)
    val state =
      runBlocking { withTimeout(1.minutes) { runner.state.first { it is State.Running } } }
    return (state as State.Running).api
  }

  /** Shares a folder between the two, as the user would do through the web GUI. */
  private fun share(pullerDelay: Int = 1) {
    val api = start()
    val id = Regex(""""myID": "([^"]+)"""").find(api.get("system/status"))!!.groupValues[1]
    api.post(
      "config/devices",
      """{"deviceID": "${server.id}", "addresses": ["${server.address}"]}""",
    )
    api.post("config/folders", Node.folder(folder, server.id, pullerDelay))
    server.api.post("config/devices", """{"deviceID": "$id"}""")
    server.api.post("config/folders", Node.folder(server.folder, id, pullerDelay))
    runner.stop(this)
    awaitStopped()
  }
}
