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

import android.app.Application
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import uk.aylett.syncthing.engine.Syncthing
import uk.aylett.syncthing.engine.SyncthingRunner
import uk.aylett.syncthing.engine.SyncthingRunner.State
import java.io.File
import java.nio.file.Path
import java.util.UUID

class SyncthingApplication : Application() {
  /** Syncthing's keys, configuration and database. Never backed up: see AGENTS.md. */
  val home: File by lazy { File(noBackupFilesDir, "syncthing") }

  /**
   * There can only be one of these, as nothing else may have the database open.
   */
  val runner: SyncthingRunner by lazy {
    SyncthingRunner { port, apiKey ->
      Syncthing(
        home = home.toPath(),
        folders = storage(),
        guiAddress = "127.0.0.1:$port",
        apiKey = apiKey,
        certificates = certificates(),
        deviceName = deviceName(),
        guiPassword = guiPassword,
        log = { Log.i("Syncthing", it) },
      )
    }
  }

  override fun onCreate() {
    super.onCreate()
    SyncWorker.schedule(this)
    MainScope().launch { listenForBroadcasts() }
  }

  /** Without this, many devices ignore the broadcasts that Syncthing finds others nearby with. */
  private suspend fun listenForBroadcasts() {
    val lock =
      getSystemService(WifiManager::class.java)
        .createMulticastLock("syncthing")
        .apply { setReferenceCounted(false) }
    runner.state.collect { if (it is State.Running) lock.acquire() else lock.release() }
  }

  /** The password that the web GUI has until the user changes it, so that the app can log in. */
  val guiPassword: String by lazy {
    val file = File(noBackupFilesDir, "gui-password")
    if (!file.exists()) file.writeText(UUID.randomUUID().toString())
    file.readText()
  }

  /** The device's shared storage, then any SD cards. What we may do there is up to the user. */
  private fun storage(): List<Path> {
    val volumes =
      getSystemService(StorageManager::class.java).storageVolumes.mapNotNull { it.directory }
    return (listOf(Environment.getExternalStorageDirectory()) + volumes)
      .distinct()
      .filter(File::isDirectory)
      .map(File::toPath)
  }

  /** The system's certificate authorities, which moved so that they could have updates. */
  private fun certificates(): List<Path> =
    listOf("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts")
      .map(::File)
      .filter { it.list()?.isNotEmpty() == true }
      .take(1)
      .map(File::toPath)

  private fun deviceName(): String =
    Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
}
