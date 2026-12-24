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

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import uk.aylett.syncthing.engine.SyncthingRunner.State
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

@RunWith(AndroidJUnit4::class)
class SyncServiceTest {
  @get:Rule
  val syncthing = SyncthingRule()

  private val notifications =
    syncthing.app.getSystemService(NotificationManager::class.java)

  @Before
  fun allowNotifications() {
    // Otherwise there are none to look at, though the service still runs.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      InstrumentationRegistry
        .getInstrumentation()
        .uiAutomation
        .grantRuntimePermission(
          syncthing.app.packageName,
          Manifest.permission.POST_NOTIFICATIONS,
        )
    }
  }

  @Test
  fun synchronisesAndGoesAway() {
    runBlocking {
      // Android does not allow it to start unless the user can see the app.
      ActivityScenario.launch(MainActivity::class.java).use {
        assertTrue(SyncService.start(syncthing.app))
        awaitNotification(true)
      }
      syncthing.await { it == State.Stopped }
      awaitNotification(false)
    }
  }

  private suspend fun awaitNotification(isShown: Boolean) =
    withTimeout(1.minutes) {
      while (notifications.activeNotifications.any { it.id == Notifications.PROGRESS } != isShown) {
        delay(100.milliseconds)
      }
    }
}
