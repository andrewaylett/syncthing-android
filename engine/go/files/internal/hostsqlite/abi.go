//go:build wasip1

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

// Package hostsqlite is a database/sql driver for the SQLite that the Android app hosts.
//
// SQLite is a WASM module of its own, beside this one, because compiling it through Go makes
// functions too big for the JVM. The host copies arguments and results between the two.
package hostsqlite

import "unsafe"

// Handles are the host's, and a statement is only ever used with the connection that made it.
// Functions that can fail return an SQLite result code, and leave the message for errorMessage.

//go:wasmimport sqlite open
//go:noescape
func hostOpen(path *byte, pathLen uint32, db *int32) int32

//go:wasmimport sqlite close
func hostClose(db int32) int32

//go:wasmimport sqlite error_message
//go:noescape
func hostErrorMessage(buf *byte, bufLen uint32) uint32

//go:wasmimport sqlite changes
func hostChanges(db int32) int64

//go:wasmimport sqlite last_insert_rowid
func hostLastInsertRowID(db int32) int64

//go:wasmimport sqlite prepare
//go:noescape
func hostPrepare(db int32, sql *byte, sqlLen uint32, stmt *int32, consumed *uint32) int32

//go:wasmimport sqlite finalize
func hostFinalize(stmt int32)

//go:wasmimport sqlite reset
func hostReset(stmt int32)

//go:wasmimport sqlite parameter_count
func hostParameterCount(stmt int32) int32

//go:wasmimport sqlite bind_null
func hostBindNull(stmt int32, index int32) int32

//go:wasmimport sqlite bind_int64
func hostBindInt64(stmt int32, index int32, value int64) int32

//go:wasmimport sqlite bind_double
func hostBindDouble(stmt int32, index int32, value float64) int32

//go:wasmimport sqlite bind_text
//go:noescape
func hostBindText(stmt int32, index int32, value *byte, valueLen uint32) int32

//go:wasmimport sqlite bind_blob
//go:noescape
func hostBindBlob(stmt int32, index int32, value *byte, valueLen uint32) int32

//go:wasmimport sqlite step
func hostStep(stmt int32) int32

//go:wasmimport sqlite column_count
func hostColumnCount(stmt int32) int32

//go:wasmimport sqlite column_name
//go:noescape
func hostColumnName(stmt int32, index int32, buf *byte, bufLen uint32) uint32

//go:wasmimport sqlite column_type
func hostColumnType(stmt int32, index int32) int32

//go:wasmimport sqlite column_int64
func hostColumnInt64(stmt int32, index int32) int64

//go:wasmimport sqlite column_double
func hostColumnDouble(stmt int32, index int32) float64

//go:wasmimport sqlite column_bytes
//go:noescape
func hostColumnBytes(stmt int32, index int32, buf *byte, bufLen uint32) uint32

// SQLite's result codes and column types.
const (
	sqliteOK   = 0
	sqliteBusy = 5
	sqliteRow  = 100
	sqliteDone = 101

	typeInteger = 1
	typeFloat   = 2
	typeText    = 3
	typeBlob    = 4
	typeNull    = 5
)

// readBytes calls a host function that fills a buffer and returns the full length, going round
// again if the buffer turns out to have been too small.
func readBytes(fill func(buf *byte, bufLen uint32) uint32) []byte {
	buf := make([]byte, 256)
	for {
		n := fill(unsafe.SliceData(buf), uint32(len(buf)))
		if int(n) <= len(buf) {
			return buf[:n:n]
		}
		buf = make([]byte, n)
	}
}
