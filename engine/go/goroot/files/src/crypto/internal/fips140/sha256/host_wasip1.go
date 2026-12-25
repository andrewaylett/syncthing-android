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

package sha256

import (
	"errors"
	"runtime"
	"unsafe"
)

// The host can hash far faster than we can, so it gets anything big. CryptoHost.kt is the other side
// of this.
//
// Java does not let anyone see the state of a hash that is not finished, so a Digest cannot move from
// here to there half way. It is the size of the first write that decides which it will be. Files are
// read in big pieces, while keys and most handshakes are small enough to stay here.
const minHostWrite = 1024

//go:wasmimport crypto sha256_sum
//go:noescape
func sha256_sum(p *byte, n uint32, out *[size]byte)

//go:wasmimport crypto sha256_new
func sha256_new() uint32

//go:wasmimport crypto sha256_clone
func sha256_clone(id uint32) uint32

//go:wasmimport crypto sha256_free
func sha256_free(id uint32)

//go:wasmimport crypto sha256_reset
func sha256_reset(id uint32)

//go:wasmimport crypto sha256_update
//go:noescape
func sha256_update(id uint32, p *byte, n uint32)

// sha256_current_sum does not disturb the hash, which can have more written to it.
//
//go:wasmimport crypto sha256_current_sum
//go:noescape
func sha256_current_sum(id uint32, out *[size]byte)

var errOnHost = errors.New("crypto/sha256: the host has the state of this hash")

// hostDigest is a hash that the host keeps until this is garbage. Each belongs to one Digest.
type hostDigest struct {
	id uint32
}

func newHostDigest(id uint32) *hostDigest {
	h := &hostDigest{id}
	runtime.AddCleanup(h, sha256_free, id)
	return h
}

// hostState is part of a Digest. Resetting that keeps the hostDigest, to use again.
type hostState struct {
	digest *hostDigest
	inUse  bool
}

// SumOnHost hashes data if it is big enough for that to be worthwhile, and otherwise returns false.
func SumOnHost(data []byte) (sum [size]byte, ok bool) {
	if len(data) < minHostWrite {
		return sum, false
	}
	sha256_sum(&data[0], uint32(len(data)), &sum)
	return sum, true
}

// writeToHost returns whether the host has taken p. If not, it is to be hashed here.
func (d *Digest) writeToHost(p []byte) bool {
	if !d.host.inUse {
		if d.len != 0 || d.is224 || len(p) < minHostWrite {
			return false
		}
		if d.host.digest == nil {
			d.host.digest = newHostDigest(sha256_new())
		} else {
			sha256_reset(d.host.digest.id)
		}
		d.host.inUse = true
	}
	d.len += uint64(len(p))
	sha256_update(d.host.digest.id, unsafe.SliceData(p), uint32(len(p)))
	runtime.KeepAlive(d.host.digest)
	return true
}

func (d *Digest) sumFromHost() (sum [size]byte) {
	sha256_current_sum(d.host.digest.id, &sum)
	runtime.KeepAlive(d.host.digest)
	return sum
}

// clone returns the state for a copy of the Digest that has this one.
func (s *hostState) clone() hostState {
	if !s.inUse {
		return hostState{}
	}
	id := sha256_clone(s.digest.id)
	runtime.KeepAlive(s.digest)
	return hostState{digest: newHostDigest(id), inUse: true}
}
