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
import run.endive.wasm.types.ValType.F64
import run.endive.wasm.types.ValType.I32
import run.endive.wasm.types.ValType.I64
import uk.aylett.syncthing.sqlite.ColumnType
import uk.aylett.syncthing.sqlite.Connection
import uk.aylett.syncthing.sqlite.Sqlite
import uk.aylett.syncthing.sqlite.SqliteException
import uk.aylett.syncthing.sqlite.Statement

/**
 * The host's side of the Go `hostsqlite` driver, whose `abi.go` describes these functions.
 *
 * Every call is made on the thread Syncthing runs on, which is what keeps [Sqlite] safe.
 */
internal class SqliteHost(
  private val sqlite: Sqlite,
) {
  private val connections = Handles<Connection>()
  private val statements = Handles<Statement>()
  private var lastError = ""

  val functions: Array<HostFunction> =
    HostModule("sqlite")
      .apply {
        int("open", I32, I32, I32) { memory, args ->
          attempt {
            val connection = sqlite.open(memory.bytes(args, 0).decodeToString())
            memory.writeI32(args.int(2), connections.add(connection))
          }
        }
        int("close", I32) { _, args -> attempt { connections.remove(args.int(0)).close() } }
        int("error_message", I32, I32) { memory, args ->
          memory.fill(args, 0, lastError.encodeToByteArray())
        }
        long("changes", I32) { _, args -> connections[args.int(0)].changes }
        long("last_insert_rowid", I32) { _, args -> connections[args.int(0)].lastInsertRowId }

        int("prepare", I32, I32, I32, I32, I32) { memory, args ->
          attempt {
            val (statement, consumed) = connections[args.int(0)].prepare(memory.bytes(args, 1))
            memory.writeI32(args.int(3), statement?.let(statements::add) ?: 0)
            memory.writeI32(args.int(4), consumed)
          }
        }
        unit("finalize", I32) { _, args -> statements.remove(args.int(0)).close() }
        unit("reset", I32) { _, args -> statements[args.int(0)].reset() }
        int("parameter_count", I32) { _, args -> statements[args.int(0)].parameterCount }

        int("bind_null", I32, I32) { _, args ->
          attempt { statements[args.int(0)].bindNull(args.int(1)) }
        }
        int("bind_int64", I32, I32, I64) { _, args ->
          attempt { statements[args.int(0)].bindLong(args.int(1), args[2]) }
        }
        int("bind_double", I32, I32, F64) { _, args ->
          attempt { statements[args.int(0)].bindDouble(args.int(1), args.double(2)) }
        }
        int("bind_text", I32, I32, I32, I32) { memory, args ->
          attempt { statements[args.int(0)].bindText(args.int(1), memory.bytes(args, 2)) }
        }
        int("bind_blob", I32, I32, I32, I32) { memory, args ->
          attempt { statements[args.int(0)].bindBlob(args.int(1), memory.bytes(args, 2)) }
        }

        int("step", I32) { _, args ->
          var more = false
          val error = attempt { more = statements[args.int(0)].step() }
          when {
            error != OK -> error
            more -> ROW
            else -> DONE
          }
        }
        int("column_count", I32) { _, args -> statements[args.int(0)].columnCount }
        int("column_name", I32, I32, I32, I32) { memory, args ->
          val name = statements[args.int(0)].columnName(args.int(1))
          memory.fill(args, 2, name.encodeToByteArray())
        }
        int("column_type", I32, I32) { _, args ->
          when (statements[args.int(0)].columnType(args.int(1))) {
            ColumnType.INTEGER -> 1
            ColumnType.FLOAT -> 2
            ColumnType.TEXT -> 3
            ColumnType.BLOB -> 4
            ColumnType.NULL -> 5
          }
        }
        long("column_int64", I32, I32) { _, args ->
          statements[args.int(0)].columnLong(args.int(1))
        }
        double("column_double", I32, I32) { _, args ->
          statements[args.int(0)].columnDouble(args.int(1))
        }
        int("column_bytes", I32, I32, I32, I32) { memory, args ->
          memory.fill(args, 2, statements[args.int(0)].columnBytes(args.int(1)))
        }
      }.functions

  private inline fun attempt(action: () -> Unit): Int =
    try {
      action()
      OK
    } catch (e: SqliteException) {
      lastError = e.message.orEmpty()
      e.code
    }

  private companion object {
    const val OK = 0
    const val ROW = 100
    const val DONE = 101
  }
}

/** Numbers, from [first] up, standing in for objects that WASM code cannot hold. */
internal class Handles<T : Any>(
  first: Int = 1,
) {
  private val objects = HashMap<Int, T>()
  private var next = first

  val values: Collection<T> get() = objects.values

  fun add(value: T): Int {
    // Not reusing numbers means that using a stale one is an error rather than a mix-up.
    val handle = next++
    objects[handle] = value
    return handle
  }

  fun find(handle: Int): T? = objects[handle]

  operator fun get(handle: Int): T = checkNotNull(find(handle)) { "no such handle: $handle" }

  fun remove(handle: Int): T = get(handle).also { objects.remove(handle) }
}
