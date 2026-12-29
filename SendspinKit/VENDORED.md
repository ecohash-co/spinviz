# Note: SendspinKit is vendored here

This directory is a plain-file copy of **SendspinKit** at commit
`be6ee153a024939e63554cdd3418550a4c514a62` (branch `feat/audio-telemetry-2026-11-27`,
"feat(audio): expose measured playback telemetry to apps"), which is the exact
commit the SpinViz Apple TV v1.0 (build 70) was built from. It is included as
regular files — not a git submodule — so a fresh checkout builds without
submodule init (the commit is from an in-flight upstream PR and is not reachable
from the public `Sendspin/SendspinKit` default branch yet).

- Upstream project: <https://github.com/Sendspin/SendspinKit> (Apache-2.0 — see `LICENSE`).
- Vendored source note: `Sources/CElligator/vendor/` contains libsodium sources,
  ISC-licensed (see `Sources/CElligator/LICENSE`).
- When the telemetry work lands upstream, SpinViz can point `apple-tv/SpinVizTV/project.yml`
  back at a normal SPM package reference.
