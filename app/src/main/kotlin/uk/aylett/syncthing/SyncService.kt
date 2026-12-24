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

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Finishes a synchronisation that is too big for [SyncWorker], and tells the user how it is going.
 *
 * WorkManager can run a service like this itself, but from Android 16 that uses up the time that the
 * app is allowed for jobs, which is what there was too little of in the first place.
 */
class SyncService : Service() {
  private val scope = MainScope()
  private var syncing: Job? = null

  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    if (intent?.action == ACTION_STOP) {
      finish()
      return START_NOT_STICKY
    }
    startForeground(
      Notifications.PROGRESS,
      Notifications.progress(this, null, stop()),
      ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )
    Notifications.cancel(this, Notifications.UNFINISHED)
    syncing = syncing ?: scope.launch { synchronise() }
    return START_NOT_STICKY
  }

  private suspend fun synchronise() {
    val app = application as SyncthingApplication
    val showing =
      scope.launch {
        app.progress.collect {
          Notifications.show(
            this@SyncService,
            Notifications.PROGRESS,
            Notifications.progress(this@SyncService, it, stop()),
          )
        }
      }
    val outcome = BackgroundSync(this).synchronise()
    Log.i("SyncService", outcome?.toString() ?: "Not allowed to continue")
    showing.cancel()
    // The network may only be gone for a moment, and WorkManager waits for it.
    if (outcome == null) SyncWorker.finish(this)
    finish()
  }

  /** Android calls this after six hours in a day, and crashes the app if it does not stop. */
  override fun onTimeout(
    startId: Int,
    fgsType: Int,
  ) {
    finish()
  }

  private fun finish() {
    scope.cancel()
    stopForeground(STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  override fun onDestroy() {
    scope.cancel()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun stop(): Notification.Action {
    val intent =
      PendingIntent.getService(
        this,
        0,
        Intent(this, SyncService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_IMMUTABLE,
      )
    return Notification.Action.Builder(null, getString(R.string.stop), intent).build()
  }

  companion object {
    private const val ACTION_STOP = "uk.aylett.syncthing.STOP"

    /**
     * Returns whether this was allowed. It is just after the user leaves the app, and at any time
     * if they have turned off battery optimisation for it.
     */
    fun start(context: Context): Boolean =
      try {
        context.startForegroundService(intent(context))
        true
      } catch (e: IllegalStateException) {
        // The exception for exactly this is newer than some versions of Android that we support.
        Log.i("SyncService", "Not allowed to start", e)
        false
      }

    /** Starts this when the user presses something, which is always allowed. */
    fun pendingIntent(context: Context): PendingIntent =
      PendingIntent.getForegroundService(context, 0, intent(context), PendingIntent.FLAG_IMMUTABLE)

    private fun intent(context: Context) = Intent(context, SyncService::class.java)
  }
}
