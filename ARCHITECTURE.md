# SendSpin TV — Architecture

**Last Updated:** 2026-02-07

## Overview

Two native TV apps (Android TV + Apple TV) that are SendSpin protocol clients for Music Assistant. Each app combines synchronized multi-room audio playback with a real-time music visualization engine.

```
┌──────────────────────────────────────────────────┐
│                  Music Assistant                  │
│            (SendSpin Server on homelab)           │
│                                                   │
│  mDNS: _sendspin-server._tcp.local. port 8927    │
└──────────────┬──────────────────┬────────────────┘
               │ WebSocket        │ WebSocket
               │                  │
    ┌──────────▼──────┐  ┌───────▼──────────┐
    │   Android TV    │  │    Apple TV       │
    │                 │  │                   │
    │  Kotlin         │  │  Swift            │
    │  OpenGL ES      │  │  Metal            │
    │  libprojectM    │  │  Custom shaders   │
    │  SendSpin client│  │  SendSpin client  │
    └─────────────────┘  └───────────────────┘
```

## SendSpin Protocol Integration

### Client Capabilities

The app registers as a SendSpin client with these roles:

```json
{
  "type": "client/hello",
  "client": {
    "name": "SendSpin TV",
    "device": "Living Room TV",
    "roles": {
      "player@v1": {
        "codecs": ["opus", "flac", "pcm"],
        "sampleRates": [44100, 48000],
        "bitDepths": [16, 24],
        "channels": 2,
        "bufferMs": 500
      },
      "controller@v1": {},
      "metadata@v1": {},
      "artwork@v1": {
        "channels": [
          { "source": "album", "formats": ["jpeg", "png"], "maxWidth": 1920, "maxHeight": 1080 }
        ]
      },
      "visualizer@v1": {}
    }
  }
}
```

### Discovery Flow

```
1. App starts → advertises via mDNS:
   _sendspin._tcp.local. port 8928
   TXT: name="Living Room TV", roles="player,controller,metadata,artwork,visualizer"

2. Music Assistant (SendSpin server) discovers client
   → Opens WebSocket connection

3. Handshake: client/hello ↔ server/hello

4. Time sync: client/time ↔ server/time (continuous, Kalman-filtered)

5. Playback: server sends stream/start + binary audio frames
   → Client decodes, buffers, plays at synchronized timestamp
   → Visualizer receives audio analysis data (or does local FFT)
```

### Time Synchronization (<10ms drift target)

SendSpin uses two-dimensional Kalman filtering for clock offset and drift tracking:

```
client/time → { "send": <local_us> }
server/time → { "send": <server_send_us>, "recv": <server_recv_us>, "resp": <server_resp_us> }

Offset = ((server_recv - client_send) + (server_resp - client_recv)) / 2
Drift tracked via Kalman filter, applied to all timestamp conversions
```

the companion app reference implementation: `SendspinSyncManager.kt` — uses EMA-based offset with Double precision (fixed from Float, which caused 4-second drift).

**For <10ms sync across rooms:** The SendSpin spec achieves sub-millisecond precision. The bottleneck is audio output latency on the device, not the protocol. Android AudioTrack in low-latency mode + careful buffer management should hit <10ms.

### Audio Pipeline

```
SendSpin binary frame (timestamp + codec data)
    │
    ▼
Codec decoder (Opus/FLAC/PCM)
    │
    ├──► AudioTrack / AVAudioEngine (speaker output)
    │    (scheduled at synced timestamp)
    │
    └──► FFT analysis (if visualizer role FFT not available)
         │
         ▼
    Visualization engine (projectM / Metal shaders)
```

**FFT Strategy:** The SendSpin `visualizer` role spec for FFT data is not yet finalized. Two paths:

1. **Ideal:** Music Assistant sends pre-computed FFT via the `visualizer` role binary channel. All clients see identical analysis, perfect sync.
2. **Practical (start here):** Client performs local FFT on decoded PCM. projectM already does this internally — you just feed it PCM samples via `projectm_pcm_add_float()`.

Start with path 2 (local FFT). Migrate to path 1 when the spec is finalized.

## Display Modes

### 1. Visualizer Mode (Primary)

Full-screen music visualization. Two sub-engines:

#### a) Milkdrop Engine (projectM)

- Renders `.milk` presets — the full Milkdrop visualization language
- ~9,800 presets from Cream of the Crop, expandable
- projectM handles: preset parsing, EEL evaluation, per-frame/per-vertex equations, warp/composite shaders (HLSL→GLSL), beat detection, FFT
- App feeds PCM audio → projectM renders to texture → display

**Android TV:** Link libprojectM via JNI. Render to `GLSurfaceView` or `SurfaceView` with EGL context.

**Apple TV:** This is the challenge. Options ranked:
1. **MetalANGLE** — OpenGL ES → Metal translation layer. Would let projectM run unmodified. Performance overhead unknown but likely acceptable for visualization.
2. **GLSL→MSL transpiler** — Convert projectM's GLSL output to Metal Shading Language at runtime. Complex but possible (see SPIRV-Cross).
3. **Custom Metal Milkdrop renderer** — Rewrite the Milkdrop rendering pipeline in Metal. Massive effort, not recommended for v1.

**Recommendation:** Start with MetalANGLE for Apple TV. If performance is insufficient, invest in option 2.

#### b) Custom Chill Shaders

Hand-crafted shader effects designed for ambient/chill use:

| Preset | Description | Reactivity |
|--------|-------------|------------|
| Aurora | Northern lights ribbons | Color shifts with frequency bands |
| Watercolor | Flowing paint on wet canvas | Flow speed follows tempo |
| Smoke | Volumetric wisps rising | Density pulses with bass |
| Geometry | Slow sacred geometry morphing | Rotation speed follows energy |
| Ocean | Abstract wave patterns | Wave height follows amplitude |
| Particles | Gentle floating particles | Spawn rate follows beat |
| Gradient | Living color gradients | Hue rotation follows mood |
| Constellation | Stars with connecting lines | Brightness follows treble |

These are written as standalone fragment shaders (GLSL for Android, MSL for Metal) — not Milkdrop presets. They receive uniform inputs:

```glsl
uniform float u_time;
uniform float u_bass;        // 0-1, low frequency energy
uniform float u_mid;         // 0-1, mid frequency energy
uniform float u_treble;      // 0-1, high frequency energy
uniform float u_energy;      // 0-1, overall energy
uniform float u_beat;        // 0-1, beat detection pulse
uniform float u_tempo;       // BPM estimate
uniform vec2  u_resolution;
uniform sampler2D u_fft;     // 512-bin FFT texture
uniform sampler2D u_waveform; // PCM waveform texture
```

### 2. Photo Mode

- Loads a configurable URL in a WebView (Android TV) or via HTTP image fetch (Apple TV)
- Primary use case: point at ImmichFrame URL for family photos
- Audio continues playing via SendSpin — photos are purely visual
- Smooth crossfade transitions between images
- Future: native Google Photos / Apple Photos API integration

### 3. Now Playing Mode

- Large album art (from SendSpin `artwork` role)
- Track title, artist, album (from SendSpin `metadata` role)
- Progress bar with elapsed/remaining time
- Playback controls via remote (from SendSpin `controller` role)
- Minimal, elegant design — think Apple Music's full-screen player

## Platform-Specific Architecture

### Android TV (Kotlin)

```
app/
├── sendspin/                    # SendSpin protocol client
│   ├── SendspinClient.kt       # mDNS + WebSocket (port from the companion app)
│   ├── SendspinProtocol.kt     # Message parsing
│   ├── SendspinSyncManager.kt  # Time synchronization
│   ├── SendspinAudioPlayer.kt  # AudioTrack playback
│   └── SendspinCodecs.kt       # PCM/FLAC/Opus decode
├── visualizer/
│   ├── ProjectMRenderer.kt     # JNI bridge to libprojectM
│   ├── ChillShaderRenderer.kt  # Custom GLSL shader engine
│   ├── VisualizerSurfaceView.kt # OpenGL ES surface
│   └── FFTAnalyzer.kt          # Local FFT from PCM
├── photo/
│   └── PhotoModeFragment.kt    # WebView pointing at configured URL
├── nowplaying/
│   └── NowPlayingFragment.kt   # Album art + metadata display
├── settings/
│   └── SettingsActivity.kt     # Leanback settings (TV-native)
└── MainActivity.kt             # Mode switcher, remote input handler
```

**Key dependencies:**
- `libprojectM` — via CMake/NDK, linked as shared library (.so)
- `OkHttp` — WebSocket client
- `Android NSD` — mDNS discovery
- `Leanback` — Android TV UI framework

### Apple TV (Swift)

```
SendSpinTV/
├── SendSpin/                    # SendSpin protocol client
│   ├── SendSpinClient.swift     # Bonjour + URLSessionWebSocketTask
│   ├── SendSpinProtocol.swift   # Message parsing
│   ├── SendSpinSyncManager.swift # Time synchronization
│   ├── SendSpinAudioPlayer.swift # AVAudioEngine playback
│   └── SendSpinCodecs.swift     # PCM/FLAC/Opus decode
├── Visualizer/
│   ├── ProjectMMetalView.swift  # MetalANGLE + libprojectM wrapper
│   ├── ChillShaderView.swift    # Custom Metal shader engine
│   ├── MetalRenderer.swift      # Metal rendering pipeline
│   └── FFTAnalyzer.swift        # Accelerate vDSP FFT
├── Photo/
│   └── PhotoModeView.swift      # Async image loading from URL
├── NowPlaying/
│   └── NowPlayingView.swift     # Album art + metadata (SwiftUI)
├── Settings/
│   └── SettingsView.swift       # tvOS settings UI
└── App.swift                    # Mode switcher, Siri remote handler
```

**Key dependencies:**
- `MetalANGLE` — OpenGL ES → Metal translation (for projectM)
- `libprojectM` — via Swift Package Manager or embedded framework
- `Accelerate` — Apple's vDSP for FFT (hardware-accelerated)
- `Network.framework` — Bonjour/mDNS discovery
- `AVAudioEngine` — low-latency audio output

## Remote Control UX

### Navigation

```
┌─────────────────────────────┐
│         Mode Bar            │  ← appears on Menu/swipe up
│  [Visualizer] [Photos] [NP] │
└─────────────────────────────┘

Visualizer mode:
  Left/Right    → Previous/next preset
  Up            → Preset browser (grid of thumbnails)
  Select/Tap    → Toggle preset info overlay
  Play/Pause    → Music play/pause (SendSpin controller)
  Menu          → Mode bar / Settings

Photo mode:
  Left/Right    → Manual photo advance
  Select        → Toggle now-playing mini overlay
  Play/Pause    → Music play/pause

Now Playing mode:
  Left/Right    → Previous/next track
  Select        → Expand controls (shuffle, repeat, queue)
  Up/Down       → Volume
```

### Settings

Minimal, TV-native:
- **SendSpin server** — auto-discovered via mDNS, manual override available
- **Display mode** — Visualizer / Photos / Now Playing
- **Visualizer engine** — Milkdrop / Chill / Auto (switches based on energy)
- **Preset behavior** — Auto-rotate (interval), beat-triggered switch, manual only
- **Photo URL** — ImmichFrame or other URL
- **Audio** — Output device, buffer size

## Build & Distribution

### Android TV
- Min SDK: API 21 (Android 5.0, covers all Android TV devices)
- NDK required for libprojectM
- Distribution: Google Play Store + GitHub releases (APK/AAB)

### Apple TV
- Min: tvOS 15+
- Xcode project with SPM dependencies
- Distribution: App Store + TestFlight

### Open Source
- Monorepo with both apps
- License: TBD (LGPL from projectM linkage needs consideration — LGPL allows closed-source apps if projectM is dynamically linked as a shared library)

## Development Roadmap

### Phase 1: Android TV MVP
1. Port SendSpin client from the companion app (Kotlin, already battle-tested)
2. Integrate libprojectM via JNI — render Milkdrop presets
3. Feed PCM audio to projectM + AudioTrack simultaneously
4. Basic remote control (preset switching, play/pause)
5. Leanback settings UI

**Why Android first:** the companion app SendSpin code exists in Kotlin. projectM works natively on OpenGL ES. Fastest path to a working prototype.

### Phase 2: Custom Chill Shaders (Android)
6. Build custom shader engine alongside projectM
7. Create 8-10 "chill" shader presets
8. Preset categorization by mood/energy
9. Auto-switch engine (Milkdrop for energetic music, chill shaders for mellow)

### Phase 3: Apple TV
10. Implement SendSpin client in Swift
11. Integrate libprojectM via MetalANGLE
12. Port custom chill shaders to Metal Shading Language
13. Siri remote integration
14. tvOS settings UI

### Phase 4: Polish & Extras
15. Photo mode (URL-based)
16. Now Playing mode
17. Preset browser with thumbnails
18. Open source release
19. App Store / Play Store submission

## Reference Implementations

| What | Where |
|------|-------|
| SendSpin client (Kotlin) | `the companion app's sendspin client` |
| SendSpin protocol spec | https://www.sendspin-audio.com/spec/ |
| projectM C API | https://github.com/projectM-visualizer/projectm/wiki/Using-the-library |
| Milkdrop preset format | https://www.geisswerks.com/milkdrop/milkdrop_preset_authoring.html |
| MetalANGLE | https://github.com/nickhutchinson/nickhutchinson.github.io (fork of Google ANGLE for Metal) |
| Butterchurn (WebGL reference) | https://github.com/jberg/butterchurn |
| SlimProto (alternative, rejected) | https://wiki.lyrion.org/index.php/SlimProto_TCP_protocol.html |

## Open Questions

1. **MetalANGLE performance on tvOS** — need to prototype. If it's too slow, we'll need SPIRV-Cross (GLSL→SPIR-V→MSL) pipeline or a custom Metal Milkdrop renderer.
2. **SendSpin `visualizer` role FFT spec** — when Music Assistant finalizes this, migrate from local FFT to server-provided analysis data for perfect cross-device sync.
3. **Preset curation** — 9,800 presets is a lot. Need a way to categorize/rate/favorite them. Community tagging?
4. **Audio output latency** — Android AudioTrack in low-latency mode vs. AAudio/Oboe. Need to benchmark for <10ms target.
5. **App name for stores** — "SendSpin TV"? "SendSpin Visualizer"? Just "SendSpin"?
