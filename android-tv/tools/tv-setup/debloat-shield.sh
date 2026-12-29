#!/bin/bash
# De-shittify a freshly set-up NVIDIA Shield TV.
#
# Mirrors the Mi Box debloat pattern from homelab sessions 2026-04-11:
#   - Disable bloat at the user-0 level (pm disable-user --user 0 <pkg>)
#     Safer than pm disable; preserves system integrity, just hides the app.
#   - Uninstall per-user copies of apps the user doesn't want (pm uninstall --user 0)
#   - Promote Projectivy Launcher as the home launcher (assumed installed)
#
# Usage:
#   ./debloat-shield.sh <shield-ip>
#   ./debloat-shield.sh <shield-ip> --dry-run   # show what would happen
#
# Idempotent — re-running is a no-op if everything's already disabled.
# Never touches system-critical packages (systemui, settings, ota, etc).

set -uo pipefail

IP="${1:?Usage: ./debloat-shield.sh <shield-ip> [--dry-run]}"
shift || true
DRY=false
for a in "$@"; do
    case "$a" in --dry-run) DRY=true ;; *) echo "unknown arg: $a"; exit 2 ;; esac
done
if [[ "$IP" != *":"* ]]; then IP="${IP}:5555"; fi

adb connect "$IP" >/dev/null 2>&1 || true
if ! adb devices | grep -q "$IP"; then
    echo "ERROR: Could not connect to $IP via ADB." >&2
    exit 1
fi

MODEL=$(adb -s "$IP" shell getprop ro.product.model | tr -d '\r')
MANUFACTURER=$(adb -s "$IP" shell getprop ro.product.manufacturer | tr -d '\r')
echo "Target: $MANUFACTURER $MODEL ($IP)"
if [[ "$MANUFACTURER" != *NVIDIA* ]]; then
    echo "WARN: not an NVIDIA device. Some package names may not apply." >&2
fi

# --------------------------------------------------------------------------
# Packages to DISABLE (still on disk, just hidden/inert for user 0)
#
# Categorized so skipping a section is a one-line edit. Empty lines and
# '#'-prefixed lines are ignored so you can leave breadcrumbs inline.
# --------------------------------------------------------------------------

DISABLE_PKGS=$(cat <<'EOF'
# --- Google TV launcher surfaces (ads + recommendations) ---
# Projectivy is set as home so these can go dark.
com.google.android.tvlauncher
com.google.android.tvrecommendations
com.google.android.backdrop

# --- Google content rarely used on TV ---
com.google.android.videos
com.google.android.play.games
com.google.android.youtube.tvmusic
com.google.android.youtube.tvunplugged
com.google.android.apps.mediashell

# --- Google Assistant / voice hooks ---
# Keep these if you actually use "OK Google" voice on the Shield remote.
# com.google.android.katniss
# com.android.hotwordenrollment.okgoogle
# com.android.hotwordenrollment.xgoogle
# com.google.android.speech.pumpkin

# --- Google bloat: telemetry, setup wizards, partners, calendar sync ---
com.google.android.feedback
com.google.android.partnersetup
com.google.android.onetimeinitializer
com.google.android.tungsten.setupwraith
com.google.android.syncadapters.calendar
com.google.android.apps.nbu.smartconnect.tv
com.google.android.marvin.talkback

# --- NVIDIA bloat ---
# PROTECTED (never disable): ota, shield.remote.server, shieldtech.*, NvCPL*,
# ControllerMapper, packagemanagerservice, avsync, factory*, overscancomp,
# nvaudiosvc — all of those are system-critical or hardware bring-up.
com.nvidia.tegrazone3
com.nvidia.shield.welcome
com.nvidia.shield.appselector
com.nvidia.shield.registration
com.nvidia.shield.ask
com.nvidia.shield.nvcustomize
com.nvidia.shield.beta
com.nvidia.shieldbeta
com.nvidia.feedback
com.nvidia.blakepairing
com.nvidia.developerwidget
com.nvidia.diagtools
com.nvidia.benchmarkblocker
com.nvidia.hotwordsetup
com.nvidia.inputviewer
com.nvidia.irtuner
com.nvidia.remotelocator
com.nvidia.stats
com.nvidia.stub.com.facebook.katana

# --- Amazon's duplicate Prime stub on the NVIDIA partition ---
# The vanilla com.amazon.amazonvideo.livingroom is left alone.
com.amazon.amazonvideo.livingroom.nvidia

# --- Streaming apps (uncomment to silence the ones you don't use) ---
# com.amazon.amazonvideo.livingroom
# com.cbs.ott
# com.disney.disneyplus
# com.espn.score_center
# com.hbo.hbonow
# com.hulu.livingroomplus
# com.netflix.ninja
# com.peacocktv.peacockandroid
EOF
)

# Packages fully uninstalled for user 0 (reinstallable via Play Store if ever wanted).
UNINSTALL_PKGS=$(cat <<'EOF'
# Nothing uninstalled by default — everything is reversible via pm enable.
# Add packages here if you want them GONE (reinstallable via Play/adb).
EOF
)

# Safety guard — never touch these even if listed above by mistake.
PROTECTED_PKGS=(
    com.android.systemui
    com.android.settings
    com.android.packageinstaller
    com.google.android.gms
    com.google.android.gsf
    com.google.android.packageinstaller
    com.google.android.permissioncontroller
    com.google.android.webview
    com.google.android.tv.remote.service
    com.google.android.tts

    com.nvidia.ota
    com.nvidia.KeyComboOta
    com.nvidia.shield.remote.server
    com.nvidia.shieldtech.hooks
    com.nvidia.shieldtech.proxy
    com.nvidia.shieldtech.accessoryui
    com.nvidia.NvCPLSvc
    com.nvidia.NvCPLUpdater
    com.nvidia.ControllerMapper
    com.nvidia.packagemanagerservice
    com.nvidia.avsync
    com.nvidia.nvaudiosvc
    com.nvidia.overscancomp
    com.nvidia.factory
    com.nvidia.factorybundling
    com.nvidia.factorysyschecker
    com.nvidia.tegraprofiler.security
    com.nvidia.wifi.countrycode

    com.spocky.projengmenu
    co.ecohash.spinviz
)

is_protected() {
    local pkg="$1"
    for p in "${PROTECTED_PKGS[@]}"; do
        [[ "$pkg" == "$p" ]] && return 0
    done
    return 1
}

# Cache the full package list once — checking membership via adb in every
# iteration of the main loop also hits the "adb shell inside while-read steals
# stdin" bug. Keep it local.
INSTALLED_LIST=$(adb -s "$IP" shell pm list packages </dev/null 2>/dev/null | tr -d '\r' | sed 's|^package:||' | sort)

pkg_exists() {
    grep -qx "$1" <<< "$INSTALLED_LIST"
}

pkg_enabled() {
    # enabled=1 means the package is enabled for this user
    local state
    state=$(adb -s "$IP" shell dumpsys package "$1" 2>/dev/null | grep -m1 'enabled=' | awk -F= '{print $2}' | awk '{print $1}')
    [[ "$state" == "0" || "$state" == "1" ]]  # DEFAULT(0) or ENABLED(1)
}

echo ""
echo "=== Disabling bloat ==="
declare -i disabled_count=0
declare -i skipped_count=0
while IFS= read -r pkg; do
    pkg="${pkg%%#*}"; pkg="${pkg// /}"
    [[ -z "$pkg" ]] && continue
    if is_protected "$pkg"; then
        echo "  SKIP  $pkg  (protected)"
        skipped_count+=1
        continue
    fi
    if ! pkg_exists "$pkg"; then
        echo "  skip  $pkg  (not installed)"
        continue
    fi
    if $DRY; then
        echo "  DRY   $pkg  (would disable)"
        continue
    fi
    out=$(adb -s "$IP" shell "pm disable-user --user 0 $pkg" </dev/null 2>&1 | tr -d '\r')
    if echo "$out" | grep -q 'new state: disabled-user'; then
        echo "  OK    $pkg"
        disabled_count+=1
    else
        echo "  FAIL  $pkg  ($out)"
    fi
done <<< "$DISABLE_PKGS"

echo ""
echo "=== Uninstalling (user 0) ==="
declare -i uninstall_count=0
while IFS= read -r pkg; do
    pkg="${pkg%%#*}"; pkg="${pkg// /}"
    [[ -z "$pkg" ]] && continue
    if is_protected "$pkg"; then continue; fi
    if ! pkg_exists "$pkg"; then continue; fi
    if $DRY; then echo "  DRY   $pkg  (would uninstall)"; continue; fi
    out=$(adb -s "$IP" shell "pm uninstall --user 0 $pkg" </dev/null 2>&1 | tr -d '\r')
    if echo "$out" | grep -q 'Success'; then
        echo "  OK    $pkg"
        uninstall_count+=1
    fi
done <<< "$UNINSTALL_PKGS"

echo ""
echo "=== Promoting Projectivy Launcher ==="
if pkg_exists com.spocky.projengmenu; then
    if $DRY; then
        echo "  DRY   would set HOME intent preference to Projectivy"
    else
        adb -s "$IP" shell cmd package set-home-activity com.spocky.projengmenu/.ui.home.MainActivity 2>&1 | tr -d '\r'
    fi
else
    echo "  WARN  Projectivy not installed — skipping"
fi

echo ""
echo "=== Summary ==="
echo "  disabled: $disabled_count"
echo "  uninstalled: $uninstall_count"
echo "  protected skips: $skipped_count"
echo ""
echo "Next: deploy SpinViz with the capture activity and start the run:"
echo "  cd $(dirname "$(dirname "$(pwd)")")"
echo "  ./capture-thumbs.sh ${IP%%:*}"
