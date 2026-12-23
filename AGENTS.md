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
