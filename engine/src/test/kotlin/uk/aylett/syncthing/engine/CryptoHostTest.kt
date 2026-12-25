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
import org.junit.jupiter.api.Test
import run.endive.runtime.Instance
import run.endive.wasm.Parser
import java.security.MessageDigest

class CryptoHostTest {
  private val instance =
    Instance
      .builder(Parser.parse(ONE_PAGE_OF_MEMORY.map(Int::toByte).toByteArray()))
      .build()
  private val memory = instance.memory()
  private val functions = CryptoHost().functions.associateBy { it.name() }
  private val text = "some text".encodeToByteArray()

  @Test
  fun `a hash can be continued after taking its sum or copying it`() {
    val original = call("sha256_new")
    update(original, "one")
    val copy = call("sha256_clone", original)
    assertArrayEquals(sha256("one"), sum(original))
    update(original, " two")
    update(copy, " three")
    assertArrayEquals(sha256("one two"), sum(original))
    assertArrayEquals(sha256("one three"), sum(copy))
  }

  @Test
  fun `seals and opens`() {
    seal()
    assertEquals(0, open())
    assertArrayEquals(text, memory.readBytes(OPENED, text.size))
  }

  @Test
  fun `the same nonce can be used again`() {
    seal()
    val sealed = memory.readBytes(SEALED, text.size + TAG_BYTES)
    seal()
    assertArrayEquals(sealed, memory.readBytes(SEALED, text.size + TAG_BYTES))
  }

  @Test
  fun `refuses what has been tampered with, and then carries on`() {
    seal()
    memory.writeByte(SEALED, (memory.read(SEALED) + 1).toByte())
    assertEquals(1, open())
    assertArrayEquals(ByteArray(text.size), memory.readBytes(OPENED, text.size))

    seal()
    assertEquals(0, open())
  }

  private fun seal() {
    memory.write(INPUT, text)
    call("aes_gcm_seal", KEY, 16, NONCE, INPUT, text.size, DATA, 5, SEALED)
  }

  private fun open() =
    call("aes_gcm_open", KEY, 16, NONCE, SEALED, text.size + TAG_BYTES, DATA, 5, OPENED)

  private fun update(
    hash: Int,
    text: String,
  ) {
    memory.write(INPUT, text.encodeToByteArray())
    call("sha256_update", hash, INPUT, text.length)
  }

  private fun sum(hash: Int): ByteArray {
    call("sha256_current_sum", hash, SUM)
    return memory.readBytes(SUM, 32)
  }

  private fun sha256(text: String) =
    MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())

  private fun call(
    name: String,
    vararg args: Int,
  ): Int {
    val result =
      functions
        .getValue(name)
        .handle()
        .apply(instance, *LongArray(args.size) { args[it].toLong() })
    return result?.single()?.toInt() ?: 0
  }

  private companion object {
    val ONE_PAGE_OF_MEMORY = listOf(0, 'a'.code, 's'.code, 'm'.code, 1, 0, 0, 0, 5, 3, 1, 0, 1)

    const val TAG_BYTES = 16

    // Places in memory.
    const val KEY = 0
    const val NONCE = 100
    const val DATA = 200
    const val INPUT = 300
    const val SEALED = 400
    const val OPENED = 500
    const val SUM = 600
  }
}
