# SpinViz Codebase Index

Bot-maintained reference. Update this when you create or modify files.

> **Shipping to Play:** read [`PUBLISHING-WITH-AGENTS.md`](PUBLISHING-WITH-AGENTS.md) first.
> As of 2026-11-28 agents can build, upload and release Ecohash apps on Google Play with no
> human in the loop (proven on the companion app 0.1.662). That file lists the three blockers that
> must clear before SpinViz's first upload: the Play record does not exist, `targetSdk` is
> 35 (must be 36), and `versionCode` must be monotonic above the fleet.

## app module (source package com.sendspin.tv; applicationId co.ecohash.spinviz)

| File | Purpose |
|------|---------|
| MainActivity.kt | Compose UI host, D-pad input, vibe browser state, service binding, Demo Mode wiring |
| demo/DemoStateMachine.kt | Pure Demo Mode state machine — real Sendspin stream always wins |
| demo/DemoAudioMath.kt | Loudness / PCM math for the demo engine (unit-tested) |
| demo/DemoAudioEngine.kt | MediaExtractor+MediaCodec decode, AudioTrack loop, PCM tap |
| assets/demo/DemoTrack.m4a | Bundled demo track ("Let's Get Live" / Team Ecohash) |
| VisualizerScreen.kt | Full-screen composable: GL surface + diagnostics + overlays |
| VibeBrowserOverlay.kt | Left slide panel: vibe selector, shuffle mode, quality selector |
| NowPlayingOverlay.kt | Bottom-right card: album art (Coil), track info, transport controls |
| PlaybackService.kt | Foreground MediaBrowserServiceCompat: SendSpin + audio + visualizer |
| BootReceiver.kt | Starts PlaybackService on device boot |
| SendspinDreamService.kt | Screensaver: album art + track info |
| SpinVizApp.kt | Application class |

## sendspin-core module (com.sendspin.core)

| File | Purpose |
|------|---------|
| SendspinClient.kt | mDNS discovery, WebSocket, handshake, metadata, PCM callback |
| SendspinClientId.kt | Client-id resolver: adopt-persisted → random-UUID-mint (Play data-safety clean; no ANDROID_ID) |
| SendspinProtocol.kt | Message parsing (text JSON + binary audio frames) |
| TimeSyncManager.kt | Kalman clock (shared sendspin-core-kotlin) |
| AudioPlayer.kt | AudioTrack with timestamp-aware scheduling |
| AudioDecoder.kt | FLAC/Opus/PCM decode via MediaCodec |
| SimpleSocketWebSocket.kt | WebSocket implementation |
| BridgeWebSocket.kt | Adapts SimpleSocket to OkHttp WebSocket interface |

## visualizer-core module (com.sendspin.visualizer)

| File | Purpose |
|------|---------|
| ShaderRenderer.kt | OpenGL ES 2.0 shader renderer with audio uniforms + EMA smoothing |
| ShaderPresetManager.kt | Manages 17 GLSL shader presets with category tags |
| ShaderVisualizerRenderer.kt | VisualizerRenderer impl for GLSL shaders |
| VisualizerSurfaceView.kt | GLSurfaceView wrapper |
| FFTAnalyzer.kt | 1024-point FFT, outputs bass/mid/treble |
| BeatDetector.kt | Energy onset detection + BPM estimation |
| AudioUniforms.kt | Thread-safe audio data transfer to shader uniforms |
| VisualizerRenderer.kt | Interface: surfaceView, currentPreset, nextPreset(), feedPcm() |
| PresetInfo.kt | data class PresetInfo(name, index, total) |
| ShaderPreset.kt | data class ShaderPreset(name, filename, category) |

## projectm-renderer module (com.sendspin.projectm)

| File | Purpose |
|------|---------|
| MoodPresetManager.kt | 11-value Mood enum (Ambient->Reaction), preset listing per mood |
| PresetExtractor.kt | Extracts .milk from APK assets (VERSION=3, dynamic discovery) |
| ProjectMRenderer.kt | libprojectM JNI render loop, preset switching (unlock->switch->relock) |
| ProjectMVisualizerRenderer.kt | VisualizerRenderer impl for ProjectM |
| ProjectMBridge.kt | JNI bridge to native libprojectM |
| ProjectMSurfaceView.kt | GLSurfaceView for ProjectM |
| HardwareProfile.kt | GPU tier detection (LOW/MED/HIGH) |
| VibeSettings.kt | Persisted vibe preferences |

## Key interfaces

- `VisualizerRenderer` — surfaceView: View, currentPreset: PresetInfo, nextPreset(), previousPreset(), feedPcm(ByteArray, Int)
- `MoodPresetManager.Mood` — AMBIENT, PARTICLES, SPARKLE, WAVEFORM, DRAWING, GEOMETRIC, HYPNOTIC, SUPERNOVA, FRACTAL, DANCER, REACTION

## Preset assets

- `projectm-renderer/src/main/assets/presets/<category>/*.milk` — 12 categories, ~9,800 presets
- `visualizer-core/src/main/assets/shaders/*.glsl` — 17 ambient GLSL shaders
