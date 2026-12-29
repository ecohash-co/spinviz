# TV setup scripts

One-shot debloat + deploy for dedicating an Android TV (Shield, Mi Box, etc.) as a SpinViz host or a thumbnail-capture rig.

## Shield

```bash
# 1. De-shittify (disables ~35 packages of ads + telemetry, uninstalls the stock
#    launcher, promotes Projectivy). Idempotent — safe to re-run.
./debloat-shield.sh <shield-ip>
./debloat-shield.sh <shield-ip> --dry-run     # preview only

# 2. Deploy SpinViz + start the overnight thumbnail capture (from the project root):
cd ../..
./capture-thumbs.sh <shield-ip>
```

## What the debloat script touches

**Disables (still on disk, just inert for user 0):**
- Google TV launcher surfaces, recommendations, backdrop ads
- Google content bloat (Photos, Games, Music, Movies, One-time-init, Partner setup, Feedback)
- NVIDIA experience/telemetry layer (Tegra Zone, GeForce Now stub, blakepairing, uplink, feedback)
- Generic Android-phone leftovers (printspooler, MIDI, contacts, calendar, traceur)

**Protected (never touched, even if accidentally listed):**
- `systemui`, `settings`, `packageinstaller`, `gms` core
- `com.nvidia.ota` — OS updates
- `com.google.android.tv.remote.service` — TV remote input
- `com.nvidia.shield.remote.service` — Shield remote input
- Projectivy Launcher, SpinViz

**Streaming apps commented out.** Uncomment in `debloat-shield.sh` to silence Netflix/Hulu/etc.

## Rationale

Mirrors the Mi Box 4 debloat precedent from `homelab/sessions/2026-04-11-ha-remote-dashboard-mibox-debloat.md` — 14 uninstalls + 21 disables. Shield-specific additions target the Google TV / NVIDIA experience ad surface.

Future tuning: add packages to the `DISABLE_PKGS` heredoc as new bloat shows up across Shield Experience releases.
