# Syncthing WASM

An Android app for [Syncthing](https://syncthing.net/), the continuous file synchronisation
program. It is not an official Syncthing project.

## What makes it different

Other Android wrappers ship Syncthing as a native Go binary per CPU architecture and run it as a
subprocess. This one compiles Syncthing's Go code to WebAssembly, then translates the WebAssembly
to JVM bytecode when the app is built. The result is dexed with the rest of the app: there is no
native code and no subprocess.

[puzzles-android](https://github.com/andrewaylett/puzzles-android) does the same with C code.

## Using it

Open the app and allow it to access your files. When Syncthing is ready its usual web GUI appears,
and is logged in for you.

Syncthing runs for as long as the app is open. Otherwise it synchronises from time to time, so works
best with another device that is always on:

| When | How often |
| --- | --- |
| Charging | Every hour |
| On battery, unless it is low | Every six hours |
| After you leave the app | Once |

It only does so on an unmetered network, and never while Battery Saver or Data Saver is on. You can
exempt the app from Data Saver in Android's settings. While the app is open none of this applies.

Android decides exactly when, and can make it wait for longer if you seldom use the app. A run can be
cut short after ten minutes, and the next one carries on.

The app shows how much there is left to do, once Syncthing has looked at your files and connected to
another device. If there is a lot then it can carry on for longer, with a notification to say so:

- If you leave the app while there is data left to send or receive, it carries on at once.
- If a scheduled run is taking too long, it carries on by itself if you have turned off battery
  optimisation for the app in Android's settings. Otherwise a notification asks you to tap it.

Android 15 and later allow this for six hours in a day, starting again whenever you open the app.

To use the web GUI from another app, such as a browser, first set a password of your own in its
settings. The app then asks you for it too.

## What is in it

- `:app` is the Android app: a schedule for running Syncthing, and a screen around its web GUI.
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
the oldest version of Android that the app supports, and on a recent one, but against the minified
build that people install:

```sh
./gradlew -PtestedBuildType=release :app:connectedReleaseAndroidTest
```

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

## Releases

`.github/workflows/release.yml` runs every night at 03:17 UTC. If anything that goes into the app has
changed on `main` since the last release, it builds a signed APK and publishes it as a
[GitHub release](https://github.com/aylett/syncthing-android/releases). For an extra release, run it
from the [Actions page](https://github.com/aylett/syncthing-android/actions/workflows/release.yml), or
with `gh workflow run release.yml`; it makes the same check first.

Releases are numbered by UTC date, `YYYY.MMDD.N`, where `N` counts that day's releases from 1. The
month has no leading zero, so 5 January 2027 is `2027.105.1`, which keeps it valid Semantic
Versioning. The same digits, with the zeros, make the `versionCode` (`YYYYMMDDNN`). Anything built by
hand has the version `development` and `versionCode` 1.

Each release carries a [Packslip](https://packslip.dev/) manifest, `packslip.sigstore.json`, signed by
the workflow itself, so there is no key to look after. It lets an installer such as
[Packslip Store](https://github.com/andrewaylett/packslip-store) find the APK, given only
`github.com/aylett/syncthing-android`, and check that it came from here. To check one by hand:

```sh
packslip verify packslip.sigstore.json --artifact syncthing-wasm.apk
```

### Setting up the signing key

The key lives in a GitHub environment called `release`, which only `main` may deploy to and only the
job that signs the APK uses, so the rest of the build cannot read it. Until the environment has both
of these secrets, the workflow warns and releases nothing:

| Secret | Value |
| --- | --- |
| `RELEASE_KEYSTORE_BASE64` | A PKCS#12 keystore holding one key, base64-encoded |
| `RELEASE_KEYSTORE_PASSWORD` | Its password |

To create the environment, before the workflow first runs (GitHub otherwise creates it itself, open
to every branch):

```sh
gh api -X PUT repos/aylett/syncthing-android/environments/release \
  -F 'deployment_branch_policy[protected_branches]=false' \
  -F 'deployment_branch_policy[custom_branch_policies]=true'
gh api -X POST repos/aylett/syncthing-android/environments/release/deployment-branch-policies \
  -f name=main
```

Then the key. `keytool` and the second `gh secret set` both ask for the password:

```sh
keytool -genkeypair -keystore ~/syncthing-wasm-release.p12 -storetype PKCS12 \
  -alias syncthing-wasm -keyalg RSA -keysize 4096 -validity 36500 -dname "CN=Syncthing WASM"
base64 < ~/syncthing-wasm-release.p12 |
  gh secret set --repo aylett/syncthing-android --env release RELEASE_KEYSTORE_BASE64
gh secret set --repo aylett/syncthing-android --env release RELEASE_KEYSTORE_PASSWORD
```

Back up the keystore and its password. Android only accepts an update signed with the same key as
the installed app. Without it, every user must uninstall to update, and that loses Syncthing's
settings and the device's identity. For the same reason, a release cannot be installed over a debug
build.

## Conventions

- Kotlin throughout, `ktlint_official` style, 2-space indent, 100-column lines, no wildcard imports.
- Java 17 bytecode.
- Jetpack Compose with Material 3.
- `minSdk` 30, `compileSdk` and `targetSdk` 37.
- Apache 2.0; licence headers are enforced by Spotless.

## Licence

This app's own code is licensed under the Apache License, Version 2.0 — see [LICENSE](LICENSE).
[NOTICE](NOTICE) lists the licences of what it is built from.
