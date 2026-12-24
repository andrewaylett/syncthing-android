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
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import uk.aylett.syncthing.ui.AboutScreen
import uk.aylett.syncthing.ui.MainScreen
import uk.aylett.syncthing.ui.theme.SyncthingTheme

class MainActivity : ComponentActivity() {
  private val app get() = application as SyncthingApplication

  private var canReachFiles by mutableStateOf(false)

  // Whatever the answer, Syncthing runs. All that changes is whether the user is told.
  private val askToNotify =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
  private var hasAskedToNotify = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      SyncthingTheme {
        val state by app.runner.state.collectAsState()
        val progress by app.progress.collectAsState()
        var isAboutOpen by rememberSaveable { mutableStateOf(false) }
        if (isAboutOpen) {
          BackHandler { isAboutOpen = false }
          AboutScreen(onBack = { isAboutOpen = false })
        } else {
          MainScreen(
            state = state,
            progress = progress?.describe(this),
            guiPassword = app.guiPassword,
            canReachFiles = canReachFiles,
            onAllowFiles = ::askForFiles,
            onStart = app::onShown,
            onAbout = { isAboutOpen = true },
          )
        }
      }
    }
  }

  override fun onStart() {
    super.onStart()
    app.onShown()
  }

  override fun onStop() {
    app.onHidden()
    super.onStop()
  }

  override fun onResume() {
    super.onResume()
    // The user changes this in Android's settings, which does not tell us.
    canReachFiles = Environment.isExternalStorageManager()
    // One thing at a time, and there is nothing to tell them about without files.
    if (canReachFiles && !hasAskedToNotify) {
      hasAskedToNotify = true
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        // Android only shows this to those who have not answered it already.
        askToNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
      }
    }
  }

  private fun askForFiles() {
    try {
      startActivity(
        Intent(
          Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
          "package:$packageName".toUri(),
        ),
      )
    } catch (e: ActivityNotFoundException) {
      // Some devices only have the list of every app.
      startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
    }
  }
}
