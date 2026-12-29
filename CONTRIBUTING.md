# Contributing to SpinViz

Thanks for taking a look! SpinViz is a personal, eagerly-maintained project.
**Issues and bug reports are very welcome**; pull requests are reviewed on a
best-effort basis, and small, focused fixes (build problems, typo-level doc
fixes, clear bug fixes with a test) are the easiest to land.

- **No CLA** — contributions are accepted under the project's [Apache-2.0 license](LICENSE).
- **Before a PR:** run the platform unit tests you touched (see *Building* in the
  [README](README.md)) and keep the change scoped to one thing.
- **Licensing:** don't add third-party assets (presets, images, fonts, code)
  without a clear redistributable license — and add them to
  [`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md).
- **Security / private reports:** email `team@ecohash.co` instead of opening a
  public issue.

## Where things live

| Path | What |
|------|------|
| `android-tv/` | Android TV app (Kotlin, Compose, OpenGL ES, JNI → libprojectM) |
| `apple-tv/SpinVizTV/` | Apple TV app (Swift, SwiftUI, OpenGL ES, dynamic libprojectM) |
| `apple-tv/projectm-tvos/` | The LGPL-2.1 patched libprojectM xcframeworks + build recipe |
| `SendspinKit/` | Swift SendSpin protocol client (vendored at the pinned commit) |
| `android-tv/sendspin-core-kotlin/` | Kotlin shared SendSpin correctness modules (vendored) |
| `scripts/` | Shader/fluid tuning scripts, gates, and QA harness (useful for shader work) |
| `assets/`, `projectm-tvos/` | Public showcase assets + the LGPL source-availability package |

## Note on the vendored code

`SendspinKit/` and `android-tv/sendspin-core-kotlin/` are included as regular
directories at the exact commits the shipped apps were built from, so a fresh
checkout builds without submodules. They carry their own licenses (see
`THIRD-PARTY-NOTICES.md`).
