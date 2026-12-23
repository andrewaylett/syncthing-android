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

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uk.aylett.syncthing.engine.Syncthing
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * Runs Syncthing on Android itself, which is not quite the JVM that the engine's own tests use. Those
 * are the ones that look closely at what it does.
 */
@RunWith(AndroidJUnit4::class)
class EngineTest {
  private val directory =
    File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "engine-test")
  private val folder = File(directory, "folder")
  private val log = ConcurrentLinkedQueue<String>()
  private val exit = CompletableFuture<Int>()

  @Before
  fun clean() {
    directory.deleteRecursively()
    folder.mkdirs()
    // Written before starting, so as never to use the public servers.
    File(directory, "home").mkdirs()
    File(directory, "home/config.xml").writeText(
      """
      <configuration version="52">
        <options>
          <listenAddress>tcp://127.0.0.1:22000</listenAddress>
          <globalAnnounceEnabled>false</globalAnnounceEnabled>
          <localAnnounceEnabled>false</localAnnounceEnabled>
          <relaysEnabled>false</relaysEnabled>
          <natEnabled>false</natEnabled>
          <crashReportingEnabled>false</crashReportingEnabled>
          <urAccepted>-1</urAccepted>
        </options>
      </configuration>
      """,
    )
  }

  @Test
  fun startsScansAndStops() {
    val syncthing =
      Syncthing(
        home = File(directory, "home").toPath(),
        folders = listOf(folder.toPath()),
        guiAddress = "127.0.0.1:$PORT",
        apiKey = API_KEY,
        log = {
          Log.i("EngineTest", it)
          log += it
        },
      )
    Syncthing
      .thread {
        try {
          exit.complete(syncthing.run())
        } catch (e: Throwable) {
          exit.completeExceptionally(e)
        }
      }.start()
    await("the REST API") {
      try {
        request("GET", "system/ping").isNotEmpty()
      } catch (e: IOException) {
        false
      }
    }

    File(folder, "file").writeBytes(ByteArray(FILE_BYTES) { it.toByte() })
    request("POST", "config/folders", """{"id": "test", "path": "$folder"}""")
    await("the file to be scanned") {
      """"localBytes": $FILE_BYTES""" in request("GET", "db/status?folder=test")
    }

    request("POST", "system/shutdown")
    assertEquals(0, exit.get(1, TimeUnit.MINUTES))
    assertTrue(File(directory, "home/index-v2/main.db").exists())
  }

  private fun request(
    method: String,
    path: String,
    body: String? = null,
  ): String {
    val connection =
      URL("http://127.0.0.1:$PORT/rest/$path").openConnection() as HttpURLConnection
    connection.requestMethod = method
    connection.setRequestProperty("X-API-Key", API_KEY)
    if (body != null) {
      connection.doOutput = true
      connection.outputStream.use { it.write(body.encodeToByteArray()) }
    }
    return connection.inputStream.use { it.readBytes().decodeToString() }
  }

  private fun await(
    what: String,
    condition: () -> Boolean,
  ) {
    val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10)
    while (!condition()) {
      if (exit.isDone) {
        val result = runCatching { exit.get() }
        throw AssertionError("stopped: $result\n$logged", result.exceptionOrNull())
      }
      check(System.nanoTime() < deadline) { "timed out waiting for $what:\n$logged" }
      Thread.sleep(200)
    }
  }

  private val logged get() = log.joinToString("\n")

  private companion object {
    const val PORT = 18384
    const val API_KEY = "test"
    const val FILE_BYTES = 1_000_000
  }
}
