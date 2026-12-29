#!/usr/bin/env bash
# SpinViz Android TV — headless Vibe Browser QA harness.
#
# Non-destructive by design: never uninstalls, never clears app data, never
# wipes the MA/client identity. Only `adb install -r <apk>` when an APK is
# supplied (and --no-install is not set), key injection, screenshots and
# logcat capture.
#
# Defaults: DEVICE must be set (e.g. 192.168.1.21:5555; armv7
# Mali; preferred over the kitchen family TV). Package co.ecohash.spinviz.
#
# Flow (see docs/navigation-deep-dive-2026-12-25.md §8 steps 2-4):
#   connect -> [install -r] -> launch LEANBACK -> wait PlaybackService foreground
#   -> force DisplayMode=VIBE/VISUALIZER via the app's headless/CI intent extra
#   -> KEYCODE_MENU (the app's documented equivalent of long-OK >=750ms)
#   -> Down x ENTER_DOWNS into the preset list -> Down x DOWNS
#   -> optional repeated-keyevent hold-down -> optional short-OK
#   -> BACK closes the browser -> logcat + screenshots + summary.
#
# Exit code: 0 if simple checks pass, 1 on failure, 2 on usage error.

set -uo pipefail

DEVICE="${DEVICE:?set DEVICE=<tv-ip>:5555}"
PKG="${PKG:-co.ecohash.spinviz}"
ACTIVITY="${ACTIVITY:-com.sendspin.tv.MainActivity}"
APK="${APK:-}"
NO_INSTALL=0
DOWNS=8
ENTER_DOWNS=5
CAPTURE_EVERY=1
HOLD_DOWN=0
HOLD_INTERVAL_MS=120
OPEN_WITH="menu"
FORCE_VISUALIZER=1
MENU_WAIT=2
SETTLE=30
KEY_DELAY=0.25
POST_LAUNCH_WAIT=3
PRESS_OK=0
NO_CLOSE=0
OUT_DIR=""

usage() {
  cat <<'EOF'
SpinViz Android TV — headless Vibe Browser QA harness (read-mostly, non-destructive)

Usage:
  scripts/qa/android-browser-qa.sh [APK] [options]
  scripts/qa/android-browser-qa.sh --apk PATH [options]

APK:
  (positional PATH or --apk PATH)   Install with `adb -s $DEVICE install -r PATH`.
                                    If omitted, the installed build is used as-is.
  --no-install                      Skip installation even if an APK was given.
                                    Never uninstalls or clears app data.

Target:
  --device SERIAL                   adb serial (env DEVICE)
  --package PKG                     application id (default: co.ecohash.spinviz)

Browser drive:
  --open-with menu|longpress        How to open the mode-aware menu.
                                    menu (default): KEYCODE_MENU — documented by
                                      RemoteNavModel/MainActivity as identical to a
                                      >=750 ms OK hold, and reliable over adb.
                                    longpress: `input keyevent --longpress
                                      KEYCODE_DPAD_CENTER` (experimental: the stock
                                      input tool waits the system long-press timeout
                                      ~500 ms, which may be below the app's 750 ms
                                      LONG_PRESS_MS threshold).
  --enter-downs K                   DPAD_DOWN presses to reach the preset list (default 5).
                                    OLD layout (vc403): Vibe, Shuffle, Duration, Display
                                    mode, Settings, Presets -> 5 (4 if Shuffle=Off).
                                    NEW nav layout: opens with focus ON the current
                                    preset; option slots are Vibe, Shuffle, Duration,
                                    Settings (Display mode removed) and UP from first
                                    preset goes to Settings -> use 0.
  --downs N                         DPAD_DOWN presses on the preset list (default 8).
  --capture-every N                 Screenshot after every Nth down (default 1).
  --hold-down SECS                  After --downs, hold DPAD_DOWN for SECS seconds by
                                    sending repeated keyevents (simulates a held
                                    remote; default 0 = off).
  --hold-interval-ms MS             Interval between repeated keyevents (default 120).
  --press-ok                        Press short OK on the preset row before scrolling
                                    and once at the end; on release builds the app
                                    logs `Jumped to preset: <name>` (distinct names
                                    prove the focused preset changed).
  --key-delay SECS                  Delay after each key (default 0.25).
  --menu-wait SECS                  Wait after opening the menu (default 2).
  --settle SECS                     Max wait for PlaybackService foreground (default 30).
  --post-launch-wait SECS           Settle delay after launch (default 3).
  --no-force-visualizer             Do not send the documented headless/CI intent extra
                                    `displayMode=VISUALIZER` before opening the menu.
                                    (Default forces it so the Vibe Browser opens rather
                                    than the Photos/Ambient menu; this persists the
                                    app's Display mode preference to Live Visualizer.)
  --no-close                        Leave the Vibe Browser open at the end
                                    (default sends one BACK, which closes the browser
                                    without exiting the app).

Output:
  --out DIR                         Output directory (default:
                                    scripts/qa/out/<YYYYmmdd-HHMMSS>/)
  --help, -h                        This help.

Artifacts in OUT:
  step-*.png        screencaps after key steps
  package-info.txt  versionCode / versionName / lastUpdateTime on the device
  install.txt       adb install output (when installing)
  adb-devices.txt   adb devices -l before/after
  logcat.txt        full logcat since the pre-launch clear
  logcat-relevant.txt  filtered browser/display/key/crash lines
  screenshot-diff.txt  hashes + left-panel pixel-diff metrics (PIL if available)
  summary.txt       the printed pass/fail summary

Never commits anything; scripts/qa/ is untracked scratch.
EOF
}

die() { printf 'ERROR: %s\n' "$*" >&2; exit 2; }

# ---- argument parsing -------------------------------------------------------
while [[ $# -gt 0 ]]; do
  case "$1" in
    --help|-h) usage; exit 0 ;;
    --apk) [[ $# -ge 2 ]] || die "--apk needs a path"; APK="$2"; shift 2 ;;
    --apk=*) APK="${1#*=}"; shift ;;
    --no-install) NO_INSTALL=1; shift ;;
    --device) [[ $# -ge 2 ]] || die "--device needs a serial"; DEVICE="$2"; shift 2 ;;
    --device=*) DEVICE="${1#*=}"; shift ;;
    --package) [[ $# -ge 2 ]] || die "--package needs a package id"; PKG="$2"; shift 2 ;;
    --package=*) PKG="${1#*=}"; shift ;;
    --out) [[ $# -ge 2 ]] || die "--out needs a directory"; OUT_DIR="$2"; shift 2 ;;
    --out=*) OUT_DIR="${1#*=}"; shift ;;
    --downs) [[ $# -ge 2 ]] || die "--downs needs a number"; DOWNS="$2"; shift 2 ;;
    --enter-downs) [[ $# -ge 2 ]] || die "--enter-downs needs a number"; ENTER_DOWNS="$2"; shift 2 ;;
    --capture-every) [[ $# -ge 2 ]] || die "--capture-every needs a number"; CAPTURE_EVERY="$2"; shift 2 ;;
    --hold-down) [[ $# -ge 2 ]] || die "--hold-down needs seconds"; HOLD_DOWN="$2"; shift 2 ;;
    --hold-interval-ms) [[ $# -ge 2 ]] || die "--hold-interval-ms needs milliseconds"; HOLD_INTERVAL_MS="$2"; shift 2 ;;
    --open-with) [[ $# -ge 2 ]] || die "--open-with needs menu|longpress"; OPEN_WITH="$2"; shift 2 ;;
    --force-visualizer) FORCE_VISUALIZER=1; shift ;;
    --no-force-visualizer) FORCE_VISUALIZER=0; shift ;;
    --menu-wait) [[ $# -ge 2 ]] || die "--menu-wait needs seconds"; MENU_WAIT="$2"; shift 2 ;;
    --settle) [[ $# -ge 2 ]] || die "--settle needs seconds"; SETTLE="$2"; shift 2 ;;
    --key-delay) [[ $# -ge 2 ]] || die "--key-delay needs seconds"; KEY_DELAY="$2"; shift 2 ;;
    --post-launch-wait) [[ $# -ge 2 ]] || die "--post-launch-wait needs seconds"; POST_LAUNCH_WAIT="$2"; shift 2 ;;
    --press-ok) PRESS_OK=1; shift ;;
    --no-close) NO_CLOSE=1; shift ;;
    --) shift; break ;;
    -*) die "unknown option: $1 (see --help)" ;;
    *)
      if [[ -z "$APK" ]]; then APK="$1"; else die "unexpected argument: $1"; fi
      shift ;;
  esac
done
if [[ $# -gt 0 ]]; then
  if [[ -z "$APK" && $# -eq 1 ]]; then APK="$1"; else die "unexpected argument(s): $*"; fi
fi

case "$OPEN_WITH" in menu|longpress) ;; *) die "--open-with must be menu or longpress" ;; esac
for n in DOWNS ENTER_DOWNS CAPTURE_EVERY HOLD_INTERVAL_MS SETTLE; do
  [[ "${!n}" =~ ^[0-9]+$ ]] || die "$n must be a non-negative integer (got ${!n})"
done
[[ "$CAPTURE_EVERY" -ge 1 ]] || die "--capture-every must be >= 1"
[[ "$DOWNS" -ge 0 ]] || die "--downs must be >= 0"

command -v adb >/dev/null 2>&1 || die "adb not found on PATH"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [[ -z "$OUT_DIR" ]]; then
  OUT_DIR="$SCRIPT_DIR/out/$(date +%Y%m%d-%H%M%S)"
fi
mkdir -p "$OUT_DIR" || die "cannot create output dir $OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"
SUMMARY="$OUT_DIR/summary.txt"
: > "$SUMMARY"

log() { printf '%s\n' "$*" | tee -a "$SUMMARY"; }
say()  { printf '%s\n' "$*"; }

ADB=(adb -s "$DEVICE")

# ---- 1. connect + device check ---------------------------------------------
say "== Device =="
connect_out="$(adb connect "$DEVICE" 2>&1 || true)"
say "adb connect $DEVICE: ${connect_out:-<no output>}"
adb devices -l > "$OUT_DIR/adb-devices.txt" 2>&1 || true
device_state="$(adb devices | awk -v d="$DEVICE" 'NR>1 && $1==d {print $2; exit}')"
if [[ "$device_state" != "device" ]]; then
  say "adb devices:"
  cat "$OUT_DIR/adb-devices.txt" || true
  log "device: $DEVICE state=${device_state:-absent}"
  log "overall: FAIL (device not connected/authorized)"
  printf 'SUMMARY: FAIL (device %s state=%s)\n' "$DEVICE" "${device_state:-absent}" >&2
  exit 1
fi
say "device state: device"
log "device: $DEVICE (connected)"
log "out: $OUT_DIR"

# ---- 2. install (only if APK given and not --no-install) --------------------
install_result="skipped (no APK given)"
if [[ -n "$APK" && "$NO_INSTALL" -eq 0 ]]; then
  [[ -f "$APK" ]] || die "APK not found: $APK"
  say "== Install =="
  say "installing: $APK"
  inst_out="$(timeout 300 adb -s "$DEVICE" install -r "$APK" 2>&1)"
  inst_rc=$?
  printf '%s\n' "$inst_out" | tee "$OUT_DIR/install.txt"
  if [[ $inst_rc -ne 0 ]] || ! printf '%s\n' "$inst_out" | grep -q '^Success'; then
    log "install: FAIL (rc=$inst_rc)"
    if printf '%s\n' "$inst_out" | grep -q 'INSTALL_FAILED_UPDATE_INCOMPATIBLE'; then
      say "INSTALL_FAILED_UPDATE_INCOMPATIBLE — signature mismatch or downgrade. NOT uninstalling (would lose the MA player identity). Stopping."
    else
      say "Install failed. NOT uninstalling; stopping."
    fi
    log "overall: FAIL (install)"
    exit 1
  fi
  install_result="OK (adb install -r)"
elif [[ "$NO_INSTALL" -eq 1 ]]; then
  install_result="skipped (--no-install)"
fi
log "install: $install_result"

# ---- package info -----------------------------------------------------------
pkg_info="$(adb -s "$DEVICE" shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | grep -E 'versionCode|versionName|lastUpdateTime' | head -5)"
printf '%s\n' "$pkg_info" > "$OUT_DIR/package-info.txt"
say "== Package =="
say "${pkg_info:-<no package info found>}"
log "package: ${pkg_info//$'\n'/; }"

# ---- 3. launch --------------------------------------------------------------
say "== Launch =="
adb -s "$DEVICE" logcat -c >/dev/null 2>&1 || true
monkey_out="$(adb -s "$DEVICE" shell monkey -p "$PKG" -c android.intent.category.LEANBACK_LAUNCHER 1 2>&1 || true)"
printf '%s\n' "$monkey_out" > "$OUT_DIR/monkey.txt"
say "monkey launch: $(printf '%s\n' "$monkey_out" | grep -E 'Events injected|No activities|monkey aborted' | tail -1)"

fg_ok=0
deadline=$((SECONDS + SETTLE))
while (( SECONDS < deadline )); do
  svc="$(adb -s "$DEVICE" shell dumpsys activity services "$PKG" 2>/dev/null | tr -d '\r')"
  if printf '%s\n' "$svc" | grep -q 'isForeground=true'; then fg_ok=1; break; fi
  sleep 1
done
if [[ "$fg_ok" -ne 1 ]]; then
  say "WARN: PlaybackService isForeground=true not seen within ${SETTLE}s"
else
  say "PlaybackService isForeground=true"
fi
sleep "$POST_LAUNCH_WAIT"

if [[ "$FORCE_VISUALIZER" -eq 1 ]]; then
  # Documented headless/CI hook in MainActivity (consumeDisplayModeExtra):
  # SINGLE_TOP re-activation calls onNewIntent -> persists DisplayMode.VISUALIZER.
  adb -s "$DEVICE" shell am start -f 0x20000000 -n "$PKG/$ACTIVITY" --es displayMode VISUALIZER >/dev/null 2>&1 || true
  sleep 1.5
fi

# ---- screenshot helper ------------------------------------------------------
SHOT_IDX=0
BAD_SHOTS=0
shot() {
  local label="$1"
  local fname f magic
  fname="$(printf 'step-%02d-%s.png' "$SHOT_IDX" "$label")"
  SHOT_IDX=$((SHOT_IDX + 1))
  f="$OUT_DIR/$fname"
  if ! adb -s "$DEVICE" exec-out screencap -p > "$f" 2>/dev/null || [[ ! -s "$f" ]]; then
    adb -s "$DEVICE" shell screencap -p /data/local/tmp/spinviz-qa.png >/dev/null 2>&1 || true
    adb -s "$DEVICE" pull /data/local/tmp/spinviz-qa.png "$f" >/dev/null 2>&1 || true
    adb -s "$DEVICE" shell rm -f /data/local/tmp/spinviz-qa.png >/dev/null 2>&1 || true
  fi
  magic="$(head -c 4 "$f" 2>/dev/null | od -An -tx1 2>/dev/null | tr -d ' \n')"
  if [[ "$magic" != "89504e47" ]]; then
    BAD_SHOTS=$((BAD_SHOTS + 1))
    say "  [shot] $fname: WARN not a PNG (magic=${magic:-empty})"
  else
    say "  [shot] $fname ($(wc -c < "$f" | tr -d ' ') bytes)"
  fi
}

send_key() {
  local key="$1"
  adb -s "$DEVICE" shell input keyevent "$key" >/dev/null 2>&1 || true
}

# ---- 4. drive the Vibe Browser ---------------------------------------------
say "== Drive Vibe Browser (open-with=$OPEN_WITH, enter-downs=$ENTER_DOWNS, downs=$DOWNS) =="
if [[ "$OPEN_WITH" == "menu" ]]; then
  send_key KEYCODE_MENU
else
  adb -s "$DEVICE" shell input keyevent --longpress KEYCODE_DPAD_CENTER >/dev/null 2>&1 || true
fi
sleep "$MENU_WAIT"
shot "browser-open"

for ((i = 1; i <= ENTER_DOWNS; i++)); do
  send_key KEYCODE_DPAD_DOWN
  sleep "$KEY_DELAY"
done
shot "preset-row"

if [[ "$PRESS_OK" -eq 1 ]]; then
  say "short OK on initial preset row (logs Jumped to preset)"
  send_key KEYCODE_DPAD_CENTER
  sleep 2
fi

HOLD_KEYS=0
for ((i = 1; i <= DOWNS; i++)); do
  send_key KEYCODE_DPAD_DOWN
  sleep "$KEY_DELAY"
  if (( i % CAPTURE_EVERY == 0 || i == DOWNS )); then
    shot "down-$(printf '%02d' "$i")"
  fi
done

if awk -v s="$HOLD_DOWN" 'BEGIN { exit !(s + 0 > 0) }'; then
  hold_sleep="$(awk -v ms="$HOLD_INTERVAL_MS" 'BEGIN { printf "%.3f", ms / 1000 }')"
  HOLD_KEYS="$(awk -v s="$HOLD_DOWN" -v ms="$HOLD_INTERVAL_MS" 'BEGIN { c = int(s * 1000 / ms); if (c < 1) c = 1; print c }')"
  say "hold-down: ${HOLD_DOWN}s = ${HOLD_KEYS} repeated KEYCODE_DPAD_DOWN keyevents (${HOLD_INTERVAL_MS}ms apart)"
  shot "before-hold-down"
  for ((i = 1; i <= HOLD_KEYS; i++)); do
    send_key KEYCODE_DPAD_DOWN
    sleep "$hold_sleep"
  done
  sleep 0.5
  shot "after-hold-down"
fi

if [[ "$PRESS_OK" -eq 1 ]]; then
  say "short OK on scrolled preset row (logs Jumped to preset)"
  send_key KEYCODE_DPAD_CENTER
  sleep 2
  shot "after-ok"
fi

# ---- 5. close browser + collect logcat -------------------------------------
if [[ "$NO_CLOSE" -eq 0 ]]; then
  send_key KEYCODE_BACK
  sleep 1
fi

adb -s "$DEVICE" logcat -d -v time > "$OUT_DIR/logcat.txt" 2>&1 || true
grep -Ei 'VibeBrowser|browserPreset|Vibe browser|browser|scroll|Jumped to preset|Display mode|handleKeyDown|PlaybackService|SendspinClient|FATAL EXCEPTION|Process: co\.ecohash|Uncaught exception on thread' \
  "$OUT_DIR/logcat.txt" > "$OUT_DIR/logcat-relevant.txt" 2>/dev/null || true

adb devices -l > "$OUT_DIR/adb-devices-after.txt" 2>&1 || true

# Final device checks
pid_final="$(adb -s "$DEVICE" shell pidof "$PKG" 2>/dev/null | tr -d '\r\n')"
svc_final="$(adb -s "$DEVICE" shell dumpsys activity services "$PKG" 2>/dev/null | tr -d '\r')"
fg_final=0
if printf '%s\n' "$svc_final" | grep -q 'isForeground=true'; then fg_final=1; fi

# ---- 6. screenshots + log evidence analysis ---------------------------------
shopt -s nullglob
shots=("$OUT_DIR"/step-*.png)
shopt -u nullglob
shot_count=${#shots[@]}
unique_hashes=0
if (( shot_count > 0 )); then
  unique_hashes="$(sha256sum "${shots[@]}" 2>/dev/null | awk '{print $1}' | sort -u | wc -l | tr -d ' ')"
fi

DIFF_TXT="$OUT_DIR/screenshot-diff.txt"
python3 - "$OUT_DIR" > "$DIFF_TXT" 2>/dev/null <<'PY' || true
import sys, os, glob, hashlib
out = sys.argv[1]
paths = sorted(glob.glob(os.path.join(out, 'step-*.png')))
print(f"files={len(paths)}")
try:
    from PIL import Image, ImageChops, ImageStat
except Exception as e:
    print(f"pil=missing ({e})")
    sys.exit(0)

def sha(p):
    with open(p, 'rb') as f:
        return hashlib.sha256(f.read()).hexdigest()

pairs = 0; differing = 0; panel_diff = 0; min_mean = None; max_mean = None
prev = None; prev_p = None; prev_digest = None
for p in paths:
    try:
        im = Image.open(p).convert('RGB')
    except Exception as e:
        print(f"unreadable={os.path.basename(p)}")
        prev = None; prev_p = None; prev_digest = None
        continue
    d = sha(p)
    if prev is not None:
        pairs += 1
        if d != prev_digest:
            differing += 1
        w, h = im.size
        # Left 45% of the frame: the Vibe Browser panel region.
        box = (0, 0, max(1, int(w * 0.45)), h)
        diff = ImageChops.difference(prev.crop(box), im.crop(box))
        mean = sum(ImageStat.Stat(diff).mean) / 3.0
        if mean > 0.001:
            panel_diff += 1
        min_mean = mean if min_mean is None else min(min_mean, mean)
        max_mean = mean if max_mean is None else max(max_mean, mean)
    prev = im; prev_p = p; prev_digest = d
print(f"pairs={pairs}")
print(f"adjacent_differing_sha={differing}")
print(f"panel_crop_pairs_differing={panel_diff}")
print("panel_crop_mean_diff_min=" + ("n/a" if min_mean is None else f"{min_mean:.3f}"))
print("panel_crop_mean_diff_max=" + ("n/a" if max_mean is None else f"{max_mean:.3f}"))
PY

adjacent_differing=0
panel_pairs_differing=0
panel_diff_min="n/a"; panel_diff_max="n/a"
if [[ -f "$DIFF_TXT" ]]; then
  adjacent_differing="$(awk -F= '$1=="adjacent_differing_sha"{print $2}' "$DIFF_TXT" | head -1)"
  panel_pairs_differing="$(awk -F= '$1=="panel_crop_pairs_differing"{print $2}' "$DIFF_TXT" | head -1)"
  panel_diff_min="$(awk -F= '$1=="panel_crop_mean_diff_min"{print $2}' "$DIFF_TXT" | head -1)"
  panel_diff_max="$(awk -F= '$1=="panel_crop_mean_diff_max"{print $2}' "$DIFF_TXT" | head -1)"
fi
: "${adjacent_differing:=0}"
: "${panel_pairs_differing:=0}"

browser_opened="$(grep -Eic 'Vibe browser opened|browser opened|VIBE BROWSER' "$OUT_DIR/logcat.txt" 2>/dev/null || true)"
: "${browser_opened:=0}"
browser_closed="$(grep -Eic 'Vibe browser closed' "$OUT_DIR/logcat.txt" 2>/dev/null || true)"
: "${browser_closed:=0}"
photos_or_ambient="$(grep -Eic 'Photos menu opened|Ambient menu opened' "$OUT_DIR/logcat.txt" 2>/dev/null || true)"
: "${photos_or_ambient:=0}"
key_down_logged="$(grep -Eic 'handleKeyDown.*KEYCODE_DPAD_DOWN' "$OUT_DIR/logcat.txt" 2>/dev/null || true)"
: "${key_down_logged:=0}"
jumped_unique="$(grep -oE '(Jumped to preset|Play preset): [^[:cntrl:]]+' "$OUT_DIR/logcat.txt" 2>/dev/null | sed -E 's/^(Jumped to preset|Play preset): //' | sort -u | wc -l | tr -d ' ' || true)"
: "${jumped_unique:=0}"
fatal_app="$(grep -Ec 'Process: co\.ecohash\.spinviz\.tv|Uncaught exception on thread' "$OUT_DIR/logcat.txt" 2>/dev/null || true)"
: "${fatal_app:=0}"
fatal_other="$(grep -c 'FATAL EXCEPTION' "$OUT_DIR/logcat.txt" 2>/dev/null || true)"
: "${fatal_other:=0}"

# ---- 7. pass/fail summary ---------------------------------------------------
pass_list=0
fail_list=0
chk() {
  local label="$1" ok="$2" detail="${3:-}"
  if [[ "$ok" == "1" ]]; then
    printf '  PASS  %s%s\n' "$label" "${detail:+ — $detail}"
    pass_list=$((pass_list + 1))
  else
    printf '  FAIL  %s%s\n' "$label" "${detail:+ — $detail}"
    fail_list=$((fail_list + 1))
  fi
}

say ""
say "== Summary =="
{
  echo "device: $DEVICE"
  echo "install: $install_result"
  echo "package: ${pkg_info//$'\n'/; }"
  echo "screenshots: $shot_count (bad=$BAD_SHOTS) -> $OUT_DIR"
} | tee -a "$SUMMARY"

# Device connected (we got here only when connected) - always pass.
chk "device connected" 1 "$DEVICE"
if [[ -n "$APK" && "$NO_INSTALL" -eq 0 ]]; then
  chk "install -r succeeded" 1 "$install_result"
fi
chk "process alive (pidof)" "$([[ -n "$pid_final" ]] && echo 1 || echo 0)" "pid=${pid_final:-none}"
chk "PlaybackService foreground" "$([[ "$fg_ok" -eq 1 && "$fg_final" -eq 1 ]] && echo 1 || echo 0)" "launch=$fg_ok final=$fg_final"
chk "Vibe Browser opened (log line)" "$([[ "$browser_opened" -ge 1 ]] && echo 1 || echo 0)" "matches=$browser_opened photos/ambient=$photos_or_ambient"
chk "no FATAL EXCEPTION in SpinViz" "$([[ "$fatal_app" -eq 0 ]] && echo 1 || echo 0)" "app_fatal=$fatal_app (other-process FATAL lines ignored: $fatal_other)"
chk "screenshots captured" "$([[ "$shot_count" -ge 2 && "$BAD_SHOTS" -eq 0 ]] && echo 1 || echo 0)" "count=$shot_count bad=$BAD_SHOTS"
chk "screenshots differ across steps" "$([[ "$unique_hashes" -ge 2 && "$adjacent_differing" -ge 1 ]] && echo 1 || echo 0)" \
    "unique_hashes=$unique_hashes/$shot_count adjacent_differing=$adjacent_differing panel_crop_pairs_differing=$panel_pairs_differing panel_diff_mean=${panel_diff_min}..${panel_diff_max}"

say ""
say "Extra evidence (not pass/fail):"
say "  browser_closed_log_lines=$browser_closed"
say "  key_down_logged=$key_down_logged (debug builds only; release logs INFO+)"
if [[ "$PRESS_OK" -eq 1 ]]; then
  say "  distinct 'Jumped to preset' / 'Play preset' names=$jumped_unique (--press-ok; >=2 proves focus moved)"
fi
say "  hold_down_keys_sent=$HOLD_KEYS"
say "  logcat: $OUT_DIR/logcat.txt (filtered: logcat-relevant.txt)"
say "  screenshots: $OUT_DIR/step-*.png; diff: $OUT_DIR/screenshot-diff.txt"
say "  note: no OCR — review screenshots at 10-ft for layout/focus; background visuals animate."

overall="PASS"
if (( fail_list > 0 )); then overall="FAIL"; fi
say ""
say "overall: $overall ($pass_list passed, $fail_list failed)"
{
  echo "checks_passed: $pass_list"
  echo "checks_failed: $fail_list"
  echo "overall: $overall"
} >> "$SUMMARY"

[[ "$overall" == "PASS" ]] || exit 1
exit 0
