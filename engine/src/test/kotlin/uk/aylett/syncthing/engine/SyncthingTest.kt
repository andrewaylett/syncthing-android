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

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.DatagramSocket
import java.nio.file.Path
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.random.Random

class SyncthingTest {
  @TempDir
  lateinit var directory: Path

  @Test
  fun `starts, keeps its identity when restarted, and stops when asked`() {
    val first = Node(directory)
    val id = first.id
    for (file in listOf("key.pem", "cert.pem", "config.xml", "index-v2/main.db")) {
      assertTrue(first.home.resolve(file).exists(), file)
    }
    assertEquals(0, first.shutDown())

    val second = Node(directory)
    assertEquals(id, second.id)
    assertEquals(0, second.shutDown())
  }

  @Test
  fun `two of them synchronise a folder`() {
    val (a, b) = listOf("a", "b").map { Node(directory.resolve(it)) }
    a.shareWith(b)
    b.shareWith(a)

    // Big enough to be split into blocks.
    val content = Random(1).nextBytes(3_000_000)
    a.folder.resolve("from a").writeBytes(content)
    a.scan()
    val arrived = b.folder.resolve("from a")
    b.await("a file from a") { arrived.exists() }
    assertArrayEquals(content, arrived.readBytes())

    arrived.deleteExisting()
    b.folder.resolve("from b").writeBytes(content.copyOf(1000))
    b.scan()
    a.await("a file from b") { a.folder.resolve("from b").exists() }
    a.await("the deletion of the first file") { !a.folder.resolve("from a").exists() }

    assertEquals(listOf(0, 0), listOf(a, b).map(Node::shutDown))
  }

  @Test
  fun `finds devices on the local network`() {
    val port = DatagramSocket(0).use { it.localPort }
    val node = Node(directory, discoveryPort = port)
    node.await("IPv4 discovery") {
      """"IPv4 local": { "error": null }""" in
        node.api.get("system/status").replace(Regex("\\s+"), " ")
    }

    // Broadcasts come back to whoever sent them, so this shows both that it can and that it hears.
    node.api.post("system/loglevels", """{"discover": "DEBUG"}""")
    node.await("its own announcement") {
      node.api
        .get("system/log")
        .lines()
        .any { "Received local announcement" in it && node.id.substringBefore('-') in it }
    }
    // It has the same port, but must not get in the way.
    assertFalse("address already in use" in node.api.get("system/status"))
    assertEquals(0, node.shutDown())
  }

  @Test
  fun `does not try to watch folders for changes`() {
    val node = Node(directory)
    val isWatching = Regex(""""fsWatcherEnabled":\s*true""")
    assertFalse(isWatching in node.api.get("config/defaults/folder"))

    // The web GUI does this when the type of a folder is chosen.
    node.api.post(
      "config/folders",
      """{"id": "test", "path": "${node.folder}", "fsWatcherEnabled": true}""",
    )
    node.await("watching to be turned off") { isWatching !in node.api.get("config/folders") }
    val hasNoError = Regex(""""watchError":\s*""""")
    node.await("the error to go") { hasNoError in node.api.get("db/status?folder=test") }
    assertEquals(0, node.shutDown())
  }

  // Two of our own would agree with each other even if they were both wrong, so these ask Java.

  @Test
  fun `hashes files correctly`() {
    val node = Node(directory)
    node.api.post("config/folders", Node.folder(node.folder, node.id))
    // Hashed by Go, by the host in one go, and by the host as two blocks in several pieces.
    for (size in listOf(500, 5_000, 200_000)) {
      val content = Random(size).nextBytes(size)
      node.folder.resolve("$size").writeBytes(content)
      node.scan()

      val hashes = content.asList().chunked(BLOCK_BYTES) { sha256(it.toByteArray()) }
      val expected = Base64.getEncoder().encodeToString(sha256(hashes.reduce(ByteArray::plus)))
      val file = node.api.get("db/file?folder=test&file=$size")
      assertTrue(""""blocksHash": "$expected"""" in file, file)
    }
    assertEquals(0, node.shutDown())
  }

  @Test
  fun `prefers AES for its connections, and gets it right`() {
    val node = Node(directory)
    val trustAnyone =
      object : X509TrustManager {
        override fun checkClientTrusted(
          chain: Array<X509Certificate>,
          type: String,
        ) = Unit

        override fun checkServerTrusted(
          chain: Array<X509Certificate>,
          type: String,
        ) = Unit

        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
      }
    val tls = SSLContext.getInstance("TLSv1.3").apply { init(null, arrayOf(trustAnyone), null) }

    fun connect(vararg suites: String): String =
      (tls.socketFactory.createSocket("127.0.0.1", node.syncPort) as SSLSocket).use {
        it.soTimeout = 60_000
        it.enabledCipherSuites = suites
        it.startHandshake()
        // Syncthing hangs up on us, as we have no certificate. If it could not make out what we said
        // then that would be an error instead.
        assertEquals(-1, it.inputStream.read())
        it.session.cipherSuite
      }

    val aes128 = "TLS_AES_128_GCM_SHA256"
    val aes256 = "TLS_AES_256_GCM_SHA384"
    assertEquals(aes128, connect(aes256, aes128, "TLS_CHACHA20_POLY1305_SHA256"))
    assertEquals(aes256, connect(aes256))
    assertEquals(0, node.shutDown())
  }

  private fun sha256(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

  private companion object {
    /** What Syncthing uses for small files. */
    const val BLOCK_BYTES = 128 shl 10
  }
}
