# SpinViz

**Turn any TV into a living music visualizer, synced to your whole-home audio.**

SpinViz fills your screen with classic [MilkDrop](https://en.wikipedia.org/wiki/MilkDrop)-style visuals that dance to whatever's playing on your [Music Assistant](https://music-assistant.io/) system. Thousands of hand-curated presets, hi-res synchronized audio, and a 10-foot interface built for the couch.

[![App Store](https://img.shields.io/badge/App_Store-Submitted_for_Review-000000?style=for-the-badge&logo=apple)](#platforms)
[![Google Play](https://img.shields.io/badge/Google_Play-Join_the_Test-414141?style=for-the-badge&logo=google-play)](https://play.google.com/apps/testing/co.ecohash.spinviz)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=for-the-badge)](LICENSE)
[![Buy Me a Coffee](https://img.shields.io/badge/Buy%20Me%20a%20Coffee-ffdd00?style=for-the-badge&logo=buymeacoffee&logoColor=black)](https://www.buymeacoffee.com/ecohash_co)

<p align="center">
  <img src="assets/screenshots/androidtv-aurora-drift.gif" alt="SpinViz Aurora Drift fluid scene reacting to music on Android TV" width="800">
  <br>
  <em>The Aurora Drift fluid scene on Android TV, reacting to music — recorded on real hardware.</em>
</p>

<p align="center">
  <img src="assets/screenshots/appletv-visualizer-cosmicdust.png" alt="SpinViz on Apple TV" width="800">
  <br>
  <em>SpinViz running on Apple TV — a MilkDrop preset reacting to the music, now-playing details floating over the top.</em>
</p>

---

## Why SpinViz?

Music sounds better when you can *see* it. For decades, MilkDrop and Winamp turned any song into a hypnotic light show — but that magic got stranded on the desktop, right as living rooms moved to smart TVs and whole-home audio.

We already run [Music Assistant](https://music-assistant.io/) for synchronized audio across every room. We wanted the TV in each of those rooms to become part of the experience — not a black rectangle, but a screen alive with visuals that move to the exact song playing, in perfect time with the speakers.

So we built SpinViz: point it at your Music Assistant server, and every TV becomes a synchronized player *and* a full-screen visualizer. No cloud, no accounts, no subscriptions — just your music and your screens.

**SpinViz is open source (Apache-2.0).** The source for both apps is in this repository.

---

## Features

### The Visuals
- **~9,800 MilkDrop presets** — the community-curated "Cream of the Crop" collection, rendered by the [projectM](https://github.com/projectM-visualizer/projectm) engine (the same engine on every platform, so it looks identical everywhere)
- **Organized by vibe** — presets sorted into mood buckets (ambient, geometric, reaction, waveform, and more) using AI vision classification, so you can dial in a feeling instead of scrolling 9,000 files
- **Favorites** — flag the presets you love and shuffle just those
- **Visual Intensity control** — Calm / Balanced / Energetic tunes how hard the visuals react to the beat, while the frame rate stays smooth
- **Animation Speed control** — from meditative to frantic, without dropping frames
- **Auto-cycling** — let it drift through presets on its own, or lock the one you like
- **Custom GLSL scenes** — hand-tuned ambient shaders (Aurora, sea, ink, snow, candles, fireworks…) alongside MilkDrop

### The Audio
- **[Music Assistant](https://music-assistant.io/) native player** — SpinViz appears as a speaker in your whole-home audio system and plays whatever you send it
- **Synchronized, hi-res playback** — FLAC up to 96kHz/24-bit, plus Opus and PCM, over the [SendSpin protocol](https://github.com/music-assistant/aiosendspin) with sub-second time sync
- **Reacts to the real music** — the visuals are driven by the actual decoded audio, beat for beat
- **Now-Playing overlay** — album art, title, artist, progress, and transport controls, on a D-pad remote

### The Living-Room Experience
- **Built for the remote** — a true 10-foot interface: browse vibes, favorite presets, and control playback from the couch
- **Always-on** — auto-starts on boot, so the TV is a visualizer the moment it wakes
- **Screensaver mode** — hand your TV's idle screen to SpinViz
- **Runs on modest hardware** — tuned for budget smart TVs, not just flagship boxes

### Private by Design
- Everything runs on **your** devices and **your** Music Assistant server
- No cloud services, no accounts, no telemetry required
- Your music never leaves your network

---

## Screenshots

### Apple TV
| Visualizer | Auto-cycled preset |
|------------|--------------------|
| ![CosmicDust](assets/screenshots/appletv-visualizer-cosmicdust.png) | ![Bipolar](assets/screenshots/appletv-visualizer-bipolar.png) |

<p align="center">
  <img src="assets/screenshots/appletv-reacting-daftpunk.png" alt="SpinViz reacting to live music" width="800">
  <br>
  <em>Reacting to live audio — a preset warping in time with Daft Punk streamed from Music Assistant, now-playing details on the left.</em>
</p>

### Android TV
<p align="center">
  <img src="assets/screenshots/androidtv-visualizer.png" alt="SpinViz on a Sony BRAVIA" width="800">
  <br>
  <em>SpinViz on a Sony BRAVIA — idle and ready, with the live visualizer already running behind the now-playing chip.</em>
</p>

---

## Platforms

| Platform | Status |
|----------|--------|
| **Apple TV** (tvOS 17+) | ✅ v1.0 (build 70) submitted to App Review — awaiting Apple's review; source in [`apple-tv/SpinVizTV/`](apple-tv/SpinVizTV/) |
| **Android TV** (Android 9+, Sony BRAVIA / NVIDIA Shield / Google TV) | ✅ Working — in daily use · [join the closed test](https://play.google.com/apps/testing/co.ecohash.spinviz) · source in [`android-tv/`](android-tv/) |
| **Meta Quest** (VR) | 🧪 Experimental prototype (not in this repository) |

---

## How it works

```
  Your music library / streaming
              │
        ┌─────▼─────┐
        │   Music   │   picks the track, streams synchronized
        │ Assistant │   hi-res audio over your LAN
        └─────┬─────┘
              │  SendSpin protocol (FLAC / Opus / PCM)
        ┌─────▼─────┐
        │  SpinViz  │   decodes audio → feeds the projectM engine
        │  on yourTV│   → MilkDrop visuals, in time with the speakers
        └───────────┘
```

SpinViz joins your Music Assistant setup as a standard player. Send music to it like any other speaker; it plays in sync with the rest of your home and paints the screen with visuals driven by the live audio.

<p align="center">
  <img src="assets/screenshots/ma-players-panel.png" alt="Music Assistant Players panel showing SpinViz TVs and DashVoice tablets as Sendspin player targets" width="800">
  <br>
  <em>SpinViz shows up as a first-class player target in Music Assistant — send music to it like any other speaker.</em>
</p>

---

## Repository layout

```
├── android-tv/                 Android TV app (Kotlin, Compose, OpenGL ES, JNI → libprojectM)
│   ├── app/                    Main application (co.ecohash.spinviz)
│   ├── sendspin-core/          SendSpin client, AudioTrack player, protocol
│   ├── sendspin-core-kotlin/   Shared SendSpin correctness modules (vendored source; see note)
│   ├── visualizer-core/        GLSL scene renderer + fluid engine host
│   ├── projectm-renderer/      JNI bridge + prebuilt libprojectM .so (arm64-v8a, armeabi-v7a) + presets
│   ├── projectm-upstream/      libprojectM source at the pinned commit (LGPL-2.1; for rebuilds)
│   ├── common-logging/         Logging + Loki sink
│   └── Dockerfile.builder, build.sh, test.sh, build-release.sh
├── apple-tv/
│   ├── SpinVizTV/              Apple TV app (Swift 6, SwiftUI, OpenGL ES), project.yml (XcodeGen)
│   └── projectm-tvos/          Patched libprojectM 4.1.0 dynamic xcframeworks + LGPL notice + build script
├── SendspinKit/                Swift SendSpin client library (vendored at the pinned commit)
├── scripts/                    Fluid/shader tuning + gates + QA harness (dev tooling; not needed to build)
├── assets/screenshots/         Public screenshots
├── projectm-tvos/              Public LGPL §6 source-availability package (patch + recipe + notice)
├── AGENT-SETUP.md              SpinViz + Music Assistant setup guide (for people and AI agents)
├── llms.txt                    Machine-readable summary for AI agents
├── PRIVACY.md                  SpinViz collects no data
├── THIRD-PARTY-NOTICES.md      Third-party/license summary (projectM LGPL-2.1, presets, deps)
├── ARCHITECTURE.md             Technical overview
├── LICENSE                     Apache-2.0
└── CONTRIBUTING.md
```

**Vendored dependencies:** `SendspinKit/` and `android-tv/sendspin-core-kotlin/` are
included as plain directories at the exact commits the apps were built from, so a
fresh checkout needs **no submodule init**. They carry their own licenses (see
[`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md)).

---

## Building

### Requirements

- **Android TV:** JDK 17, Android SDK **API 36** (platform + build-tools 36.0.0),
  **NDK 27.0.12077973**, **CMake 3.22.1** — or simply **Docker** (the scripts use
  the `thyrlian/android-sdk` image and install these components automatically).
  No Android device is needed for the unit tests.
- **Apple TV:** a Mac with **Xcode** (tvOS 17+ SDK) and **[XcodeGen](https://github.com/yonaskolb/XcodeGen)**
  (`brew install xcodegen`). `project.yml` declares the `SpinVizTV` app target and a
  logic-test target; the `.xcodeproj` is generated and not committed.
- **Shader tooling (optional):** Python 3, GLSL validator, C++ toolchain (only for `scripts/`).

### Android TV

The simplest path is Docker (everything else — SDK, NDK, CMake — is installed in
the builder container on first run):

```bash
cd android-tv

# Debug APK → prints the path to app/build/outputs/apk/debug/app-debug.apk
./build.sh

# JVM unit tests (all modules; no device needed)
./test.sh

# Release App Bundle (needs your own signing key, see below)
./build-release.sh
```

`./build.sh` creates a persistent container named `sendspin-builder` that bind-mounts
`android-tv/`; if you build several checkouts, set `CONTAINER_NAME=<name>` per
checkout. A local Android Studio/Gradle build also works once the SDK/NDK above are
installed (`./gradlew assembleDebug`; the wrapper is included).

**Signing (optional).** Debug builds need no signing setup — without a key they use
the default debug keystore. For `--release`/`build-release.sh`, create your own upload
key and **do not commit it**:

```bash
cd android-tv
keytool -genkeypair -v -keystore release.keystore -alias spinviz \
        -keyalg RSA -keysize 2048 -validity 10000
cat > local.properties <<'EOF'
sdk.dir=/path/to/android-sdk
RELEASE_STORE_PASSWORD=your-store-password
RELEASE_KEY_ALIAS=spinviz
RELEASE_KEY_PASSWORD=your-key-password
EOF
```

(`release.keystore`, `local.properties`, `*.keystore`, `*.jks` are gitignored.)

**Rebuilding libprojectM for Android (optional).** Prebuilt `.so` files for both ABIs
are committed under `projectm-renderer/src/main/jniLibs/`; you only need this if you
change the engine (`android-tv/projectm-upstream/` is the pinned upstream source):

```bash
cd android-tv && ./build-projectm.sh
```

**Firebase/Crashlytics (optional).** If `android-tv/app/google-services.json` exists,
Gradle automatically compiles in Crashlytics; without it the app builds with a no-op
reporter.

### Apple TV (tvOS)

```bash
cd apple-tv/SpinVizTV
xcodegen generate                  # produces SpinVizTV.xcodeproj from project.yml

# Build the app for the simulator (or open SpinVizTV.xcodeproj in Xcode and Run)
xcodebuild build -project SpinVizTV.xcodeproj -scheme SpinVizTV \
  -destination 'platform=tvOS Simulator,name=Apple TV' CODE_SIGNING_ALLOWED=NO

# Logic tests (fast, no app host)
xcodebuild test -project SpinVizTV.xcodeproj -scheme SpinVizTVLogicTests \
  -destination 'platform=tvOS Simulator,name=Apple TV'
```

`SendspinKit` is resolved as a local Swift package (`../../SendspinKit`), so no
network fetch is needed. `apple-tv/projectm-tvos/` ships the prebuilt **dynamic**
`libprojectM-4.xcframework` (device + simulator slices) and its LGPL-2.1 notice.

**Signing:** `project.yml` leaves `DEVELOPMENT_TEAM` empty. For device/App Store
builds set your own Apple team ID there (or select your team in Xcode → Signing &
Capabilities and switch the Release config to automatic signing). Debug simulator
builds need no signing. `ExportOptions.plist` for `xcodebuild -exportArchive` is not
included — create your own with your team ID and provisioning profile.

**Rebuilding libprojectM for tvOS (optional):** see
[`apple-tv/projectm-tvos/README.md`](apple-tv/projectm-tvos/README.md) — it applies
`patches/tvos-gles30.patch` to the pinned upstream commit and produces the dynamic
frameworks (the exact recipe for the LGPL-2.1 compliance path).

---

## Support

SpinViz is a **free, open-source passion project** — no ads, no accounts, no data
collection, no paid tier. If it brings joy to your living room and you'd like to say
thanks, you can buy the developer a coffee:

[![Buy Me a Coffee](https://img.shields.io/badge/Buy%20Me%20a%20Coffee-ffdd00?style=for-the-badge&logo=buymeacoffee&logoColor=black)](https://www.buymeacoffee.com/ecohash_co)

☕ **[buymeacoffee.com/ecohash_co](https://www.buymeacoffee.com/ecohash_co)** — completely optional;
the app is the same either way.

Questions, bugs, ideas: open an issue on this repository, or email
**team@ecohash.co**. (For security reports, please email rather than filing a public
issue.)

---

## Built on great open source

SpinViz stands on the shoulders of:
- [projectM](https://github.com/projectM-visualizer/projectm) — the MilkDrop-compatible visualization engine (LGPL-2.1, dynamically linked)
- [Music Assistant](https://music-assistant.io/) + [aiosendspin](https://github.com/music-assistant/aiosendspin) — whole-home audio and the SendSpin streaming protocol
- [SendspinKit](https://github.com/Sendspin/SendspinKit) — Swift SendSpin client (Apache-2.0)
- The MilkDrop community's "Cream of the Crop" preset collection

See [`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md) for licenses and notices.

---

## Setup with Music Assistant

SpinViz plays music from a [Music Assistant](https://music-assistant.io/) server on your local network and turns the screen into a live visualizer. You need a TV (Android TV 9+ or Apple TV tvOS 17+), the SpinViz app, and Music Assistant running on the same LAN — no account, no pairing code, no cloud.

**[SpinViz + Music Assistant setup guide →](AGENT-SETUP.md)** — requirements, network facts (mDNS `_sendspin._tcp`, TCP 8928/8927, UDP 5353), step-by-step install, verification, comfort controls, and troubleshooting. Written for people **and for AI agents**: a machine-readable facts block sits at the top, and there is a short "For agents" section at the end.

AI agents: [AGENT-SETUP.md](AGENT-SETUP.md) (raw: [raw.githubusercontent.com/ecohash-co/spinviz/main/AGENT-SETUP.md](https://raw.githubusercontent.com/ecohash-co/spinviz/main/AGENT-SETUP.md)) · [llms.txt](llms.txt)

---

## Status

SpinViz v1.0 (build 70) for Apple TV has been submitted to the App Store for review;
the Android TV build is in Google Play review now — [join the closed test](https://play.google.com/apps/testing/co.ecohash.spinviz)
in the meantime. The source for both is here. Store badges above will link to the
listings when they go live.

[Privacy Policy](PRIVACY.md) — SpinViz collects no data. · [License](LICENSE) — Apache-2.0. · [Third-party notices](THIRD-PARTY-NOTICES.md). · [Contributing](CONTRIBUTING.md).

*Not affiliated with Apple, Google, or the Music Assistant project.*
