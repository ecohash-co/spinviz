# sendspin-core-kotlin

Shared Sendspin **correctness modules** for SpinViz's Android TV client and its
companion Kotlin clients. Extracted from the SpinViz Android TV client (Wave 4
of the cross-platform unification) so the time-sync, protocol, playout and
state-machine logic has one canonical implementation and one test suite.

**Pure JVM only.** No `android.*` imports, ever. Logging goes through
`co.ecohash.sendspin.CoreLog` (consumers install a sink). This keeps the module
testable on the host JVM and compilable by any Kotlin client toolchain.

> **Vendored into the public SpinViz repository.** This directory is included
> here as plain source (no `.git`, no submodule) at the exact commit the
> shipped Android TV app was built from, because its original repository was
> private. No separate license file shipped with the module; it is published
> here as part of SpinViz under the repository's **Apache-2.0** license (see
> `../../../LICENSE`).

## Modules

| Package | Contents |
|---|---|
| `co.ecohash.sendspin.sync` | `TimeSyncManager` (2-D Kalman clock filter: drift clamp ±500 µs/s, clean-RTT re-seed escape), `TimeSample` |
| `co.ecohash.sendspin.protocol` | `CommandGating`, `TransportAntiWedge`, `HelloSupport` + support objects, `PlaybackFlags`, `ServerCommandParse`, `ShuffleRepeat`, `DualWire` |
| `co.ecohash.sendspin.playout` | `SyncScheduler` (synchronized-playout model: maintained-depth WRITE window decoupled from the rebuffer floor, prime-alignment hold, playout-delta / `sync_err_us` sign conventions), `SyncAction`, `SampleAdjust`, `SyncCorrector`, `SyncErrorFilter` |
| `co.ecohash.sendspin.state` | `ClientSyncState` (`synchronized` / `buffering` / `error` vocabulary), `UnderrunStateMachine`, `StaticDelay`, `OutputLatency` |
| `co.ecohash.sendspin.noise` | `NoiseKKpsk2` handshake + transport, `X25519Identity`, `NoiseHandshakeJson`, `Base64Url` (BouncyCastle-backed) |
| `co.ecohash.sendspin.transport` | `MessageTransport` seam |

## Consumption

SpinViz includes this directory as a source Gradle module (`android-tv/settings.gradle.kts`):

```kotlin
include(":sendspin-core-kotlin")
project(":sendspin-core-kotlin").projectDir = file("sendspin-core-kotlin")
```

```kotlin
implementation(project(":sendspin-core-kotlin"))
```

Plugin versions are deliberately unversioned in `build.gradle.kts` — they
resolve from the consumer's `pluginManagement`.

## Tests

Run from `android-tv/` via `./test.sh` (or `./gradlew :sendspin-core-kotlin:test`):
`TimeSyncManagerTest`, `SyncSchedulerTest`, `SyncV6Test`, `NoiseKKpsk2Test`,
`NoiseVectorConformanceTest`, protocol/state suites, plus `docs/SYNC-V6-SPEC.md`.
