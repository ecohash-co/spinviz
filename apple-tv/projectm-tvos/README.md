# libprojectM for tvOS

Cross-compiled build of **libprojectM 4** (the C++ Milkdrop visualizer engine)
for Apple tvOS, packaged as **dynamic frameworks** so the SpinViz Apple TV app
can link, embed, and (for App-Store LGPL-2.1 compliance) ship a user-replaceable
copy of the engine.

## What's here

| Path | What it is |
|------|-----------|
| `libprojectM-4.xcframework` | Core engine. **Dynamic framework** (`libprojectM-4.framework`, `@rpath` install name), two slices: `tvos-arm64` (device) + `tvos-arm64-simulator`. glad (GL loader) and projectm-eval are declared `STATIC` upstream, so they bake into the dylib — linking this one framework pulls the whole engine. |
| `libprojectM-4-playlist.xcframework` | Playlist-management library (preset shuffle/ordering), also a dynamic framework. Depends on the core framework (`@rpath`). Not currently linked by the app. |
| `include/projectM-4/*.h` | Public C API headers (core + playlist), including the CMake-generated `version.h` and `*_export.h`. Same headers embedded inside each framework's `Headers/`. |
| `LICENSE.LGPL` | GNU LGPL-2.1 text (verbatim from projectM's `LICENSE.txt`) — shipped for compliance and bundled inside the app. |
| `NOTICE.projectM.md` | projectM attribution + how the modified source (patch + this script) is made available. |
| `build-projectm-tvos.sh` | The build script. Run on a Mac with Xcode. |
| `patches/tvos-gles30.patch` | The native-GLES-3.0 patch applied to projectM before building (see below). |
| `linktest/pmlink.c` | The trivial link-test used to prove the C API resolves against the dynamic framework on tvOS. |

Both slices report **projectM 4.1.0**, built from upstream commit
`98101f56feea576f8e240061c457541abc797aa1` — the **same commit the Android app
uses** (`android-tv/build-projectm.sh`), so Milkdrop presets behave identically
across Android and tvOS.

## Engine / build configuration

The CMake flags mirror the Android recipe, adapted for Apple (dynamic + GLES):

```
-DCMAKE_SYSTEM_NAME=tvOS
-DCMAKE_OSX_ARCHITECTURES=arm64
-DCMAKE_OSX_DEPLOYMENT_TARGET=17.0
-DCMAKE_BUILD_TYPE=Release
-DBUILD_SHARED_LIBS=ON           # dynamic frameworks — see LGPL note below
-DENABLE_GLES=ON                 # renderer targets OpenGL ES (tvOS provides ES 3.0)
-DENABLE_PLAYLIST=ON
-DENABLE_SYSTEM_PROJECTM_EVAL=OFF # use the vendored submodule (matches Android)
-DENABLE_SYSTEM_GLM=OFF          # use the vendored GLM (matches Android)
-DENABLE_SDL_UI=OFF
-DBUILD_TESTING=OFF
```

### The native-GLES-3.0 patch (`patches/tvos-gles30.patch`)

Stock projectM 4.1.0 does **not** run on Apple's GL ES natively — two of its
GL-init assumptions are wrong for tvOS/iOS, and both used to be worked around
from the *app* side (`apple-tv/SpinVizTV/Sources/GLContextShim.c`). This build
fixes them **in the engine** instead, so the app needs no shim:

1. **GLES version gate (3.2 → 3.0).** `GladLoader::CheckGLRequirements()`
   hard-requires OpenGL ES ≥ 3.2 / GLSL ES ≥ 3.20. Apple caps GL ES at **3.0**
   on every device. But projectM's GLES shaders are all emitted as
   `#version 300 es` (GLSL ES 3.00) — which Apple's ES 3.0 fully supports — so
   the 3.2 gate is stricter than the shaders need. The patch lowers the gate to
   `WithMinimumVersion(3, 0)` / `WithMinimumShaderLanguageVersion(3, 0)`.

2. **Current-context probe (CGL → EAGL).** `GLResolver::ProbeCurrentContext()`
   asks "is a GL context current?" the macOS-desktop way, via
   `CGLGetCurrentContext`. That symbol doesn't exist on tvOS/iOS, which use
   **EAGL**, so the probe reports "no current context" and `projectm_create`
   fails. EAGL has no C-callable "get current context" symbol (it's
   `+[EAGLContext currentContext]` in Objective-C), and the host app already
   guarantees the `EAGLContext` is made current before every projectM call, so
   under `TARGET_OS_IPHONE` the patch reports a current context and lets the
   resolver proceed (backend = CGL-labelled). If no context is actually current,
   the subsequent `glGetIntegerv`/`glGetString` requirement checks still fail
   honestly.

The patch touches only `src/libprojectM/Renderer/Platform/GladLoader.cpp` and
`GLResolver.cpp` (macOS desktop behaviour is unchanged — the EAGL branch is
guarded by `TARGET_OS_IPHONE`). The build script applies it right after checkout
(`git apply patches/tvos-gles30.patch`) and, at the end, asserts the lowered gate
+ EAGL probe are present in the compiled source and re-runs the link test.

**Result:** the rebuilt engine works on Apple's native GLES 3.0 with no
app-side version spoof or CGL stub. `GLContextShim.c` has been **deleted** from
the app and `ProjectMEngine.swift`'s GL resolver now just
`dlsym(RTLD_DEFAULT, name)` for every symbol.

### Why the GL layer was NOT a blocker

projectM 4.x loads OpenGL through **GLAD**, which vendors its own GL type and
function-pointer declarations — it needs **no system GL headers at compile
time**, so nothing assumes desktop GL or an X11/GLX loader. With
`-DENABLE_GLES=ON` the build selects `<glad/gles2.h>` and never calls
`find_package(OpenGL)` (that only happens on Windows). The runtime symbol
resolver already has explicit `__APPLE__` handling. Result: the engine compiles
for tvOS cleanly. Actually pointing GLAD at a live tvOS GLES context is a
next-phase (rendering) task, not a build-time one.

## Rebuilding

Requires a Mac with Xcode + the tvOS SDK (developed on Xcode 26.2 / tvOS SDK
26.2). **No Homebrew needed** — the script downloads a pinned CMake locally.
Run from `apple-tv/projectm-tvos/` on a Mac:

```bash
cd apple-tv/projectm-tvos
./build-projectm-tvos.sh            # both slices + xcframeworks
#   ./build-projectm-tvos.sh sim    # simulator slice only
#   ./build-projectm-tvos.sh device # device slice only
#   ./build-projectm-tvos.sh clean  # wipe build trees

# Artifacts land in the script's build dir (xcframeworks/); the prebuilt
# xcframeworks committed here were produced by exactly this script.
```

The heavy build tree (multi-GB of objects, cloned projectM source, downloaded
CMake) lives outside the repo and is not committed. Only the final xcframeworks
+ headers + scripts are.

## Proof it links

`linktest/pmlink.c` calls `projectm_get_version_components`, and references
`projectm_create` / `projectm_destroy`. The build script compiles + links it
against each slice's **dynamic framework** with the tvOS SDK:

```bash
xcrun --sdk appletvsimulator clang++ -target arm64-apple-tvos17.0-simulator \
    -I include linktest/pmlink.c \
    libprojectM-4.xcframework/tvos-arm64-simulator/libprojectM-4.framework/libprojectM-4 \
    -framework OpenGLES -framework Foundation -o pmlink_sim
# -> LINK OK; the projectM C API resolves against the @rpath dynamic framework.
```

Both the `appletvsimulator` and `appletvos` slices link with **zero undefined
projectM symbols**.

## LGPL / App Store compliance (dynamic linking)

libprojectM is **LGPL-2.1**. The App-Store-compliant way to ship it is **dynamic
linking**: the engine is built `-DBUILD_SHARED_LIBS=ON`, wrapped in a dynamic
`libprojectM-4.framework` with an `@rpath` install name, and **embedded** in the
app bundle (`project.yml` → `embed: true`) so a user could replace it with their
own build. The `LICENSE.LGPL` text + `NOTICE.projectM.md` ship in the repo and
inside the app, and the pinned commit + `patches/tvos-gles30.patch` +
this build script constitute the available modified source. See
[`NOTICE.projectM.md`](./NOTICE.projectM.md) and [`../../../THIRD-PARTY-NOTICES.md`](../../../THIRD-PARTY-NOTICES.md)
for the full approach. Device/store **code-signing** of the embedded framework
is gated on your own Apple Team ID; unsigned simulator builds are fine.
