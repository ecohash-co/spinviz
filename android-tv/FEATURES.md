# SpinViz Features

Living registry of all features in the SpinViz Android TV app.

## SendSpin Protocol (sendspin-core)

### mDNS Discovery
- **File:** `sendspin-core/src/main/java/com/sendspin/core/SendspinClient.kt`
- **Status:** WORKING
- **Description:** Discovers SendSpin servers via mDNS on `_sendspin._tcp.local.` port 8928

### WebSocket Connection
- **File:** `sendspin-core/src/main/java/com/sendspin/core/SendspinClient.kt`
- **Status:** WORKING
- **Description:** Establishes WebSocket connection to SendSpin server

### Client/Server Handshake
- **File:** `sendspin-core/src/main/java/com/sendspin/core/SendspinProtocol.kt`
- **Status:** WORKING
- **Description:** Sends `client/hello` with roles (player@v1, controller@v1, metadata@v1, visualizer@v1), receives `server/hello`

### Time Synchronization
- **File:** `sendspin-core/src/main/java/com/sendspin/core/TimeSyncManager.kt`
- **Status:** WORKING
- **Description:** EMA-based clock offset tracking via `client/time` ↔ `server/time` exchange

### Metadata Reception
- **File:** `sendspin-core/src/main/java/com/sendspin/core/SendspinClient.kt`
- **Status:** WORKING
- **Description:** Receives `server/state` messages with title, artist, album, artwork_url, progress

### Transport Controls
- **File:** `sendspin-core/src/main/java/com/sendspin/core/SendspinProtocol.kt`, `SendspinClient.kt`
- **Status:** WORKING
- **Description:** Sends `client/command` for play, pause, next, previous, volume

### Group Update Handling
- **File:** `sendspin-core/src/main/java/com/sendspin/core/SendspinClient.kt`
- **Status:** WORKING
- **Description:** Handles `group/update` messages for playback state changes

---

## Audio Playback (sendspin-core)

### AudioTrack Playback
- **File:** `sendspin-core/src/main/java/com/sendspin/core/AudioPlayer.kt`
- **Status:** WORKING
- **Description:** Low-latency AudioTrack streaming with timestamp-aware scheduling

### PCM Decoder
- **File:** `sendspin-core/src/main/java/com/sendspin/core/decoder/AudioDecoder.kt`
- **Status:** WORKING
- **Description:** Pass-through for raw PCM data

### Opus Decoder
- **File:** `sendspin-core/src/main/java/com/sendspin/core/decoder/AudioDecoder.kt`
- **Status:** WORKING
- **Description:** MediaCodec-based Opus decoding

### FLAC Decoder
- **File:** `sendspin-core/src/main/java/com/sendspin/core/decoder/AudioDecoder.kt`
- **Status:** WORKING
- **Description:** MediaCodec-based FLAC decoding

### Decoder Factory
- **File:** `sendspin-core/src/main/java/com/sendspin/core/decoder/AudioDecoder.kt`
- **Status:** WORKING
- **Description:** Creates appropriate decoder based on codec name

---

## Visualizer (visualizer-core)

### OpenGL ES Shader Renderer
- **File:** `visualizer-core/src/main/java/com/sendspin/visualizer/ShaderRenderer.kt`
- **Status:** WORKING
- **Description:** Compiles and runs GLSL fragment shaders with audio-reactive uniforms

### Shader Presets
- **File:** `visualizer-core/src/main/java/com/sendspin/visualizer/ShaderPresetManager.kt`
- **Assets:** `visualizer-core/src/main/assets/shaders/`
- **Status:** WORKING
- **Presets (4 total):**
  1. Gradient Flow (`gradient_flow.glsl`) - chill category
  2. Aurora (`aurora.glsl`) - chill category
  3. Smoke (`smoke.glsl`) - chill category
  4. Particles (`particles.glsl`) - chill category

### FFT Analysis
- **File:** `visualizer-core/src/main/java/com/sendspin/visualizer/FFTAnalyzer.kt`
- **Status:** WORKING
- **Description:** 1024-point Cooley-Tukey FFT with Hann window, outputs bass/mid/treble band energies

### Beat Detection
- **File:** `visualizer-core/src/main/java/com/sendspin/visualizer/BeatDetector.kt`
- **Status:** WORKING
- **Description:** Energy onset detection with BPM estimation (40-200 BPM range)

### Audio Uniforms
- **File:** `visualizer-core/src/main/java/com/sendspin/visualizer/AudioUniforms.kt`
- **Status:** WORKING
- **Description:** Thread-safe transfer of audio analysis data (bass, mid, treble, energy, beat, tempo, FFT, waveform)

### GLSurfaceView Wrapper
- **File:** `visualizer-core/src/main/java/com/sendspin/visualizer/VisualizerSurfaceView.kt`
- **Status:** WORKING
- **Description:** OpenGL ES 2.0 context with continuous rendering

---

## UI (app)

### Main Activity
- **File:** `app/src/main/java/com/sendspin/tv/MainActivity.kt`
- **Status:** WORKING
- **Description:** D-pad navigation, mode switching, wires client to visualizer

### Visualizer Screen
- **File:** `app/src/main/java/com/sendspin/tv/VisualizerScreen.kt`
- **Status:** WORKING
- **Description:** Compose UI with GL surface, preset toast, now-playing overlay, diagnostics overlay

### Now Playing Overlay
- **File:** `app/src/main/java/com/sendspin/tv/NowPlayingOverlay.kt`
- **Status:** WORKING
- **Description:** Bottom-right card showing album art, track info, progress bar, expandable transport controls

### D-Pad Controls
- **File:** `app/src/main/java/com/sendspin/tv/MainActivity.kt`
- **Status:** WORKING
- **Description:**
  - Left/Right: Previous/next preset
  - Up: Show now-playing card / expand controls
  - Down: Collapse/hide now-playing card
  - Center: Toggle diagnostics overlay
  - Media keys: Play/pause/next/previous
  - Volume: Up/down adjusts volume

### Diagnostics Overlay
- **File:** `app/src/main/java/com/sendspin/tv/VisualizerScreen.kt`
- **Status:** WORKING
- **Description:** Shows connection state, server ID, codec, sample rate, sync offset, RTT, FFT bars, BPM, preset

---

## System Integration (app)

### Foreground Service
- **File:** `app/src/main/java/com/sendspin/tv/PlaybackService.kt`
- **Status:** WORKING
- **Description:** MediaBrowserServiceCompat for TV launcher integration, keeps app alive in background

### Boot Receiver
- **File:** `app/src/main/java/com/sendspin/tv/BootReceiver.kt`
- **Status:** WORKING
- **Description:** Starts PlaybackService on device boot

### Dream Service (Screensaver)
- **File:** `app/src/main/java/com/sendspin/tv/SendspinDreamService.kt`
- **Status:** WORKING
- **Description:** Shows album art and track info when TV enters ambient mode

---

## Known Issues / Stubs

### No Dead Code Identified
All Kotlin files in the codebase are actively used and wired up.

### File Naming Inconsistency
- **File:** `sendspin-core/src/main/java/com/sendspin/core/DummyWebSocket.kt`
- **Actual content:** Contains `BridgeWebSocket` class (not a dummy/stub)
- **Status:** FUNCTIONAL (misnamed file)

### Security Configuration (Recently Added)
- **Files:** `app/src/main/AndroidManifest.xml`, `app/src/main/res/xml/network_security_config.xml`
- **Status:** WORKING (added in feature/security-hardening)
- **Description:** `allowBackup=false`, scoped cleartext traffic to local subnets

---

## Build Configuration

- **Min SDK:** 26 (Android 8.0)
- **Target SDK:** 35
- **Compile SDK:** 35
- **Version:** versionCode=1, versionName="0.0.1" (hardcoded, see version management task)

## Module Structure

| Module | Package | Files |
|--------|---------|-------|
| app | com.sendspin.tv (applicationId: co.ecohash.spinviz) | 6 |
| sendspin-core | com.sendspin.core | 7 |
| visualizer-core | com.sendspin.visualizer | 7 |
| **Total** | | **20** |

---

*Last updated: 2026-03-15*