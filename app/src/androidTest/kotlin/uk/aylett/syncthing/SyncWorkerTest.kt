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

import android.os.BatteryManager
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker.Result
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uk.aylett.syncthing.engine.SyncthingRunner.State
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Runs Syncthing on Android itself, which is not quite the JVM that the engine's own tests use.
 * Those are the ones that look closely at what it does.
 */
@RunWith(AndroidJUnit4::class)
class SyncWorkerTest {
  private val app =
    InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
      as SyncthingApplication

  // Not in shared storage, which needs a permission that tests cannot easily have.
  private val folder = File(app.home, "folder")

  @Before
  fun configure() {
    // Starting the app scheduled some, which would get in the way.
    WorkManager
      .getInstance(app)
      .cancelAllWork()
      .result
      .get()
    runBlocking { await { it == State.Stopped } }
    app.home.deleteRecursively()
    folder.mkdirs()
    // Written before starting, so as never to use the public servers.
    File(app.home, "config.xml").writeText(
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
      """,
    )
  }

  @After
  fun stopSavingPower() {
    shell("cmd power set-mode 0")
    shell("dumpsys battery reset")
  }

  @Test
  fun scansAndStops() {
    runBlocking {
      addFolder()
      File(folder, "file").writeBytes(ByteArray(FILE_BYTES) { it.toByte() })

      val result = async { worker().doWork() }
      val api = awaitRunning()
      withTimeout(5.minutes) {
        while (""""localBytes": $FILE_BYTES""" !in api.get("db/status?folder=test")) {
          delay(200.milliseconds)
        }
      }
      assertEquals(Result.success(), result.await())
      await { it == State.Stopped }
    }
  }

  @Test
  fun stopsWhenSavingPower() {
    runBlocking {
      val result = async { worker().doWork() }
      awaitRunning()
      savePower()
      assertEquals(Result.success(), withTimeout(1.minutes) { result.await() })
      await { it == State.Stopped }

      assertEquals(Result.success(), worker().doWork())
      assertEquals(State.Stopped, app.runner.state.value)
    }
  }

  private suspend fun savePower() {
    // Android ignores being asked to save power for as long as it thinks that it is charging.
    shell("dumpsys battery unplug")
    val battery = app.getSystemService(BatteryManager::class.java)
    val power = app.getSystemService(PowerManager::class.java)
    withTimeout(1.minutes) {
      while (battery.isCharging) delay(100.milliseconds)
      while (!power.isPowerSaveMode) {
        shell("cmd power set-mode 1")
        delay(100.milliseconds)
      }
    }
  }

  private fun worker() = TestListenableWorkerBuilder<SyncWorker>(app).build()

  private suspend fun addFolder() {
    app.runner.start(this)
    val api = awaitRunning()
    api.post("config/folders", """{"id": "test", "path": "$folder"}""")
    assertTrue(api.logIn(app.guiPassword).isNotEmpty())
    app.runner.stop(this)
    await { it == State.Stopped }
  }

  private fun shell(command: String) {
    val output =
      InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    // It has not finished until there is no more of this.
    ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
  }

  private suspend fun awaitRunning() = (await { it is State.Running } as State.Running).api

  private suspend fun await(condition: (State) -> Boolean): State =
    withTimeout(10.minutes) {
      val state = app.runner.state.first { condition(it) || it is State.Failed }
      check(condition(state)) { state.toString() }
      state
    }

  private companion object {
    const val FILE_BYTES = 1_000_000
  }
}
