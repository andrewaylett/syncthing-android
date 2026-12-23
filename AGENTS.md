# Syncthing WASM — Syncthing on Android without native code

This app is a **host** for Syncthing, not a reimplementation of it. Everything Syncthing does
(scanning, the protocol, conflict handling, the REST API) stays in the upstream Go code, compiled to
WebAssembly and translated to JVM bytecode at build time.

## Why this shape

- **The translation has to happen at build time.** Android cannot load JVM bytecode it did not dex,
  so a WASM runtime that compiles on the fly is unusable, and interpreting is far too slow.
- **There is no native code.** One set of bytecode covers every CPU architecture, with no NDK. It
  also avoids executing a binary as a subprocess, which Android has made steadily harder.
- **We do not change what Syncthing does.** If something behaves oddly, suspect the way we service
  a call from WASM before suspecting Syncthing.

`andrewaylett/puzzles-android` proved the approach with C. Its AGENTS.md is worth reading for the
traps it records.

## SQLite is a module of its own

Syncthing keeps its index in SQLite. The obvious way to get that is to compile one of the pure-Go
ports of SQLite along with everything else, and it does work. But those are machine translations of
C, and Go's WASM back end inflates them until the functions that matter most (`sqlite3VdbeExec`, the
parser, the planner) are far over the JVM's limit of 64KB of bytecode per method. Endive can split
most oversized functions, but not those, and it is left interpreting the database's inner loop.

So `:sqlite` compiles SQLite's C with Zig instead, and translates that. Nothing needs interpreting:
`TranslateWasmTask` fails the build if that ever changes.

**Every connection lives in the one WASM instance**, and `sqlite/native/vfs.c` depends on it. WASI
has no file locks and no shared memory, so locks are fields in a struct and the WAL index is
malloc'd. That is simple and fast, but it means nothing else may open the database, and that calls
must be serialised.

**Nothing in SQLite ever waits.** There is one thread, so sleeping until another connection lets go
of a lock would mean sleeping for ever. `SQLITE_BUSY` always comes straight back, and whoever called
has to let the other side run before it retries.

The C source comes from the `go-sqlite3` Go module, which carries SQLite's amalgamation. That looks
odd, but it gets us a pinned, checksummed download that Renovate knows how to update.

## Endive

[Endive](https://github.com/bytecodealliance/endive) is the Bytecode Alliance's continuation of
Chicory, which puzzles-android uses. The API is the same but for the package name. We use it for its
compiler, which can split a function that is too big for one JVM method.

## Decisions

- **`minSdk` is 30.** Syncthing needs ordinary paths to the user's files. From Android 11 that means
  one permission, "all files access"; before it there were two other storage models to support.
- **The launcher icon is not Syncthing's logo**, because this is not an official app.
- **Backup is off.** Syncthing's private key is the device's identity. Restoring it to a second
  device would put two devices with one identity on the network.

## Documentation

- **Explanation**: this file, and comments. It records why the code is shaped as it is.
- **Reference and how-to**: the README.

If you don't know why, ask rather than guess.
