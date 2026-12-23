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
package uk.aylett.syncthing.sqlite

/**
 * A compiled statement. Parameters are numbered from 1 and columns from 0, as in SQLite's own API.
 * Not thread-safe; see [Sqlite].
 */
class Statement internal constructor(
  private val connection: Connection,
  private val handle: Int,
) : AutoCloseable {
  private val exports = connection.sqlite.exports
  private val memory = connection.sqlite.memory
  private var closed = false

  val parameterCount: Int get() = exports.sqlite3BindParameterCount(handle)

  val columnCount: Int get() = exports.sqlite3ColumnCount(handle)

  /** The number of the parameter called [name], including its `:` or `@`, or 0 if there is none. */
  fun parameterIndex(name: String): Int =
    connection.sqlite.withBytes(name.encodeToByteArray() + 0) { address, _ ->
      exports.sqlite3BindParameterIndex(handle, address)
    }

  fun bindNull(index: Int) = connection.check(exports.sqlite3BindNull(handle, index))

  fun bindLong(
    index: Int,
    value: Long,
  ) = connection.check(exports.sqlite3BindInt64(handle, index, value))

  fun bindDouble(
    index: Int,
    value: Double,
  ) = connection.check(exports.sqlite3BindDouble(handle, index, value))

  /** Binds UTF-8 text. */
  fun bindText(
    index: Int,
    value: ByteArray,
  ) = connection.sqlite.withBytes(value) { address, size ->
    connection.check(exports.bindText(handle, index, address, size))
  }

  fun bindBlob(
    index: Int,
    value: ByteArray,
  ) = connection.sqlite.withBytes(value) { address, size ->
    connection.check(exports.bindBlob(handle, index, address, size))
  }

  /** Moves to the next row, and returns false when there are no more. */
  fun step(): Boolean =
    when (val result = exports.sqlite3Step(handle)) {
      Sqlite.ROW -> true
      Sqlite.DONE -> false
      else -> throw connection.failure(result)
    }

  /** Makes the statement ready to run again, and forgets the parameters. */
  fun reset() {
    // The result repeats the last step's error, which has been reported already.
    exports.sqlite3Reset(handle)
    exports.sqlite3ClearBindings(handle)
  }

  fun columnName(index: Int): String = memory.readCString(exports.sqlite3ColumnName(handle, index))

  /** The type the column was declared with, or null for an expression. */
  fun columnDeclaredType(index: Int): String? =
    exports.sqlite3ColumnDecltype(handle, index).takeIf { it != 0 }?.let(memory::readCString)

  /** The type of the value in the current row. */
  fun columnType(index: Int): ColumnType =
    ColumnType.entries[exports.sqlite3ColumnType(handle, index) - 1]

  fun columnLong(index: Int): Long = exports.sqlite3ColumnInt64(handle, index)

  fun columnDouble(index: Int): Double = exports.sqlite3ColumnDouble(handle, index)

  /** The bytes of a blob, or of text as UTF-8. */
  fun columnBytes(index: Int): ByteArray {
    // The order matters: asking for the blob settles which encoding the length is measured in.
    val address = exports.sqlite3ColumnBlob(handle, index)
    val size = exports.sqlite3ColumnBytes(handle, index)
    return if (size == 0) ByteArray(0) else memory.readBytes(address, size)
  }

  override fun close() {
    if (closed) return
    closed = true
    // As with reset, the result is old news.
    exports.sqlite3Finalize(handle)
  }
}

/** In the order of SQLite's own codes, which start at 1. */
enum class ColumnType { INTEGER, FLOAT, TEXT, BLOB, NULL }
