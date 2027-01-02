# n2k02AdbCoreLibrary

Shared Android localhost ADB connection, recovery and Jetpack Compose UI for N2K02 apps.

**Maven:** `dev.n2k02:adb-core:<pinned-version>` — stable packages published only after reviewed `main` merge; immutable experimental packages are separately versioned and never stable releases.

## Design rules
- One library owns TLS pairing, localhost ADB transport, UID 2000 verification, recovery policy, state and UI.
- Never silently promote an unauthorized or unverified connection; never connect to non-loopback hosts.
- Keep each app's existing private key/certificate identity through an `AdbIdentitySource` adapter, avoiding unexpected re-pairing.
- The library does not acquire app permissions or run privileged app-specific actions without explicit app callbacks.
- App-specific actions (VRec capture daemon, LocalAdb Shizuku server, MCP logging, SDCleaner cache trim and SEQ DSP) stay in app modules.
- One status model and one set of Home setup, Connection settings and Diagnostics pages across apps.
- Persist manual Stop, and stop discovery, watchdogs and sockets when a feature is shut down.
- Fail closed on missing or mismatched `id -u`; do not report stale verification as healthy.
- A published version is immutable and pinned by each consuming app.

## Publication
Publishing follows n2k02theme and n2k02updater: Android library + Maven Publish + GitHub Packages, with stable publication from reviewed `main` only. Owner-requested experimental scanner builds publish `0.1.0-exp-<12-character exact head>` from the dedicated experimental branch only after the actual JNI host tests, all four Android ABI builds and minified emulator consumer succeed. PR CI performs identical validation without publishing.

**Status:** Shared library extraction in progress. Consumer apps must not remove their working transports until compatibility tests pass.

## Shared API

- `LibAdbWire` – one libadb transport, serialized shell, independent command deadline, preserved host identity.
- `AdbCore` – validated UID-2000 state machine, TCP opt-in, saved Stop, service-owned watchdog, bounded reconnect.
- `LocalAdbDiscovery` – device-local NSD for pairing and connection ports.
- `SharedAdbPairingAccessibilityService` – user-enabled, read-only Android Settings pairing-code extraction.
- `AdbHomeSetupPage`, `AdbConnectionSettingsPage`, `AdbDiagnosticsPage`, `AdbPageScaffold` – consistent Material 3 pages.

See [MIGRATION.md](MIGRATION.md) for integration and rollout. This draft is **not yet used by the five apps**.

## Bounded shell framing

`LibAdbWire` continues to use the existing libadb-android transport for ADB packet framing, TLS, pairing, Android authorization and streams. Its text response boundary is a reusable `ShellResponseReader`, not a second native ADB implementation. A small stateless Rust JNI helper locates CR/LF delimiters in chunks of at least 1024 UTF-16 code units. It uses only bounded JNI array-region operations and no native heap/state. Initialized scratch uses separate 2,048-, 4,096-, or 8,192-code-unit frames according to the requested prefix (8, 16, or 32 KiB for the two arrays, excluding other locals); smaller calls do not reserve the maximum arrays. Host JNI tests cover both sides of every boundary and untouched output tails. Performance and binary-size effects require measurement. Kotlin remains responsible for marker matching, whitespace, CRLF, output bounds and read-ahead; unavailable JNI or small chunks use the exact original Kotlin scanner. It reads UTF-8 through the platform `Reader`, scans bounded chunks without allocating a new String for each line, retains unread decoded characters, and only returns a complete exact sentinel-framed response. The old line-ending normalization, trailing whitespace and marker rules are preserved. Preamble and response frames are capped at 1 Mi and 8 Mi UTF-16 code units (normalized separators, markers included); an oversized/incomplete frame fails and the wire retires rather than treating partial output as success. This protects even the LocalAdb console whose UI-level display limit applies only after receiving the response.

A detached late stream open cannot publish a shell into a replacement connection. Explicit Stop interrupts the wire and blocks late privilege verification/recovery, Idle retires late connections, and cancelled health probes do not run recovery. The localhost restriction, existing authorization identity, TLS and fresh UID-2000 proof before every privileged command are unchanged.

The Rust experiment was explicitly requested even though initial same-input host benchmarks against the current Kotlin scanner had mixed outcomes: some large log workloads improved, others and small responses did not, with no consistent allocation saving. The first prototype added roughly 624 KiB compressed four-ABI native payload, before APK overhead. The focused no_std JNI implementation uses only jni-sys ABI bindings (see native/THIRD_PARTY.md) and reduced that to 18,112 raw bytes / 8,493 deflated bytes across all four locally linked Android libraries, with every LOAD segment aligned to 16 KiB. CI measures final package sizes. Two local host runs measured long-line scan CPU at 221–223 µs Kotlin versus 199 µs Rust; dense delimiters ranged 667–916 µs Kotlin versus 790–994 µs Rust. Small frames still use Kotlin; measured results are mixed, not an overall performance claim. Native failures do not change authorization, transport or frame semantics. Native ADB packet/crypto rewriting is out of scope. Host benchmark numbers are not phone battery or hardware measurements. Verify consumers on their existing exact experimental release/emulator workflows after the immutable experimental package is published and repinned.

### Build and verify
Install pinned Rust 1.85.1 and the four Android Rust targets, NDK 28.2.13676358 and Android SDK 37. Run `bash scripts/build-native.sh` from the repository root before release assembly. A release AAR requires all four Android ABI libraries (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`) with 16 KiB ELF alignment. Unit tests without the optional host JNI library can run the exact Kotlin fallback; CI supplies the actual host JNI directory so native tests cannot silently skip. The `native-smoke` Android app is a synthetic test-only minified consumer, never shipped as a product, and checks actual JNI use and fallback parity without opening any shell, network or private file.
