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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Whether the user has asked Android to save power or data. WorkManager has no constraint for
 * either, and allows for them only in part: jobs may still run in Battery Saver, and Data Saver
 * does nothing on Wi-Fi.
 *
 * An app that the user has allowed unrestricted data is exempt from Data Saver.
 */
class Savers(
  private val context: Context,
) {
  private val power = context.getSystemService(PowerManager::class.java)
  private val connectivity = context.getSystemService(ConnectivityManager::class.java)

  val areOn: Flow<Boolean> =
    callbackFlow {
      val receiver =
        object : BroadcastReceiver() {
          override fun onReceive(
            context: Context,
            intent: Intent,
          ) {
            trySend(areOnNow())
          }
        }
      ContextCompat.registerReceiver(
        context,
        receiver,
        IntentFilter().apply {
          addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
          addAction(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED)
        },
        ContextCompat.RECEIVER_NOT_EXPORTED,
      )
      send(areOnNow())
      awaitClose { context.unregisterReceiver(receiver) }
    }.conflate().distinctUntilChanged()

  private fun areOnNow(): Boolean =
    power.isPowerSaveMode ||
      connectivity.restrictBackgroundStatus ==
      ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
}
