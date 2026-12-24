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

import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.rules.ExternalResource
import uk.aylett.syncthing.engine.SyncthingApi
import uk.aylett.syncthing.engine.SyncthingRunner.State
import java.io.File
import kotlin.time.Duration.Companion.minutes

/** Starts each test with a new Syncthing that is not running and never uses the public servers. */
class SyncthingRule : ExternalResource() {
  val app =
    InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
      as SyncthingApplication

  // Not in shared storage, which needs a permission that tests cannot easily have.
  val folder = File(app.home, "folder")

  override fun before() {
    // Starting the app scheduled some, which would get in the way.
    WorkManager
      .getInstance(app)
      .cancelAllWork()
      .result
      .get()
    runBlocking { await { it == State.Stopped } }
    app.home.deleteRecursively()
    folder.mkdirs()
    File(app.home, "config.xml").writeText(CONFIG)
  }

  suspend fun awaitRunning(): SyncthingApi = (await { it is State.Running } as State.Running).api

  suspend fun await(condition: (State) -> Boolean): State =
    withTimeout(10.minutes) {
      val state = app.runner.state.first { condition(it) || it is State.Failed }
      check(condition(state)) { state.toString() }
      state
    }

  private companion object {
    const val CONFIG =
      """
      <configuration version="52">
        <options>
          <listenAddress>tcp://127.0.0.1:22000</listenAddress>
          <globalAnnounceEnabled>false</globalAnnounceEnabled>
          <localAnnounceEnabled>false</localAnnounceEnabled>
          <relaysEnabled>false</relaysEnabled>
          <natEnabled>false</natEnabled>
          <crashReportingEnabled>false</crashReportingEnabled>
          <urAccepted>-1</urAccepted>
        </options>
      </configuration>
      """
  }
}
