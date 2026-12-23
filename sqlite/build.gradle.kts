import uk.aylett.syncthing.build.SqliteWasmTask

plugins {
  alias(libs.plugins.kotlin.jvm)
  id("uk.aylett.syncthing.wasm")
}

val sqliteWasm by tasks.registering(SqliteWasmTask::class) {
  nativeDirectory = layout.projectDirectory.dir("native")
  wasmFile = layout.buildDirectory.file("sqlite/sqlite.wasm")
  defines =
    listOf(
      // vfs.c provides the operating system layer.
      // Do not add SQLITE_DQS=0, though it is recommended: Syncthing has "" for an empty string.
      "SQLITE_OS_OTHER=1",
      "SQLITE_THREADSAFE=0",
      "SQLITE_DEFAULT_MEMSTATUS=0",
      "SQLITE_DEFAULT_WAL_SYNCHRONOUS=1",
      "SQLITE_LIKE_DOESNT_MATCH_BLOBS",
      "SQLITE_OMIT_DEPRECATED",
      "SQLITE_OMIT_LOAD_EXTENSION",
      "SQLITE_OMIT_PROGRESS_CALLBACK",
      "SQLITE_OMIT_SHARED_CACHE",
    )
  exports =
    listOf(
      "malloc",
      "free",
      "bind_text",
      "bind_blob",
      "sqlite3_bind_double",
      "sqlite3_bind_int64",
      "sqlite3_bind_null",
      "sqlite3_bind_parameter_count",
      "sqlite3_bind_parameter_index",
      "sqlite3_changes64",
      "sqlite3_close_v2",
      "sqlite3_column_blob",
      "sqlite3_column_bytes",
      "sqlite3_column_count",
      "sqlite3_column_decltype",
      "sqlite3_column_double",
      "sqlite3_column_int64",
      "sqlite3_column_name",
      "sqlite3_column_type",
      "sqlite3_errmsg",
      "sqlite3_extended_result_codes",
      "sqlite3_finalize",
      "sqlite3_get_autocommit",
      "sqlite3_last_insert_rowid",
      "sqlite3_libversion",
      "sqlite3_open_v2",
      "sqlite3_prepare_v2",
      "sqlite3_reset",
      "sqlite3_step",
      "sqlite3_clear_bindings",
    )
}

wasm {
  wasmFile = sqliteWasm.flatMap { it.wasmFile }
  moduleName = "uk.aylett.syncthing.sqlite.wasm.SqliteModule"
  moduleInterface = "uk.aylett.syncthing.sqlite.wasm.Sqlite"
}

kotlin {
  compilerOptions {
    jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
  }
}

tasks.withType<JavaCompile>().configureEach {
  options.release = 17
}

dependencies {
  api(libs.endive.runtime)
  implementation(libs.endive.wasi)

  testImplementation(libs.junit.jupiter)
  testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
  useJUnitPlatform()
}
