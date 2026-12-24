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
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import uk.aylett.syncthing.engine.Synchroniser
import uk.aylett.syncthing.engine.Synchroniser.Outcome

/** Synchronises in the background, for as long as that is allowed. */
class BackgroundSync(
  private val context: Context,
) {
  private val app = context.applicationContext as SyncthingApplication

  /** Returns null if it was not allowed, or stopped being. */
  @OptIn(ExperimentalCoroutinesApi::class)
  suspend fun synchronise(): Outcome? =
    combine(Savers(context).areOn, isUnmetered()) { isSaving, isUnmetered ->
      isUnmetered && !isSaving
    }.distinctUntilChanged()
      .mapLatest { if (it) Synchroniser(app.runner).synchronise() else null }
      .first()

  /** WorkManager has a constraint for this, but a service does not. */
  private fun isUnmetered(): Flow<Boolean> =
    callbackFlow {
      val connectivity = context.getSystemService(ConnectivityManager::class.java)
      val callback =
        object : ConnectivityManager.NetworkCallback() {
          override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities,
          ) {
            trySend(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
          }

          override fun onLost(network: Network) {
            trySend(false)
          }
        }
      // Nothing calls back if there is no network to begin with.
      if (connectivity.activeNetwork == null) send(false)
      connectivity.registerDefaultNetworkCallback(callback)
      awaitClose { connectivity.unregisterNetworkCallback(callback) }
    }.conflate()
}
