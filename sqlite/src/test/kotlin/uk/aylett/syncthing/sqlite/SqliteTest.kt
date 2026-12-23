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

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

class SqliteTest {
  @TempDir
  lateinit var directory: Path

  private lateinit var sqlite: Sqlite
  private val database get() = directory.resolve("test.db")

  @BeforeEach
  fun load() {
    sqlite = Sqlite(directory)
  }

  @AfterEach
  fun unload() = sqlite.close()

  private fun open() = sqlite.open(database.toString())

  private fun Connection.query(sql: String): List<String?> =
    prepare(sql.encodeToByteArray()).statement!!.use { statement ->
      buildList {
        while (statement.step()) {
          add(
            when (statement.columnType(0)) {
              ColumnType.NULL -> null
              else -> statement.columnBytes(0).decodeToString()
            },
          )
        }
      }
    }

  @Test
  fun `every type survives a round trip`() {
    open().use { db ->
      db.execute("CREATE TABLE t (i INTEGER, f REAL, t TEXT, b BLOB, e BLOB, n TEXT) STRICT")
      db.prepare("INSERT INTO t VALUES (?, ?, ?, ?, ?, ?)".encodeToByteArray()).statement!!.use {
        it.bindLong(1, Long.MIN_VALUE)
        it.bindDouble(2, 0.1)
        it.bindText(3, "naïve \u0000 café".encodeToByteArray())
        it.bindBlob(4, byteArrayOf(0, -1, 127))
        it.bindBlob(5, ByteArray(0))
        it.bindNull(6)
        assertFalse(it.step())
      }
      db.prepare("SELECT * FROM t".encodeToByteArray()).statement!!.use {
        assertTrue(it.step())
        assertEquals(Long.MIN_VALUE, it.columnLong(0))
        assertEquals(0.1, it.columnDouble(1))
        assertEquals("naïve \u0000 café", it.columnBytes(2).decodeToString())
        assertArrayEquals(byteArrayOf(0, -1, 127), it.columnBytes(3))
        assertEquals(ColumnType.BLOB, it.columnType(4))
        assertEquals(0, it.columnBytes(4).size)
        assertEquals(ColumnType.NULL, it.columnType(5))
        assertEquals("b", it.columnName(3))
        assertEquals("BLOB", it.columnDeclaredType(3))
        assertFalse(it.step())
      }
    }
  }

  @Test
  fun `errors carry SQLite's message and the connection still works`() {
    open().use { db ->
      val failure = assertThrows(SqliteException::class.java) { db.execute("SELECT * FROM nope") }
      assertTrue("no such table: nope" in failure.message!!)
      assertEquals(listOf("1"), db.query("SELECT 1"))
    }
  }

  @Test
  fun `prepare reports how much it consumed`() {
    open().use { db ->
      val sql = "SELECT 1; SELECT 2".encodeToByteArray()
      val (statement, consumed) = db.prepare(sql)
      statement!!.close()
      assertEquals("SELECT 1;".length, consumed)
      assertNull(db.prepare(" -- nothing".encodeToByteArray()).statement)
    }
  }

  @Test
  fun `data outlives the instance that wrote it`() {
    open().use {
      it.execute(
        "PRAGMA journal_mode = WAL; CREATE TABLE t (a); INSERT INTO t VALUES (7)",
      )
    }
    Sqlite(directory).use { other ->
      other.open(database.toString()).use { assertEquals(listOf("7"), it.query("SELECT a FROM t")) }
    }
  }

  @Test
  fun `a WAL left behind by a crash is recovered`() {
    // Never closed, as if the process had been killed.
    open().execute("PRAGMA journal_mode = WAL; CREATE TABLE t (a); INSERT INTO t VALUES (7)")
    assertTrue(directory.resolve("test.db-wal").fileSize() > 0)
    Sqlite(directory).use { other ->
      other.open(database.toString()).use { assertEquals(listOf("7"), it.query("SELECT a FROM t")) }
    }
  }

  @Test
  fun `in WAL mode a reader keeps its snapshot while another connection writes`() {
    open().use { writer ->
      writer.execute("PRAGMA journal_mode = WAL; CREATE TABLE t (a); INSERT INTO t VALUES (1)")
      open().use { reader ->
        reader.execute("BEGIN")
        assertEquals(listOf("1"), reader.query("SELECT count(*) FROM t"))
        writer.execute("INSERT INTO t VALUES (2)")
        assertEquals(listOf("1"), reader.query("SELECT count(*) FROM t"))
        reader.execute("COMMIT")
        assertEquals(listOf("2"), reader.query("SELECT count(*) FROM t"))
      }
    }
  }

  @Test
  fun `a second writer is told the database is busy, and succeeds later`() {
    for (mode in listOf("WAL", "DELETE")) {
      open().use { first ->
        first.execute("PRAGMA journal_mode = $mode; CREATE TABLE IF NOT EXISTS t (a)")
        open().use { second ->
          first.execute("BEGIN IMMEDIATE; INSERT INTO t VALUES (1)")
          assertTrue(first.inTransaction)
          val failure =
            assertThrows(SqliteException::class.java) { second.execute("BEGIN IMMEDIATE") }
          assertTrue(failure.isBusy, mode)
          first.execute("COMMIT")
          second.execute("BEGIN IMMEDIATE; INSERT INTO t VALUES (2); COMMIT")
        }
      }
    }
  }

  @Test
  fun `with a rollback journal a reader blocks the commit, not the other way round`() {
    open().use { writer ->
      writer.execute("CREATE TABLE t (a); INSERT INTO t VALUES (1)")
      open().use { reader ->
        reader.execute("BEGIN")
        reader.query("SELECT a FROM t")
        writer.execute("BEGIN IMMEDIATE; INSERT INTO t VALUES (2)")
        assertTrue(
          assertThrows(SqliteException::class.java) { writer.execute("COMMIT") }.isBusy,
        )
        // The writer is now waiting its turn, and new readers must not overtake it.
        open().use { late ->
          assertTrue(
            assertThrows(SqliteException::class.java) { late.query("SELECT a FROM t") }.isBusy,
          )
        }
        reader.execute("COMMIT")
        writer.execute("COMMIT")
        assertEquals(listOf("2"), reader.query("SELECT count(*) FROM t"))
      }
    }
  }

  @Test
  fun `large sorts and vacuum work, and leave no temporary files`() {
    open().use { db ->
      db.execute(
        """
        PRAGMA cache_size = 10;
        CREATE TABLE t (a, b);
        WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 20000)
          INSERT INTO t SELECT i, randomblob(200) FROM n;
        """.trimIndent(),
      )
      assertEquals(20000, db.query("SELECT a FROM t ORDER BY b").size)
      val before = database.fileSize()
      db.execute("DELETE FROM t WHERE a % 2; VACUUM; PRAGMA integrity_check")
      assertTrue(database.fileSize() < before)
      assertEquals(listOf("ok"), db.query("PRAGMA integrity_check"))
    }
    assertEquals(listOf("test.db"), directory.listDirectoryEntries().map { it.name })
  }

  @Test
  fun `SQLite cannot reach outside its directory`() {
    val outside = directory.resolveSibling("outside-${directory.name}.db")
    assertThrows(SqliteException::class.java) {
      sqlite.open(outside.toString()).use { it.execute("CREATE TABLE t (a)") }
    }
    assertFalse(outside.exists())
  }
}
