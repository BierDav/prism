# shared/: the code both apps share

A Kotlin Multiplatform library built with Gradle (`build.gradle.kts`) for
JVM, Android and macOS arm64. `:android` and `:macos` depend on it.
The [client update workflow](../docs/client-updates.md) uses Overdub for both apps.
The generated bindings live in `:shared:bindings` so their native cleanup
callbacks stay outside the update compiler.

| Path | What |
|---|---|
| `src/` | Both apps. Package `at.quickme.prism.shared` |
| `src@jvmAndAndroid/` | Android and the JVM tests: `actual`s, OkHttp |
| `src@apple/` | The Mac only: `actual`s, Ktor's Darwin engine (NSURLSession) |
| `test/`, `test@jvm/` | The checks, run on a JVM (`./gradlew :shared:jvmTest`) |
| `at.quickme.prism.rocky` (generated, not in `src/`) | The Rocky replica's bindings (`../rocky-prism-ffi`), below |

The libraries are the project's catalog (`../libs.versions.toml`, used as
`libs.<key>`): kotlinx-coroutines 1.11.0, kotlinx-serialization-json 1.13.0,
Ktor 3.6.1 client core, with OkHttp
(Android, JVM) and Darwin (Mac) as engines. Gradle resolves every
module's closure and keeps one version of each library.

## Adding code

Put a `.kt` file under the source set it belongs to; nothing lists files.
Code for both apps goes in `src/at/quickme/prism/shared/`. Where the
platforms differ, declare an `expect` in `src/` and put its `actual` in both
`src@jvmAndAndroid/` and `src@apple/`; a source set of one platform sees only
`src/` and its own files. The serialization plugin is on for all of them
(`@Serializable`).

The apps are Kotlin modules of their own, so what they need must be public.

What the apps take from here for Prism (docs/prism-api.md): `Api.kt` (its
objects, with what both apps derive from them: grouping, labels, T3 links),
`PrismClient.kt` (a suspend function per call, every failure a
`PrismError`; its `PrismTransport` is the device's replica, below, or the
apps' sample modes) and `Push.kt` (the relay stream, its messages and the
keys already handled). Android calls the client through
`android/.../PrismApi.kt`, which opens the replica from the phone's
settings, and runs the stream in `PrismPush.kt`; the Mac's is
`PrismStore` (`macos/src/macosMain/kotlin/store/`).

A new library: add it to `../libs.versions.toml` and `build.gradle.kts`'s
source set dependencies.

## The Rocky replica (rocky-prism-ffi)

The apps read and write their own replica of Prism's Rocky database
(docs/worker.md) through `rocky-prism`, the Rust crate the worker uses.
`PrismReplica.kt` is the apps' side, with `changes()` to redraw when the
replica changes (a local write or a sync).

`client(device)` is the whole Prism API on the replica: the `PrismClient`
the apps used over HTTP before, whose transport is rocky-prism-ffi's
`Replica.call` (reads from the replica's tables, actions as request rows the
leading worker runs; docs/prism-api.md). An enrolled device opens with
`openProvisioned(directory, provisioning, peers)`.

```kotlin
val replica = PrismReplica.openProvisioned(noBackupFilesDir.resolve("rocky").path, provisioning, peers)
val alerts = replica.client("david-pixel").alerts("open")
replica.changes(listOf("alerts")).collect { reload() }
```

How it is put together:

| Piece | What |
|---|---|
| `../rocky-prism-ffi/src/lib.rs` | The UniFFI surface (proc macros, UniFFI 0.29.4): `open_replica`, `Replica` (`call`, `list_spaces`, `changes`, `shutdown`), `Changes.next()`, `ReplicaError`. Every call is async, run on the library's own tokio runtime |
| `../uniffi-bindgen/` | gobley's bindgen (`gobley-uniffi-bindgen` 0.3.7) as a workspace binary: it reads the UniFFI metadata out of the built library and writes Kotlin Multiplatform sources and a C header |
| `../rocky-prism-ffi/uniffi.toml` | Its settings: package `at.quickme.prism.rocky`, JVM and native targets, JNA's cleaner |
| `../rocky-prism-ffi/default.nix` | `host` (the library and bindgen for this machine), `bindings` (the generated sources), `androidAbi` / `android` (the Android libraries) |
| `../buildSrc/src/main/kotlin/generateBindings.kt` | The Gradle bindings task runs cargo (the library for this machine and the bindgen) and the bindgen, and adds commonMain (the `expect`s) to `src/`, jvmMain (JNA) to `src@jvmAndAndroid/`, nativeMain (Kotlin/Native) to `src@apple/`, the library as a JVM resource and the header and static library as a cinterop definition |

Structured values cross the boundary as JSON in the HTTP API's shapes, so the replica and the server share `Api.kt`'s objects while both
exist. The bindings' own types stay in `at.quickme.prism.rocky`; app code
uses `PrismReplica`.

Per platform:

- **JVM tests**: JNA loads the host's `librocky_prism_ffi` from the
  resources the uniffi plugin adds; `ReplicaTest.kt` opens a replica in a
  temporary directory, sets the default model through the replica's API,
  reads it back, watches a change, gets a refusal, reopens.
- **Android**: the app gets the JNA bindings (`src@jvmAndAndroid/`) through
  shared/. The APK carries `lib/<abi>/librocky_prism_ffi.so` for arm64-v8a (`../buildSrc/src/main/kotlin/buildNatives.kt`: cross-compiled with the
  NDK's clang, size-optimized with LTO, 16 KB pages) and JNA's
  `libjnidispatch.so` from its AAR (`net.java.dev.jna:jna:5.19.1@aar`); R8
  keeps JNA and `at.quickme.prism.rocky` (`android/proguard-rules.pro`).
- **Mac**: `cinterop` turns the generated header into a klib (package
  `rocky_prism_ffi.cinterop`) that carries the host's
  `librocky_prism_ffi.a`. `prism self-test` opens a replica.

Gradle connects gobley's generated code to each source set and cinterop.

The Gradle tasks run cargo on PATH (rustup's, or ~/.cargo/bin), and
`:android:natives` adds the Android targets' standard libraries with `rustup
target add` when they are missing. The NDK comes from the Android SDK Gradle uses (`ANDROID_HOME`, else the platform's default location;
sdkmanager installs NDK 29.0.14206865 when it is missing). Rocky's SQLite is
the bundled one (`LIBSQLITE3_SYS_USE_PKG_CONFIG=0`), its bindings from
bindgen.

A new rocky-prism call: add it to `Replica` in `rocky-prism-ffi/src/lib.rs`
(async, run through `on_runtime`), then wrap it in `PrismReplica.kt`; the
bindings regenerate in the build. To read the generated Kotlin:
`shared/bindings/build/generated/rocky/` after a build, or
`nix build .#rocky-prism-bindings`. Opening from fleet's provisioning bundle
goes next to `open_replica` once rocky-prism has it.

## Building

```sh
./gradlew :shared:jvmTest  # src/, src@jvmAndAndroid/ and the tests on a JVM, with the replica
./gradlew :shared:assemble                # every platform (macosArm64 on a Mac), cargo included
./gradlew :apk:assembleDebug               # the app, which depends on shared/
nix build .#rocky-prism-bindings        # the generated Kotlin and C header
BUILD_ONLY=1 bash macos/install.sh /tmp/prism   # the Mac app
```
