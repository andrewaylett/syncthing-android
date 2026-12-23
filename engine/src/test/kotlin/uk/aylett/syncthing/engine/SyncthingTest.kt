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

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists

class SyncthingTest {
  // Syncthing is still running when the test ends: only the REST API can stop it, and that needs a
  // network.
  @TempDir(cleanup = CleanupMode.NEVER)
  lateinit var home: Path

  @Test
  fun `starts up, and creates its keys, configuration and database`() {
    val lines = LinkedBlockingQueue<String>()
    val syncthing =
      Syncthing(
        home = home,
        folders = emptyList(),
        guiAddress = "127.0.0.1:8384",
        apiKey = "test",
        log = { lines.add(it) },
      )
    Syncthing
      .thread { lines.add("exited with status ${syncthing.run()}") }
      .apply { isDaemon = true }
      .start()

    val seen = mutableListOf<String>()
    while (seen.lastOrNull()?.contains("GUI and API listening") != true) {
      val line = lines.poll(2, TimeUnit.MINUTES) ?: fail("timed out: ${seen.joinToString("\n")}")
      seen += line
      if ("exited with" in line) fail<Unit>(seen.joinToString("\n"))
    }
    for (file in listOf("key.pem", "cert.pem", "config.xml", "index-v2/main.db")) {
      assertTrue(home.resolve(file).exists(), file)
    }
  }
}
