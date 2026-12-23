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

/** One connection to a database. Not thread-safe; see [Sqlite]. */
class Connection internal constructor(
  internal val sqlite: Sqlite,
  internal val handle: Int,
) : AutoCloseable {
  private var closed = false

  /** Rows changed by the last INSERT, UPDATE or DELETE. */
  val changes: Long get() = sqlite.exports.sqlite3Changes64(handle)

  val lastInsertRowId: Long get() = sqlite.exports.sqlite3LastInsertRowid(handle)

  /** Whether a transaction is open. SQLite can roll one back by itself after some errors. */
  val inTransaction: Boolean get() = sqlite.exports.sqlite3GetAutocommit(handle) == 0

  /**
   * Compiles the first statement in [sql].
   *
   * [Prepared.statement] is null if there was nothing but white space and comments.
   * [Prepared.consumed] says how many bytes were used, for carrying on with the next statement.
   */
  fun prepare(sql: ByteArray): Prepared =
    sqlite.withBytes(sql + 0) { text, size ->
      val statement = sqlite.scratch
      val tail = sqlite.allocate(Int.SIZE_BYTES)
      try {
        check(sqlite.exports.sqlite3PrepareV2(handle, text, size, statement, tail))
        val compiled = sqlite.memory.readInt(statement)
        Prepared(
          statement = if (compiled == 0) null else Statement(this, compiled),
          consumed = sqlite.memory.readInt(tail) - text,
        )
      } finally {
        sqlite.exports.free(tail)
      }
    }

  /** Runs every statement in [sql], ignoring any rows. */
  fun execute(sql: String) {
    var rest = sql.encodeToByteArray()
    while (rest.isNotEmpty()) {
      val (statement, consumed) = prepare(rest)
      statement?.use { while (it.step()) Unit }
      rest = rest.copyOfRange(consumed, rest.size)
    }
  }

  /** If any statements are still open, SQLite puts off closing until the last of them is closed. */
  override fun close() {
    if (closed) return
    closed = true
    check(sqlite.exports.sqlite3CloseV2(handle))
  }

  internal fun check(result: Int) {
    if (result != Sqlite.OK) throw failure(result)
  }

  internal fun failure(result: Int) =
    SqliteException(result, sqlite.memory.readCString(sqlite.exports.sqlite3Errmsg(handle)))
}

data class Prepared(
  val statement: Statement?,
  val consumed: Int,
)
