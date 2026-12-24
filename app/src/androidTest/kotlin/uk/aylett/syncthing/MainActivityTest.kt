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

import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import uk.aylett.syncthing.engine.SyncthingRunner.State
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

@RunWith(AndroidJUnit4::class)
class MainActivityTest {
  @get:Rule
  val syncthing = SyncthingRule()

  @Test
  fun syncthingRunsWhileTheAppIsOpen() {
    runBlocking {
      ActivityScenario.launch(MainActivity::class.java).use {
        syncthing.awaitRunning()
        awaitGui(it)
      }
      // Not at once, as there may be a last job to do.
      syncthing.await { it == State.Stopped }
    }
  }

  /** Waits for a menu which the web GUI only has once logged in. */
  private suspend fun awaitGui(scenario: ActivityScenario<MainActivity>) {
    val hasMenu = AtomicBoolean()
    try {
      withTimeout(2.minutes) {
        while (!hasMenu.get()) {
          scenario.onActivity { activity ->
            webView(activity.window.decorView)
              ?.evaluateJavascript("document.querySelector('.action-menu') !== null") {
                hasMenu.set(it == "true")
              }
          }
          delay(500.milliseconds)
        }
      }
    } finally {
      saveScreenshot()
    }
  }

  private fun webView(view: View): WebView? =
    when (view) {
      is WebView -> view
      is ViewGroup -> view.children.firstNotNullOfOrNull(::webView)
      else -> null
    }

  /** Leaves a picture where Gradle collects it from. */
  private fun saveScreenshot() {
    val directory =
      InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
    val picture = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
    File(directory, "gui.png").outputStream().use {
      picture.compress(Bitmap.CompressFormat.PNG, 100, it)
    }
  }
}
