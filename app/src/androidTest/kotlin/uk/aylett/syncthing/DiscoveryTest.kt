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
package uk.aylett.syncthing

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import uk.aylett.syncthing.engine.SyncthingApi
import uk.aylett.syncthing.engine.SyncthingRunner.State
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** Java's sockets on Android differ from a desktop's in what addresses they accept. */
@RunWith(AndroidJUnit4::class)
class DiscoveryTest {
  @get:Rule
  val syncthing = SyncthingRule(isDiscoverable = true)

  @Test
  fun findsDevicesOnTheLocalNetwork() {
    runBlocking {
      syncthing.app.runner.start(this@DiscoveryTest)
      val api = syncthing.awaitRunning()
      api.await("system/status") {
        """"IPv4 local": { "error": null }""" in it.replace(Regex("\\s+"), " ")
      }

      // Broadcasts come back to whoever sent them, so this shows both that it can and that it hears.
      api.post("system/loglevels", """{"discover": "DEBUG"}""")
      api.await("system/log") { "Received local announcement" in it }
      // IPv6 has the same port, but must not get in the way.
      assertFalse("address already in use" in api.get("system/status"))

      syncthing.app.runner.stop(this@DiscoveryTest)
      syncthing.await { it == State.Stopped }
    }
  }

  private suspend fun SyncthingApi.await(
    path: String,
    condition: (String) -> Boolean,
  ) {
    var latest = ""
    try {
      withTimeout(2.minutes) {
        while (!condition(latest)) {
          delay(500.milliseconds)
          latest = get(path)
        }
      }
    } catch (e: TimeoutCancellationException) {
      throw AssertionError("$path never had what was expected: $latest", e)
    }
  }
}
