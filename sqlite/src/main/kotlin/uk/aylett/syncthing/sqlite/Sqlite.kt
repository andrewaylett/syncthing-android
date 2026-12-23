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

import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.wasi.WasiOptions
import run.endive.wasi.WasiPreview1
import uk.aylett.syncthing.sqlite.wasm.SqliteModule
import uk.aylett.syncthing.sqlite.wasm.Sqlite_ModuleExports
import java.nio.file.Path

/**
 * SQLite, compiled from C to WASM and translated to JVM bytecode.
 *
 * **Not thread-safe**, including across connections: they all share one WASM instance. Every call
 * must come from the same thread, or be otherwise serialised.
 *
 * Nothing else may open these databases while they are open here, whether that is another process or
 * a second [Sqlite], because the locks live inside the instance (see `native/vfs.c`).
 *
 * Nor does anything here ever wait for a lock. A caller that gets [SqliteException.isBusy] has to
 * let the other connection make progress and then try again.
 *
 * @param directory where the databases are. SQLite can reach nothing outside it, and puts its
 *   temporary files there.
 */
class Sqlite(
  directory: Path,
) : AutoCloseable {
  private val root = directory.toAbsolutePath().normalize().toString()

  private val wasi =
    WasiPreview1
      .builder()
      .withOptions(
        WasiOptions
          .builder()
          .withDirectory(root, directory)
          .withEnvironment("SQLITE_TMPDIR", root)
          .build(),
      ).build()

  internal val exports =
    Sqlite_ModuleExports(
      Instance
        .builder(SqliteModule.load())
        .withMachineFactory(SqliteModule::create)
        .withImportValues(ImportValues.builder().addFunction(*wasi.toHostFunctions()).build())
        // This is a WASI "reactor": a library with an initialiser, rather than a program.
        .withStart(false)
        .build(),
    ).apply { _initialize() }

  internal val memory = exports.memory()

  /** Four bytes for whichever call is in progress to return a pointer through. */
  internal val scratch = allocate(Int.SIZE_BYTES)

  val version: String get() = memory.readCString(exports.sqlite3Libversion())

  /** Opens [path], which must be absolute, creating the database if need be. */
  fun open(path: String): Connection {
    val result =
      withBytes(path.encodeToByteArray() + 0) { name, _ ->
        exports.sqlite3OpenV2(name, scratch, OPEN_READWRITE or OPEN_CREATE, 0)
      }
    // SQLite returns a connection even when it fails, to carry the error message.
    val connection = Connection(this, memory.readInt(scratch))
    if (result != OK) {
      val failure = connection.failure(result)
      connection.close()
      throw failure
    }
    exports.sqlite3ExtendedResultCodes(connection.handle, 1)
    return connection
  }

  override fun close() = wasi.close()

  /** Copies [bytes] into the module for the duration of [block], which gets address and length. */
  internal inline fun <T> withBytes(
    bytes: ByteArray,
    block: (Int, Int) -> T,
  ): T {
    // malloc(0) may return null, which would look like running out of memory.
    val address = allocate(bytes.size.coerceAtLeast(1))
    try {
      memory.write(address, bytes, 0, bytes.size)
      return block(address, bytes.size)
    } finally {
      exports.free(address)
    }
  }

  internal fun allocate(size: Int): Int =
    exports.malloc(size).also {
      if (it == 0) throw SqliteException(NOMEM, "could not allocate $size bytes")
    }

  internal companion object {
    const val OK = 0
    const val BUSY = 5
    const val NOMEM = 7
    const val ROW = 100
    const val DONE = 101
    const val OPEN_READWRITE = 0x2
    const val OPEN_CREATE = 0x4
  }
}

/** @property code SQLite's extended result code. */
class SqliteException(
  val code: Int,
  message: String,
) : Exception("$message ($code)") {
  /** Another connection holds a lock. The low byte is the primary result code. */
  val isBusy: Boolean get() = code and 0xFF == Sqlite.BUSY
}
