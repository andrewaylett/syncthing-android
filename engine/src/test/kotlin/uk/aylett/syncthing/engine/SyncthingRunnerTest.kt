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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.aylett.syncthing.engine.SyncthingRunner.State
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.writeText

class SyncthingRunnerTest {
  @TempDir
  lateinit var home: Path

  private val runner =
    SyncthingRunner { port, apiKey ->
      Syncthing(
        home = home,
        folders = emptyList(),
        guiAddress = "127.0.0.1:$port",
        apiKey = apiKey,
        deviceName = "A Phone",
        guiPassword = "secret",
        log = {},
      )
    }

  @BeforeEach
  fun configure() {
    home.resolve("config.xml").writeText(Node.CONFIG.format("tcp://127.0.0.1:0"))
  }

  @AfterEach
  fun stop() {
    runner.stop(this)
    await { it is State.Stopped || it is State.Failed }
  }

  @Test
  fun `starts, restarts when Syncthing asks, and stops`() {
    runner.start(this)
    val first = awaitRunning()
    assertTrue("A Phone" in first.api.get("config/devices"))

    first.api.post("system/restart")
    val second = await { it is State.Running && it != first } as State.Running
    assertNotEquals("", second.api.get("system/status"))

    runner.stop(this)
    await { it == State.Stopped }
  }

  @Test
  fun `the password logs in to the web GUI`() {
    runner.start(this)
    val api = awaitRunning().api
    assertTrue(api.logIn("secret").single().startsWith("sessionid"))
    assertThrows(IOException::class.java) { api.logIn("wrong") }
  }

  @Test
  fun `stopping while it starts, and starting while it stops, both work`() {
    runner.start(this)
    runner.stop(this)
    await { it == State.Stopping }
    runner.start(this)
    awaitRunning()
  }

  @Test
  fun `it runs until nobody wants it`() {
    runner.start("the user")
    runner.start("a job")
    val running = await { it is State.Running }

    runner.stop("the user")
    assertEquals(running, runner.state.value)

    runner.stop("a job")
    await { it == State.Stopped }
  }

  @Test
  fun `shutting down from the web GUI is not a failure`() {
    runner.start(this)
    awaitRunning().api.post("system/shutdown")
    await { it == State.Stopped }
  }

  @Test
  fun `not being able to start is a failure, and can be retried`() {
    home.resolve("config.xml").writeText("nonsense")
    runner.start(this)
    val failed = await { it is State.Failed }
    assertEquals(State.Failed("Syncthing exited with status 1"), failed)

    configure()
    runner.start(this)
    awaitRunning()
  }

  private fun awaitRunning() = await { it is State.Running } as State.Running

  private fun await(condition: (State) -> Boolean): State =
    runBlocking { withTimeout(60_000) { runner.state.first(condition) } }
}
