# Syncthing WASM

An Android app for [Syncthing](https://syncthing.net/), the continuous file synchronisation
program. It is not an official Syncthing project.

## What makes it different

Other Android wrappers ship Syncthing as a native Go binary per CPU architecture and run it as a
subprocess. This one compiles Syncthing's Go code to WebAssembly, then translates the WebAssembly
to JVM bytecode when the app is built. The result is dexed with the rest of the app: there is no
native code and no subprocess.

[puzzles-android](https://github.com/andrewaylett/puzzles-android) does the same with C code.

The app is under construction. It synchronises on a schedule, but there is nothing yet to set it up
with. The modules below the app are:

- `:engine` builds Syncthing and runs it on a JVM, where it can synchronise with other devices.
- `:sqlite` is a Kotlin library around SQLite, built in the same way from C. Syncthing uses it for
  its database.

[AGENTS.md](AGENTS.md) explains the design.

## Building

Requirements:

- [mise](https://mise.jdx.dev/), which installs the right Java, Go and Zig — see `mise.toml`. Zig is
  used as a C compiler. Gradle runs `go` and `zig` from the `PATH`.
- An Android SDK with platform 37 installed.

```sh
./gradlew :app:assembleDebug
```

`./gradlew build` runs the full check, including formatting, lint and tests.
`./gradlew spotlessApply` fixes the formatting. `./gradlew :sqlite:test` needs no Android SDK or
device, and nor does `./gradlew :engine:test`, as both are plain JVM code.

`./gradlew :app:connectedDebugAndroidTest` runs Syncthing on a device or emulator. CI does that on
the oldest version of Android that the app supports, and on a recent one.

Building `:engine` fetches Syncthing's source from GitHub, and takes a few minutes and several
gigabytes of memory. The result is cached.

### Changing how Syncthing is built

`engine/go` holds everything that differs from upstream:

| Path | Contents |
| --- | --- |
| `upstream.properties` | The version and commit to build |
| `patches/` | Changes to existing files, applied in order |
| `files/` | New files, copied over the source tree |
| `goroot/patches/`, `goroot/files/` | The same, but for Go's standard library |

The patched source is in `engine/build/syncthing/source`. If a patch no longer applies to a new
version, change the code there and write the patch out again with `git diff`. Go's files are in
`engine/build/syncthing/go`, and their patch may need the same after an update to Go.

## Conventions

- Kotlin throughout, `ktlint_official` style, 2-space indent, 100-column lines, no wildcard imports.
- Java 17 bytecode.
- Jetpack Compose with Material 3.
- `minSdk` 30, `compileSdk` and `targetSdk` 37.
- Apache 2.0; licence headers are enforced by Spotless.

## Licence

This app's own code is licensed under the Apache License, Version 2.0 — see [LICENSE](LICENSE).
[NOTICE](NOTICE) lists the licences of what it is built from.
