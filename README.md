# n2k02AdbCoreLibrary

Shared Android localhost ADB connection, recovery and Jetpack Compose UI for N2K02 apps.

**Maven:** `dev.n2k02:adb-core:<pinned-version>` — published only after reviewed `main` merge.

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
Publishing follows n2k02theme and n2k02updater: Android library + Maven Publish + GitHub Packages, with publication from reviewed `main` only. PR CI runs library tests, lint and release assembly without publishing.

**Status:** Shared library extraction in progress. Consumer apps must not remove their working transports until compatibility tests pass.

## Shared API

- `LibAdbWire` – one libadb transport, serialized shell, independent command deadline, preserved host identity.
- `AdbCore` – validated UID-2000 state machine, TCP opt-in, saved Stop, service-owned watchdog, bounded reconnect.
- `LocalAdbDiscovery` – device-local NSD for pairing and connection ports.
- `SharedAdbPairingAccessibilityService` – user-enabled, read-only Android Settings pairing-code extraction.
- `AdbHomeSetupPage`, `AdbConnectionSettingsPage`, `AdbDiagnosticsPage`, `AdbPageScaffold` – consistent Material 3 pages.

See [MIGRATION.md](MIGRATION.md) for integration and rollout. This draft is **not yet used by the five apps**.

## Bounded shell framing

`LibAdbWire` continues to use the existing libadb-android transport for ADB packet framing, TLS, pairing, Android authorization and streams. Its text response boundary is a reusable Kotlin `ShellResponseReader`, not a second native ADB implementation. It reads UTF-8 through the platform `Reader`, scans bounded chunks without allocating a new String for each line, retains unread decoded characters, and only returns a complete exact sentinel-framed response. The old line-ending normalization, trailing whitespace and marker rules are preserved. Preamble and response frames are capped at 1 Mi and 8 Mi UTF-16 code units (normalized separators, markers included); an oversized/incomplete frame fails and the wire retires rather than treating partial output as success. This protects even the LocalAdb console whose UI-level display limit applies only after receiving the response.

A detached late stream open cannot publish a shell into a replacement connection. Explicit Stop interrupts the wire and blocks late privilege verification/recovery, Idle retires late connections, and cancelled health probes do not run recovery. The localhost restriction, existing authorization identity, TLS and fresh UID-2000 proof before every privileged command are unchanged.

The Kotlin path avoids adding a native AAR/ABI dependency to all consuming apps: same-input streaming host benchmarks compare the prior `BufferedReader.readLine` path against reusable chunk framing with identical UTF-8 input, CPU/wall time and JVM allocations. Native ADB packet/crypto rewriting is not indicated by this repository's actual source; measured host allocation/CPU gains are not phone battery or hardware measurements. Verify consumers on their existing exact experimental release/emulator workflows after a separately approved shared library publication and repin.
