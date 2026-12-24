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

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uk.aylett.syncthing.engine.Synchroniser.Outcome
import java.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Synchronises once. Android stops it after ten minutes, or sooner if the constraints are no longer
 * met, and WorkManager then runs it again when it can. Nothing is lost, as Syncthing carries on
 * from where it was. If it looks like needing longer, then [SyncService] takes over if it may.
 */
class SyncWorker(
  context: Context,
  parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {
  private val app get() = applicationContext as SyncthingApplication

  override suspend fun doWork(): Result =
    coroutineScope {
      val syncing = async { BackgroundSync(applicationContext).synchronise() }
      if (withTimeoutOrNull(LONG) { syncing.join() } == null) {
        if (SyncService.start(applicationContext)) {
          withContext(Dispatchers.Main) { app.linger() }
          syncing.cancelAndJoin()
          return@coroutineScope Result.success()
        }
        val status = withTimeoutOrNull(10.seconds) { app.progress.filterNotNull().first() }
        Notifications.showUnfinished(applicationContext, status)
      }
      val outcome = syncing.await()
      Log.i("SyncWorker", outcome?.toString() ?: "Not while saving power or data")
      if (outcome == Outcome.SYNCHRONISED) {
        Notifications.cancel(applicationContext, Notifications.UNFINISHED)
      }
      // Failing does not stop it from being tried again at the usual time.
      if (outcome == Outcome.FAILED) Result.failure() else Result.success()
    }

  companion object {
    /** A little less than Android allows. */
    private val LONG = 8.minutes

    /** Arranges for this to happen from time to time, even if the device restarts. */
    fun schedule(context: Context) {
      schedule(context, "charging", Duration.ofHours(1)) { setRequiresCharging(true) }
      schedule(context, "battery", Duration.ofHours(6)) { setRequiresBatteryNotLow(true) }
    }

    /** Finishes what was happening while the app was open. */
    fun finish(context: Context) {
      val constraints =
        Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
      WorkManager.getInstance(context).enqueueUniqueWork(
        "finish",
        ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraints).build(),
      )
    }

    private fun schedule(
      context: Context,
      name: String,
      interval: Duration,
      constrain: Constraints.Builder.() -> Unit,
    ) {
      val constraints =
        Constraints
          .Builder()
          .setRequiredNetworkType(NetworkType.UNMETERED)
          .apply(constrain)
          .build()
      WorkManager.getInstance(context).enqueueUniquePeriodicWork(
        name,
        // Keeps to the times there already are, but allows for a new version changing the rest.
        ExistingPeriodicWorkPolicy.UPDATE,
        PeriodicWorkRequestBuilder<SyncWorker>(interval).setConstraints(constraints).build(),
      )
    }
  }
}
