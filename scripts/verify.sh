#!/bin/bash
#
# SpinViz verify.sh — compilation + lint + project convention checks
#
# Adapted from the companion app/scripts/verify.sh (same Kotlin/Compose/Gradle stack
# with different conventions). Catches real bugs via gradlew when Java is
# available; otherwise falls back to grep-based convention checks so the
# builder gate (coder-gpu-rig-small) can still run.
#
# No set -e: grep returns 1 on no match, which is fine.
#

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
ANDROID_DIR="$PROJECT_DIR/android-tv"
SRC_DIR="app/src/main/java"   # SpinViz android-tv uses java/ not kotlin/

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m'

ERRORS=0
WARNINGS=0

pass() { echo -e "${GREEN}[PASS]${NC} $1"; }
warn() { echo -e "${YELLOW}[WARN]${NC} $1"; WARNINGS=$((WARNINGS + 1)); }
fail() { echo -e "${RED}[FAIL]${NC} $1"; ERRORS=$((ERRORS + 1)); }
info() { echo -e "${BLUE}[INFO]${NC} $1"; }

echo "========================================"
echo "SpinViz Verify"
echo "========================================"
echo ""

if [ ! -d "$ANDROID_DIR" ]; then
  fail "android-tv directory not found at $ANDROID_DIR"
  exit 1
fi

cd "$ANDROID_DIR"

# ------------------------------------------
# 1. Compilation (primary — catches type errors, missing imports)
# ------------------------------------------
HAS_JAVA=false
if command -v java &>/dev/null || [ -n "$JAVA_HOME" ]; then
    HAS_JAVA=true
fi

# Gradle also needs the Android SDK. Without it gradlew dies on "SDK location
# not found" — an ENVIRONMENT problem, not a code defect — so we must NOT report
# it as a verify FAIL. Gate on the SDK too and fall back to grep-only (this is
# exactly the builder-gate case: coder-gpu-rig-small has neither Java nor SDK).
HAS_SDK=false
if [ -n "$ANDROID_HOME" ] || [ -n "$ANDROID_SDK_ROOT" ] || grep -qs '^sdk\.dir=' local.properties; then
    HAS_SDK=true
fi

if $HAS_JAVA && $HAS_SDK && [ -x "./gradlew" ]; then
    info "Running compileDebugKotlin..."
    if ./gradlew compileDebugKotlin --no-daemon --quiet 2>/tmp/verify-compile.log; then
        pass "compileDebugKotlin succeeded"
    else
        fail "compileDebugKotlin failed"
        tail -30 /tmp/verify-compile.log
    fi
else
    info "Java+SDK+gradlew not all present — skipping gradle compile, running grep-only convention checks"
fi

echo ""

# ------------------------------------------
# 2. Project convention checks (grep-based, things lint won't know)
# ------------------------------------------
info "Checking project conventions..."

# 2a. android.util.Log usage — SpinViz uses common-logging/LokiLogger
LOG_HITS=$(grep -rn "android\.util\.Log\." "$SRC_DIR" --include="*.kt" --include="*.java" 2>/dev/null \
    | grep -v "isLoggable" | grep -v "^.*import" | grep -v "//.*Log\." || true)
if [ -n "$LOG_HITS" ]; then
    fail "android.util.Log usage found (use LokiLogger from common-logging instead):"
    echo "$LOG_HITS" | head -10
else
    pass "No android.util.Log usage"
fi

# 2b. runBlocking — blocks Android main thread; coroutines required
RB_HITS=$(grep -rn "runBlocking" "$SRC_DIR" --include="*.kt" 2>/dev/null \
    | grep -v "^.*//.*" | grep -v "import" || true)
if [ -n "$RB_HITS" ]; then
    fail "runBlocking found (blocks Android main/coroutine threads):"
    echo "$RB_HITS" | head -10
else
    pass "No runBlocking usage"
fi

# 2c. !! count — warning if excessive (SpinViz uses Kotlin null-safety + Compose state)
BANG_COUNT=$(grep -rc '!!' "$SRC_DIR" --include="*.kt" 2>/dev/null \
    | awk -F: '{s+=$2} END {print s+0}')
if [ "$BANG_COUNT" -gt 30 ]; then
    warn "Found $BANG_COUNT !! operators — consider reducing forced unwraps"
else
    pass "!! usage reasonable ($BANG_COUNT found)"
fi

# 2d. collectAsState inside setContent — known recomposition trap per LESSONS.md
# (causes constant recomposition; use polling pattern instead)
COLLECT_HITS=$(grep -rn "setContent {" "$SRC_DIR" --include="*.kt" -A 10 2>/dev/null \
    | grep -B 2 "collectAsState" | grep -v "^--" || true)
if [ -n "$COLLECT_HITS" ]; then
    warn "collectAsState found inside setContent — known recomposition trap (see SpinViz LESSONS.md)"
    echo "$COLLECT_HITS" | head -10
fi

# 2e. RENDERMODE_CONTINUOUSLY check — known flicker on Mali GPUs
RENDERMODE_HITS=$(grep -rn "RENDERMODE_CONTINUOUSLY" "$SRC_DIR" --include="*.kt" 2>/dev/null \
    | grep -v "^.*//.*" || true)
if [ -n "$RENDERMODE_HITS" ]; then
    info "RENDERMODE_CONTINUOUSLY usage (verify on Sony BRAVIA Mali G52 if rendering changes):"
    echo "$RENDERMODE_HITS" | head -5
fi

# ------------------------------------------
# 3. Staged file guard — bot shouldn't touch native libs or build artifacts
# ------------------------------------------
JUNK=$(git diff --cached --name-only 2>/dev/null \
    | grep -E "(\.so$|\.a$|\.gradle-cache/|build/outputs/|\.apk$|\.aab$)" || true)
if [ -n "$JUNK" ]; then
    fail "Staged files include build artifacts / native libs (bot should never touch these):"
    echo "$JUNK" | head -10
else
    pass "No build-artifact files staged"
fi

# ------------------------------------------
# Summary
# ------------------------------------------
echo ""
echo "========================================"
echo -e "Errors: ${RED}$ERRORS${NC}  Warnings: ${YELLOW}$WARNINGS${NC}"
echo "========================================"

if [ "$ERRORS" -gt 0 ]; then
    exit 1
fi
exit 0
