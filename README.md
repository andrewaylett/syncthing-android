# Syncthing WASM

An Android app for [Syncthing](https://syncthing.net/), the continuous file synchronisation
program. It is not an official Syncthing project.

## What makes it different

Other Android wrappers ship Syncthing as a native Go binary per CPU architecture and run it as a
subprocess. This one compiles Syncthing's Go code to WebAssembly, then translates the WebAssembly
to JVM bytecode when the app is built. The result is dexed with the rest of the app: there is no
native code and no subprocess.

[puzzles-android](https://github.com/andrewaylett/puzzles-android) does the same with C code.

The app is under construction, and does not yet include Syncthing. [AGENTS.md](AGENTS.md)
explains the design.

## Building

Requirements:

- Java 25 (Temurin), managed via [mise](https://mise.jdx.dev/) — see `mise.toml`.
- An Android SDK with platform 37 installed.

```sh
./gradlew :app:assembleDebug
```

`./gradlew build` runs the full check, including formatting, lint and tests.
`./gradlew spotlessApply` fixes the formatting.

## Conventions

- Kotlin throughout, `ktlint_official` style, 2-space indent, 100-column lines, no wildcard imports.
- Java 17 bytecode.
- Jetpack Compose with Material 3.
- `minSdk` 30, `compileSdk` and `targetSdk` 37.
- Apache 2.0; licence headers are enforced by Spotless.

## Licence

This app's own code is licensed under the Apache License, Version 2.0 — see [LICENSE](LICENSE).
