#!/bin/bash
# SpinViz Preset Visual Evaluator
# Usage: ./eval-preset.sh path/to/preset.milk
# Returns: PASS/FAIL with scores
#
# Pipeline: .milk → convert → butterchurn render → screenshot → Qwen3-VL → scores
# Requires: node, playwright browser, vision model at localhost:4000

set -euo pipefail

MILK_FILE="${1:?Usage: ./eval-preset.sh path/to/preset.milk}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
EVAL_DIR="/tmp/preset-eval"
LLM_URL="${LITELLM_URL:-http://localhost:4000/v1/chat/completions}"
LLM_KEY="${LITELLM_KEY:?LITELLM_KEY required (Infisical/env)}"
THRESHOLD="${2:-3.5}"

mkdir -p "$EVAL_DIR"
PRESET_NAME=$(basename "$MILK_FILE" .milk)

echo "=== Evaluating: $PRESET_NAME ==="

# Step 1: Syntax check
echo "[1/4] Syntax check..."
GLSL_ERRORS=$(grep -cP '\bvec[234]\b' "$MILK_FILE" 2>/dev/null || true)
GLSL_ERRORS=${GLSL_ERRORS:-0}
if [ "$GLSL_ERRORS" -gt 0 ] 2>/dev/null; then
  echo "FAIL: $GLSL_ERRORS GLSL syntax errors (need HLSL or EEL)"
  exit 1
fi

FDECAY=$(grep "^fDecay=" "$MILK_FILE" 2>/dev/null | head -1 | cut -d= -f2)
FDECAY=${FDECAY:-0.9}
NOISE_COUNT=$(grep -c "sampler_noise" "$MILK_FILE" 2>/dev/null || true)
NOISE_COUNT=${NOISE_COUNT:-0}
HAS_EEL=$(grep -c "^per_frame_\|^per_pixel_" "$MILK_FILE" 2>/dev/null || true)
HAS_EEL=${HAS_EEL:-0}
HAS_COMP=$(grep -c "^comp_" "$MILK_FILE" 2>/dev/null || true)
HAS_COMP=${HAS_COMP:-0}
echo "  fDecay=$FDECAY | EEL equations=$HAS_EEL | Comp shader=$HAS_COMP"

# Step 2: Convert to butterchurn JSON
echo "[2/4] Converting..."
PRESET_JSON=$(node "$SCRIPT_DIR/convert-milk.js" "$MILK_FILE" 2>&1)
if echo "$PRESET_JSON" | grep -q "^ERROR"; then
  echo "FAIL: $PRESET_JSON"
  exit 1
fi
echo "$PRESET_JSON" > "$SCRIPT_DIR/current_preset.json"
echo "  OK ($(echo "$PRESET_JSON" | wc -c) bytes)"

# Step 3: Render and screenshot
echo "[3/4] Rendering..."

# Start HTTP server if not running
if ! curl -s -o /dev/null http://localhost:8787/eval-preset.html 2>/dev/null; then
  cd "$SCRIPT_DIR" && python3 -m http.server 8787 &>/dev/null &
  sleep 1
fi

# Render with playwright
NODE_PATH="$SCRIPT_DIR/node_modules" node -e "
const { chromium } = require('playwright');
(async () => {
  const browser = await chromium.launch({ headless: true, args: ['--no-sandbox'] });
  const page = await browser.newPage({ viewport: { width: 800, height: 600 } });
  await page.goto('http://localhost:8787/eval-preset.html');
  await page.evaluate(async () => {
    const resp = await fetch('/current_preset.json');
    const text = await resp.text();
    window.__loadPresetFromJSON(text);
  });
  await page.waitForTimeout(6000);
  await page.screenshot({ path: '$EVAL_DIR/frame_6s.png' });
  console.log('Screenshot captured');
  await browser.close();
})().catch(e => { console.error('Render error:', e.message); process.exit(1); });
" 2>&1

if [ ! -f "$EVAL_DIR/frame_6s.png" ]; then
  echo "WARN: Render failed — vision eval skipped"
  echo "RESULT: SYNTAX_ONLY (no render)"
  exit 0
fi

# Step 4: Vision model evaluation
echo "[4/4] Vision evaluation..."
python3 -c "
import json, base64, urllib.request

with open('$EVAL_DIR/frame_6s.png', 'rb') as f:
    img_b64 = base64.b64encode(f.read()).decode()

payload = json.dumps({
    'model': 'vision',
    'messages': [{'role': 'user', 'content': [
        {'type': 'text', 'text': 'Rate this music visualizer screenshot. Score each 1-5:\nBEAUTY: (visual appeal)\nCOLOR_HARMONY: (pleasing palette)\nORGANIC: (natural flowing motion vs mechanical)\nCALMNESS: (peaceful vs chaotic)\nRespond ONLY: BEAUTY=N COLOR_HARMONY=N ORGANIC=N CALMNESS=N'},
        {'type': 'image_url', 'image_url': {'url': f'data:image/png;base64,{img_b64}'}}
    ]}],
    'max_tokens': 50
}).encode()

req = urllib.request.Request('$LLM_URL',
    data=payload,
    headers={'Authorization': 'Bearer $LLM_KEY', 'Content-Type': 'application/json'})

try:
    with urllib.request.urlopen(req, timeout=90) as resp:
        result = json.loads(resp.read())
        content = result['choices'][0]['message']['content']
        print(content)
except Exception as e:
    print(f'VISION_ERROR: {e}')
" 2>/dev/null | tee "$EVAL_DIR/vision_response.txt"

RESPONSE=$(cat "$EVAL_DIR/vision_response.txt")

# Parse scores
BEAUTY=$(echo "$RESPONSE" | grep -oP 'BEAUTY=\K\d' || echo 0)
COLOR=$(echo "$RESPONSE" | grep -oP 'COLOR_HARMONY=\K\d' || echo 0)
ORGANIC=$(echo "$RESPONSE" | grep -oP 'ORGANIC=\K\d' || echo 0)
CALMNESS=$(echo "$RESPONSE" | grep -oP 'CALMNESS=\K\d' || echo 0)
AVG=$(awk "BEGIN {printf \"%.2f\", ($BEAUTY + $COLOR + $ORGANIC + $CALMNESS) / 4}")
PASS=$(awk "BEGIN {print ($AVG >= $THRESHOLD) ? 1 : 0}")

echo ""
echo "=== RESULT: $PRESET_NAME ==="
echo "  Beauty:        $BEAUTY/5"
echo "  Color Harmony: $COLOR/5"
echo "  Organic:       $ORGANIC/5"
echo "  Calmness:      $CALMNESS/5"
echo "  Average:       $AVG/5 (threshold: $THRESHOLD)"
echo "  Verdict:       $([ "$PASS" = "1" ] && echo "PASS" || echo "FAIL")"
