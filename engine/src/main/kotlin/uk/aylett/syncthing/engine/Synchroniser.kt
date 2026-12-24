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
package uk.aylett.syncthing.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
import uk.aylett.syncthing.engine.SyncthingRunner.State
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Runs Syncthing for just long enough to synchronise.
 *
 * Syncthing never says that it has finished, as it does not expect to. So this looks at whether the
 * folders are the same here and on the devices that are connected. That is also how they look for a
 * moment after connecting, before the other device has said what it has, so it has to last.
 *
 * @property settled how long everything has to be the same for.
 * @property patience how long to wait while nothing happens, such as if no device can be reached.
 */
class Synchroniser(
  private val runner: SyncthingRunner,
  private val settled: Duration = 15.seconds,
  private val patience: Duration = 2.minutes,
) {
  enum class Outcome {
    /** This device has the same files as every device that it could reach. */
    SYNCHRONISED,

    /** There was more to do, but nothing was happening. */
    STUCK,

    /** Syncthing was shut down, such as from its web GUI. */
    STOPPED,

    FAILED,
  }

  /** Can be cancelled at any time. Syncthing carries on from where it was the next time. */
  suspend fun synchronise(): Outcome {
    // Not this, as it may be in use more than once.
    val user = Any()
    runner.start(user)
    return try {
      untilOutcome()
    } finally {
      runner.stop(user)
    }
  }

  // Syncthing can restart itself, and then the wait begins again with its new API.
  @OptIn(ExperimentalCoroutinesApi::class)
  private suspend fun untilOutcome(): Outcome =
    runner.state
      .mapLatest { state ->
        when (state) {
          is State.Running -> watch(state.api)
          is State.Failed -> Outcome.FAILED
          State.Stopped -> Outcome.STOPPED
          State.Starting, State.Stopping -> null
        }
      }.filterNotNull()
      .first()

  private suspend fun watch(api: SyncthingApi): Outcome {
    var last: SyncStatus? = null
    // Leaves out the time that Syncthing takes to answer, which can be long when it is busy.
    var unchanged = Duration.ZERO
    while (true) {
      val status =
        try {
          withContext(Dispatchers.IO) { SyncStatus.read(api) }
        } catch (e: IOException) {
          // It may be stopping, in which case the state is about to change. Or a folder may be.
          null
        }
      if (status != last) {
        last = status
        unchanged = Duration.ZERO
      }
      if (status?.isSynchronised == true && unchanged >= settled) return Outcome.SYNCHRONISED
      // Reading a big file takes a while, and nothing changes until it is done.
      if (status?.isBusy != true && unchanged >= patience) return Outcome.STUCK
      delay(POLL)
      unchanged += POLL
    }
  }

  private companion object {
    // Asking is not cheap. Android does not compile functions as big as some of Go's for HTTP and
    // JSON, and interprets them instead.
    val POLL = 3.seconds
  }
}
