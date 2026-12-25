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

//go:build !purego

package gcm

import (
	"crypto/internal/fips140/aes"
	"crypto/internal/fips140deps/byteorder"
	"unsafe"
)

// The host does the encryption. CryptoHost.kt is the other side of this.
//
// It only handles the sizes of nonce and tag that TLS uses. Nothing in Syncthing needs others, but
// they still work, slowly.

//go:wasmimport crypto aes_gcm_seal
//go:noescape
func aes_gcm_seal(key *byte, keyLen uint32, nonce, plaintext *byte, plaintextLen uint32, data *byte, dataLen uint32, out *byte)

// This returns 0 if the ciphertext, which ends with the tag, is authentic. Otherwise it leaves out alone.
//
//go:wasmimport crypto aes_gcm_open
//go:noescape
func aes_gcm_open(key *byte, keyLen uint32, nonce, ciphertext *byte, ciphertextLen uint32, data *byte, dataLen uint32, out *byte) uint32

func checkGenericIsExpected() {}

type gcmPlatformData struct {
	key    [32]byte
	keyLen uint32
}

func initGCM(g *GCM) {
	schedule := aes.EncryptionKeySchedule(&g.cipher)
	// There is a round key of four words before the first round, and then one for each round. AES has
	// six more rounds than there are words in the key.
	words := len(schedule)/4 - 1 - 6
	for i, word := range schedule[:words] {
		byteorder.BEPutUint32(g.key[i*4:], word)
	}
	g.keyLen = uint32(words * 4)
}

func seal(out []byte, g *GCM, nonce, plaintext, data []byte) {
	if len(nonce) != gcmStandardNonceSize || g.tagSize != gcmTagSize {
		sealGeneric(out, g, nonce, plaintext, data)
		return
	}
	aes_gcm_seal(&g.key[0], g.keyLen, &nonce[0],
		unsafe.SliceData(plaintext), uint32(len(plaintext)),
		unsafe.SliceData(data), uint32(len(data)),
		&out[0])
}

func open(out []byte, g *GCM, nonce, ciphertext, data []byte) error {
	if len(nonce) != gcmStandardNonceSize || g.tagSize != gcmTagSize {
		return openGeneric(out, g, nonce, ciphertext, data)
	}
	if aes_gcm_open(&g.key[0], g.keyLen, &nonce[0],
		&ciphertext[0], uint32(len(ciphertext)),
		unsafe.SliceData(data), uint32(len(data)),
		unsafe.SliceData(out)) != 0 {
		return errOpen
	}
	return nil
}
