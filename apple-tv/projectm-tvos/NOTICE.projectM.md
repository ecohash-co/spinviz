# Third-party notice: projectM (libprojectM)

SpinViz TV embeds **libprojectM 4** — the C++ Milkdrop visualizer engine — to
render its music visuals.

- **Project:** projectM — <https://github.com/projectM-visualizer/projectm>
- **Version:** 4.1.0, built from upstream commit
  `98101f56feea576f8e240061c457541abc797aa1`
- **License:** GNU Lesser General Public License, version 2.1 (LGPL-2.1).
  The full license text ships alongside this notice as
  [`LICENSE.LGPL`](./LICENSE.LGPL) and is bundled inside the app.
- **Copyright:** © the projectM contributors. See the project's own
  `AUTHORS` / git history upstream.

## How SpinViz complies with the LGPL

libprojectM is LGPL-2.1. SpinViz TV links it as a **dynamic framework** that is
embedded in the app bundle (`libprojectM-4.framework`, an `@rpath` dynamic
library), **not** statically linked into the executable. A user is therefore
able, in principle, to substitute their own build of libprojectM by replacing
that framework in the bundle — which is the freedom LGPL-2.1 requires.

**Our modifications to libprojectM are available in this repository.** We build
the engine from the pinned upstream commit above with one patch applied:

- `apple-tv/projectm-tvos/patches/tvos-gles30.patch` — lowers projectM's OpenGL
  ES requirement gate from 3.2 to 3.0 and adds an EAGL current-context probe so
  the engine runs on Apple's native GLES 3.0 (tvOS/iOS). It touches only
  `src/libprojectM/Renderer/Platform/GladLoader.cpp` and `GLResolver.cpp`.
- `apple-tv/projectm-tvos/build-projectm-tvos.sh` — the exact, reproducible
  build recipe (CMake flags, framework packaging, install names).

Together the pinned commit + patch + build script constitute the complete,
corresponding modified source for the libprojectM we ship, satisfying the LGPL
"make the modified source available" obligation.

> This notice records the engineering approach we follow for LGPL compliance
> (dynamic linking + shipped license text + available modified source). It is
> the widely-followed accepted-practice path, not legal advice.
