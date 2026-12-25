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

**ASM is held below 9.11**, though Endive asks for later. Endive writes a method first and splits it
once it proves too big, and ASM 9.11 throws an `ArrayIndexOutOfBoundsException` from `readLabel` on
the way.

## How Syncthing is built

`SyncthingWasmTask` fetches one commit of Syncthing, applies `engine/go/patches`, copies
`engine/go/files` over the top, and builds `cmd/syncthing-wasm`. It has to be built inside its own
source tree, because its `go.mod` has `replace` directives and they only apply to the main module.

- **Patches only change build tags.** They stop files meant for Unix from being used for WASI. New
  behaviour goes in new files, which do not conflict when upstream changes.
- **We have our own `main`.** Upstream's is a command line with a monitor process that restarts a
  child, and WASI has no processes. The host restarts Syncthing instead, when it exits with status 3.
- **The database driver is `internal/hostsqlite`**, a `database/sql` driver whose calls are imports
  serviced by `SqliteHost` using `:sqlite`. It retries when the database is busy by sleeping, which
  lets the goroutine holding the lock run.
- **protovalidate stays**, though it and the CEL interpreter below it are a tenth of the code. It
  checks messages from other devices, so it is not ours to drop.
- **A few functions are interpreted**, and `engine/build.gradle.kts` lists them. Each is a long run of
  straight-line initialisation, called once. Anything else that needs interpreting fails the build.
- **The GUI always gets a password.** On Android, every other app can connect to a port on the
  loopback address, so "only listening locally" protects nothing.

## The network

WASI has no way to open a socket, so Go's `net` package has an in-process fake there. It is
convincing: Syncthing starts, and reports that it is listening.

`engine/go/goroot` changes Go's standard library so that WASI counts as Unix as far as `net` goes,
with the system calls below it imported from the host. It is applied with `go build -overlay`, so
the installed Go is untouched. Changing the bottom layer means that everything above it is the usual
code, and that no library has to know.

- **There is one thread, so nothing may block it** except `poll_oneoff`, which Go calls when it has
  nothing else to do. Every socket is non-blocking, and `Network.poll` waits on all of them at once
  with a `Selector`.
- **Looking up a name is a file descriptor.** Java can only do that by blocking, so it happens on
  another thread, and the descriptor becomes readable when it is done. Go's own resolver is no use,
  because Android does not say where the DNS servers are.
- **Go is told that there is always IPv6.** Where there is not, `DatagramSocket` falls back.
- **An IPv4 socket needs an IPv4 "any address".** Android's is always IPv6's, which it then refuses.
  A desktop's is not, so only the emulator tests can be trusted to notice.
- **Sockets for only IPv6 are pretend.** Java has no way to ask for one, so ours hold the port for
  IPv4 as well. Local discovery wants one of each on the same port, hence `Network.allowSharing`.
- **What is missing:** control messages, setting the timing of TCP keep-alives, sharing a port
  between sockets, and joining multicast groups. So local discovery is over IPv4 only, where it uses
  broadcasts.

Syncthing does not always report failures. A scan that cannot write to the database looks like one
that found nothing. If something quietly does not happen, look at what the host returned.

## Cryptography

Go's SHA-256 and AES are assembly on most platforms, and its portable versions are very slow by the
time that they are bytecode. They held everything up: hashing a file ran at 22MB/s on a desktop JVM,
and sending one at 2MB/s. So `engine/go/goroot` has them done by the host instead, in `CryptoHost`,
which leaves it to the platform.

- **A hash is either ours or the host's from the start**, going by the size of the first write. Java
  hides the state of an unfinished hash, so it cannot change sides. For the same reason, one that the
  host has cannot be marshalled, though it can be cloned, which is what TLS does.
- **We tell TLS that there is hardware for AES.** Otherwise it chooses ChaCha20, for which Go would
  still be on its own.
- **Two of our own nodes agree even if both are wrong**, so the tests compare with Java. When
  changing this, run Go's own tests for `crypto/sha256`, `crypto/cipher` and `crypto/tls` too. They
  need building for WASI with the overlay, and giving the host's functions.

## Running on Android

Syncthing expects to run all the time. Here it does not, as that would need a permanent notification
and keep the processor awake. `SyncWorker` runs it from time to time instead, which suits a device
that synchronises with one that is always on. `SyncthingRunner` starts and stops it for whoever
wants it, and is in `:engine` so that it can be tested without Android.

- **Syncthing does not say when it has finished**, so `Synchroniser` works it out: everything is the
  same here and on every connected device, and has stayed that way for a while.
- **Being interrupted is normal.** Android stops a job after ten minutes, and on battery allows as
  little as that in a whole day. Syncthing keeps what it has, so the next run carries on.
- **`SyncService` is for when a job is not enough**, and only lasts until the devices agree. We start
  it rather than have WorkManager do so, because on Android 16 a job counts against the app's quota
  even with a foreground service. Android only lets it start from the background if the user has
  turned off battery optimisation, so there is a notification to ask them instead.
- **It is all in one process.** The API key only lives as long as one run of Syncthing, and need not
  be stored.
- **Folders are not watched for changes.** Syncthing scans every folder when it starts, and here it
  starts often and does not run for long, so a watcher would cost more than it found. Upstream's
  cannot work in WASI, and a full scan follows each failure, so our `main` keeps the setting off.
- **Android 17 has a permission for the local network.** Without it Syncthing only reaches devices
  through the Internet, and what it logs is timeouts.
- **Battery Saver and Data Saver are checked by us** (`Savers`), as WorkManager has no constraint
  for either.
- **The interface is Syncthing's own web GUI**, in a `WebView`. It is complete, and it stays in step
  with Syncthing. The app logs in with a password that it chose, and hands over the cookie. If the
  user changes the password then that fails, and the page asks for the new one.
- **Go's memory is on the Java heap**, in pages of 64KB that are never given back. Hence `largeHeap`
  and `GOMEMLIMIT`.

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
