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
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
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
  @get:Rule
  val syncthing = SyncthingRule()

  private val app = syncthing.app

  @After
  fun stopSavingPower() {
    shell("cmd power set-mode 0")
    shell("dumpsys battery reset")
  }

  @Test
  fun scansAndStops() {
    runBlocking {
      addFolder()
      File(syncthing.folder, "file").writeBytes(ByteArray(FILE_BYTES) { it.toByte() })

      val result = async { worker().doWork() }
      val api = syncthing.awaitRunning()
      withTimeout(5.minutes) {
        while (""""localBytes": $FILE_BYTES""" !in api.get("db/status?folder=test")) {
          delay(200.milliseconds)
        }
      }
      assertEquals(Result.success(), result.await())
      syncthing.await { it == State.Stopped }
    }
  }

  @Test
  fun stopsWhenSavingPower() {
    runBlocking {
      val result = async { worker().doWork() }
      syncthing.awaitRunning()
      savePower()
      assertEquals(Result.success(), withTimeout(1.minutes) { result.await() })
      syncthing.await { it == State.Stopped }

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
    val api = syncthing.awaitRunning()
    api.post("config/folders", """{"id": "test", "path": "${syncthing.folder}"}""")
    assertTrue(api.logIn(app.guiPassword).isNotEmpty())
    app.runner.stop(this)
    syncthing.await { it == State.Stopped }
  }

  private fun shell(command: String) {
    val output =
      InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    // It has not finished until there is no more of this.
    ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
  }

  private companion object {
    const val FILE_BYTES = 1_000_000
  }
}
