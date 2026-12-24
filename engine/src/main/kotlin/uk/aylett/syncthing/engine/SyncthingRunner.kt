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

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Starts and stops [Syncthing], and starts it again when it asks for that, which it does to apply
 * some settings. Upstream has a parent process to do the same.
 *
 * It runs for as long as anybody wants it to, as there can only be one, and the user may open the
 * app while it is synchronising in the background.
 *
 * @property create makes a [Syncthing] whose GUI is on the given port, with the given API key.
 */
class SyncthingRunner(
  private val create: (port: Int, apiKey: String) -> Syncthing,
) {
  sealed interface State {
    data object Stopped : State

    data object Starting : State

    data class Running(
      val api: SyncthingApi,
    ) : State

    data object Stopping : State

    /** It stopped, but nobody asked it to. */
    data class Failed(
      val reason: String,
    ) : State
  }

  private val mutableState = MutableStateFlow<State>(State.Stopped)

  val state: StateFlow<State> = mutableState.asStateFlow()

  /** Who it is meant to be running for. It can take a while to start once there is somebody. */
  private val users = mutableSetOf<Any>()

  /** Whether there is a thread, which there still is while stopping. */
  private var isAlive = false

  /** Runs Syncthing until [user] stops it, and so does everybody else who started it. */
  @Synchronized
  fun start(user: Any) {
    users += user
    if (isAlive) return
    isAlive = true
    mutableState.value = State.Starting
    Syncthing.thread(::runWhileWanted).start()
  }

  @Synchronized
  fun stop(user: Any) {
    users -= user
    if (users.isNotEmpty()) return
    (state.value as? State.Running)?.let(::shutDown)
    // If it is still starting, onReady stops it. Until then there is nothing to ask.
  }

  private fun shutDown(running: State.Running) {
    mutableState.value = State.Stopping
    // Callers may be on a thread that is not allowed to use the network.
    thread(name = "syncthing-stop") {
      try {
        running.api.post("system/shutdown")
      } catch (e: IOException) {
        // It is allowed to stop before it has answered, and may have been doing so anyway.
      }
    }
  }

  private fun runWhileWanted() {
    do {
      val outcome = runOnce()
    } while (shouldRunAgain(outcome))
  }

  /** Decides what to do once Syncthing has stopped, given its exit status or what went wrong. */
  @Synchronized
  private fun shouldRunAgain(outcome: Result<Int>): Boolean {
    val status = outcome.getOrNull()
    val wasAskedToStop = state.value == State.Stopping
    // Changing one's mind while it was stopping counts. Otherwise a clean exit is because of the
    // shutdown button in the web GUI, and is to be respected.
    if (users.isNotEmpty() &&
      (status == EXIT_RESTART || (wasAskedToStop && status == EXIT_SUCCESS))
    ) {
      mutableState.value = State.Starting
      return true
    }
    users.clear()
    isAlive = false
    mutableState.value =
      when (status) {
        EXIT_SUCCESS, EXIT_RESTART -> State.Stopped
        null -> State.Failed(outcome.exceptionOrNull().toString())
        else -> State.Failed("Syncthing exited with status $status")
      }
    return false
  }

  private fun runOnce(): Result<Int> {
    val port = choosePort()
    val apiKey = UUID.randomUUID().toString()
    val exited = CountDownLatch(1)
    thread(name = "syncthing-watch") {
      val api = SyncthingApi(port, apiKey)
      while (!exited.await(POLL_MILLIS, TimeUnit.MILLISECONDS)) {
        if (api.isReady()) {
          onReady(api, exited)
          break
        }
      }
    }
    return try {
      // This includes errors, such as running out of memory: they end Syncthing, but not the app.
      runCatching { create(port, apiKey).run() }
    } finally {
      exited.countDown()
    }
  }

  @Synchronized
  private fun onReady(
    api: SyncthingApi,
    exited: CountDownLatch,
  ) {
    if (exited.count == 0L) return
    val running = State.Running(api)
    mutableState.value = running
    if (users.isEmpty()) shutDown(running)
  }

  private companion object {
    const val EXIT_SUCCESS = 0
    const val EXIT_RESTART = 3
    const val POLL_MILLIS = 200L
    const val USUAL_PORT = 8384

    /** Syncthing's usual port if it is free. It will not be if there is another Syncthing. */
    fun choosePort(): Int =
      try {
        portIfFree(USUAL_PORT)
      } catch (e: IOException) {
        portIfFree(0)
      }

    fun portIfFree(port: Int): Int =
      ServerSocket().use {
        it.reuseAddress = true
        it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        it.localPort
      }
  }
}
