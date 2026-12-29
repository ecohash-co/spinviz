# Third-party notices

SpinViz's own source code is licensed under **Apache License 2.0** (see
[`LICENSE`](LICENSE)). It uses and ships several third-party components under
their own licenses, summarized here. The full license texts are in the
referenced files (and in the app bundles under Settings → Open-Source
Licenses / About).

> This file is a map + summary, not legal advice. Where a component's own
> license file is present, that file governs.

## Summary table

| Component | Where | License | Full text / source |
|---|---|---|---|
| **SpinViz** (apps + glue code) | this repo | Apache-2.0 | [`LICENSE`](LICENSE) |
| **libprojectM 4.1.0** (+ Android/tvOS builds) | `android-tv/projectm-renderer/.../jniLibs/*.so`, `apple-tv/projectm-tvos/*.xcframework` | **LGPL-2.1** (dynamic linking, modified source published here) | [`android-tv/projectm-upstream/LICENSE.txt`](android-tv/projectm-upstream/LICENSE.txt), [`apple-tv/projectm-tvos/LICENSE.LGPL`](apple-tv/projectm-tvos/LICENSE.LGPL), [`apple-tv/projectm-tvos/NOTICE.projectM.md`](apple-tv/projectm-tvos/NOTICE.projectM.md) |
| **Cream of the Crop** MilkDrop presets | `android-tv/projectm-renderer/src/main/assets/presets/`, `apple-tv/SpinVizTV/presets/` | Provenance/public-domain assumption (not a formal OSI license) | <https://github.com/projectM-visualizer/presets-cream-of-the-crop> (`LICENSE.md`); reproduced in [`apple-tv/SpinVizTV/NOTICE.thirdparty.md`](apple-tv/SpinVizTV/NOTICE.thirdparty.md) |
| **SendspinKit** (Swift SendSpin client) | `SendspinKit/` (vendored) | Apache-2.0 | [`SendspinKit/LICENSE`](SendspinKit/LICENSE) |
| ↳ Starscream | via SendspinKit (SPM) | Apache-2.0 | [`apple-tv/SpinVizTV/NOTICE.thirdparty.md`](apple-tv/SpinVizTV/NOTICE.thirdparty.md) |
| ↳ swift-opus / libopus | via SendspinKit (SPM) | BSD-3-Clause | same notice |
| ↳ libFLAC (`flac-binary-xcframework`) | via SendspinKit (SPM) | BSD-3-Clause | same notice |
| ↳ libogg (`ogg-binary-xcframework`) | via SendspinKit (SPM) | BSD-3-Clause | same notice |
| ↳ swift-sodium / libsodium (`CElligator` vendored sources) | `SendspinKit/Sources/CElligator/` | ISC (libsodium) | [`SendspinKit/Sources/CElligator/LICENSE`](SendspinKit/Sources/CElligator/LICENSE) |
| **sendspin-core-kotlin** (Kotlin shared modules) | `android-tv/sendspin-core-kotlin/` (vendored) | Apache-2.0 (same as SpinViz; published here as part of this repo) | see its `README.md` |
| ↳ BouncyCastle (`bcprov-jdk18on`), kotlinx-coroutines, JUnit, org.json | Gradle deps (Android) | MIT / Apache-2.0 / EPL | upstream |
| **projectM upstream vendored deps**: projectm-eval, hlslparser, glad, glm, stb_image | `android-tv/projectm-upstream/vendor/` | MIT (projectm-eval, hlslparser); permissive (glad, glm, stb) | [`projectm-eval/LICENSE.md`](android-tv/projectm-upstream/vendor/projectm-eval/LICENSE.md), [`hlslparser/LICENSE`](android-tv/projectm-upstream/vendor/hlslparser/LICENSE) |
| **AndroidX / Jetpack Compose / Media / Coil / ZXing** | Gradle deps (Android) | Apache-2.0 | upstream |
| **Demo track** ("Let's Get Live — SpinViz Demo Track") | `apple-tv/SpinVizTV/DemoTrack.m4a`, `android-tv/app/src/main/assets/demo/DemoTrack.m4a` | Owned by Team Ecohash (publisher-created; no third-party music license) | — |
| **Preset-eval JS deps** (butterchurn, milkdrop-preset-converter, …) | `android-tv/tools/preset-eval/` | MIT (butterchurn etc.) — dev-only, not shipped in the app | upstream |

## How libprojectM's LGPL-2.1 is handled (important)

libprojectM is **LGPL-2.1**. SpinViz links it as a **dynamic** library so a
user can replace it with their own build:

- **Android:** `libprojectM-4.so` / `libprojectM-4-playlist.so` ship as separate
  shared libraries in the APK's `lib/<abi>/` (built from the pinned upstream
  commit by `android-tv/build-projectm.sh`, source under
  `android-tv/projectm-upstream/`).
- **tvOS:** `libprojectM-4.framework` is a **dynamic** framework (`@rpath`,
  `BUILD_SHARED_LIBS=ON`) embedded in the app bundle (`embed: true` in
  `apple-tv/SpinVizTV/project.yml`), with our single modification published as
  `apple-tv/projectm-tvos/patches/tvos-gles30.patch` plus the reproducible
  build script. The full LGPL-2.1 text and attribution ship in the app bundle
  and in `apple-tv/projectm-tvos/`.

The pinned upstream commit is `98101f56feea576f8e240061c457541abc797aa1`
(<https://github.com/projectM-visualizer/projectm>). `projectm-tvos/` at the
repo root is the public LGPL source-availability package (patch + recipe +
notice). See also [`apple-tv/projectm-tvos/NOTICE.projectM.md`](apple-tv/projectm-tvos/NOTICE.projectM.md).

## MilkDrop presets

The ~9,800 presets are projectM's "Cream of the Crop" collection, bundled as
distributed upstream. As its own `LICENSE.md` states, the presets were
released freely by the MilkDrop community and are treated as public domain in
good faith — this is provenance rather than a formal license grant. If a
preset author asks for removal, we will remove it on the next pack update.
See the full quoted text in
[`apple-tv/SpinVizTV/NOTICE.thirdparty.md`](apple-tv/SpinVizTV/NOTICE.thirdparty.md).

## Art & Photos mode

SpinViz does not bundle third-party photo assets. Art & Photos mode shows
imagery from a photo server you configure yourself; attribution and licensing
for that content stay with that server.
