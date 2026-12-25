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

import run.endive.runtime.HostFunction
import run.endive.runtime.Memory
import run.endive.wasm.types.ValType.I32
import java.security.InvalidAlgorithmParameterException
import java.security.MessageDigest
import java.security.spec.AlgorithmParameterSpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Does the cryptography that Syncthing spends its time on: SHA-256, for the contents of files, and
 * AES-GCM, for what it sends and receives. Go does the rest itself.
 *
 * `host_wasip1.go` and `gcm_wasip1.go` are the other side of this.
 */
internal class CryptoHost {
  private val digests = Handles<MessageDigest>()
  private val oneOff = newDigest()
  private var sealing = newCipher()
  private val opening = newCipher()

  val functions: Array<HostFunction> =
    HostModule("crypto")
      .apply {
        unit("sha256_sum", I32, I32, I32) { memory, args ->
          memory.write(args.int(2), oneOff.digest(memory.bytes(args, 0)))
        }
        int("sha256_new") { _, _ -> digests.add(newDigest()) }
        int("sha256_clone", I32) { _, args -> digests.add(digests[args.int(0)].copy()) }
        unit("sha256_free", I32) { _, args -> digests.remove(args.int(0)) }
        unit("sha256_reset", I32) { _, args -> digests[args.int(0)].reset() }
        unit("sha256_update", I32, I32, I32) { memory, args ->
          digests[args.int(0)].update(memory.bytes(args, 1))
        }
        unit("sha256_current_sum", I32, I32) { memory, args ->
          memory.write(args.int(1), digests[args.int(0)].copy().digest())
        }
        unit("aes_gcm_seal", I32, I32, I32, I32, I32, I32, I32, I32) { memory, args ->
          val key = memory.key(args)
          val nonce = memory.nonce(args)
          try {
            sealing.init(Cipher.ENCRYPT_MODE, key, nonce)
          } catch (_: InvalidAlgorithmParameterException) {
            // Java objects to using a nonce twice in a row. It is usually right, but Go leaves that to
            // the caller, and QUIC has a use for it.
            sealing = newCipher()
            sealing.init(Cipher.ENCRYPT_MODE, key, nonce)
          }
          memory.write(args.int(7), sealing.process(memory, args))
        }
        int("aes_gcm_open", I32, I32, I32, I32, I32, I32, I32, I32) { memory, args ->
          opening.init(Cipher.DECRYPT_MODE, memory.key(args), memory.nonce(args))
          try {
            memory.write(args.int(7), opening.process(memory, args))
            0
          } catch (_: AEADBadTagException) {
            1
          }
        }
      }.functions

  private fun Memory.key(args: LongArray) = SecretKeySpec(bytes(args, 0), "AES")

  private fun Memory.nonce(args: LongArray): AlgorithmParameterSpec =
    GCMParameterSpec(TAG_BITS, readBytes(args.int(2), NONCE_BYTES))

  private fun Cipher.process(
    memory: Memory,
    args: LongArray,
  ): ByteArray {
    updateAAD(memory.bytes(args, 5))
    return doFinal(memory.bytes(args, 3))
  }

  private companion object {
    const val NONCE_BYTES = 12
    const val TAG_BITS = 128

    fun newDigest(): MessageDigest = MessageDigest.getInstance("SHA-256")

    fun MessageDigest.copy() = clone() as MessageDigest

    fun newCipher(): Cipher = Cipher.getInstance("AES/GCM/NoPadding")
  }
}
