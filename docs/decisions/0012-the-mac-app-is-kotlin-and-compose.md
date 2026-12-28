# ADR 0012: The Mac app is Kotlin and Compose

- **Status:** accepted
- **Date:** 2026-12-28

## Context

Prism for macOS was a SwiftUI app of 30 files that linked `shared/` as a framework. Overdub can change only Kotlin, so a fix to the Mac's UI had to wait for a native build. The framework also needed a second build of `shared/` in Nix, with its own toolchain and list of libraries.

The owner asked (2026-12) to move as much native UI and code to Kotlin as possible, "for example prism on macos should use compose instead of swift UI". This replaces the earlier decision to keep SwiftUI and to share logic only.

## Decision

- **One Kotlin/Native executable** with Compose Multiplatform. It calls Apple's frameworks (AppKit, CoreBluetooth, CoreWLAN, AVFAudio, MultitouchSupport) from Kotlin.
- **AppKit keeps the windows.** Compose draws into an ordinary view (`compose/ComposeHost.kt`), because Compose's own window for the Mac has no input methods, transparency or sizes that follow the content.
- **Swift only where Kotlin can't call the system:** AES-GCM for calls (`src/nativeInterop/AesGcm.swift`), which has no C API.
- **CI builds the app and Nix doesn't.** `lib.macosApp` has the executable that CI pinned in `host-programs.json`. In a checkout `macos/install.sh` builds it with Gradle.

## Consequences

- An Overdub update can change the Mac's UI and logic, without a new app.
- `lib.macosApp` can't be built from sources that CI hasn't built. `fleet-prism` waits for CI already (`lib.hostProgramsReady`).
- `ComposeHost.kt` uses internal APIs of Compose, so a new version of Compose may need changes there.
