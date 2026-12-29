#!/bin/bash
# SpinViz Preset Visual Evaluator
# Usage: ./evaluate.sh path/to/preset.milk
# Returns: JSON with scores from vision model
#
# Pipeline: .milk → convert → butterchurn render → screenshot → Qwen3-VL → scores

set -euo pipefail

MILK_FILE="$1"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SCREENSHOT_DIR="/tmp/preset-eval"
LLM_URL="${LITELLM_URL:-http://localhost:4000/v1/chat/completions}"
LLM_KEY="${LITELLM_KEY:?LITELLM_KEY required (Infisical/env)}"

mkdir -p "$SCREENSHOT_DIR"

PRESET_NAME=$(basename "$MILK_FILE" .milk)
echo "Evaluating: $PRESET_NAME"

# Step 1: Verify syntax (deterministic checks)
echo "Step 1: Syntax check..."
GLSL_ERRORS=$(grep -cP '\bvec[234]\b' "$MILK_FILE" || true)
if [ "$GLSL_ERRORS" -gt 0 ]; then
  echo "FAIL: $GLSL_ERRORS GLSL syntax errors (vec2/vec3/vec4 — need float2/float3/float4)"
  echo '{"pass": false, "reason": "GLSL syntax in HLSL preset", "glsl_errors": '$GLSL_ERRORS'}'
  exit 1
fi

FDECAY=$(grep "^fDecay=" "$MILK_FILE" | head -1 | cut -d= -f2)
if [ -n "$FDECAY" ]; then
  DECAY_OK=$(echo "$FDECAY" | awk '{print ($1 >= 0.5 && $1 <= 0.85) ? "yes" : "no"}')
  if [ "$DECAY_OK" = "no" ]; then
    echo "WARN: fDecay=$FDECAY outside ambient range (0.5-0.85)"
  fi
fi

NOISE_COUNT=$(grep -c "sampler_noise" "$MILK_FILE" || true)
if [ "$NOISE_COUNT" -lt 2 ]; then
  echo "WARN: Only $NOISE_COUNT noise texture lookups (recommend ≥3 for organic visuals)"
fi

echo "  Syntax: OK | fDecay: $FDECAY | Noise lookups: $NOISE_COUNT"

# Step 2: Convert .milk to butterchurn JSON
echo "Step 2: Converting to butterchurn format..."
PRESET_JSON=$(node "$SCRIPT_DIR/convert-milk.js" "$MILK_FILE" 2>&1)
if echo "$PRESET_JSON" | grep -q "^ERROR"; then
  echo "FAIL: Conversion error — $PRESET_JSON"
  echo '{"pass": false, "reason": "conversion_failed", "detail": "'"$PRESET_JSON"'"}'
  exit 1
fi
echo "  Converted successfully"

# Step 3: Render in headless browser and capture screenshots
echo "Step 3: Rendering..."
# Write the preset JSON to a temp file for the browser to load
echo "$PRESET_JSON" > "$SCREENSHOT_DIR/current_preset.json"

# Use Playwright via the MCP tool (called from the bot/Claude)
# For standalone use, this falls back to a simple HTTP server + puppeteer approach
if command -v npx &> /dev/null; then
  node "$SCRIPT_DIR/render-and-capture.js" "$SCREENSHOT_DIR/current_preset.json" "$SCREENSHOT_DIR" 2>&1
else
  echo "WARN: No npx available, skipping render"
fi

# Step 4: Send screenshots to vision model
echo "Step 4: Vision evaluation..."
SCREENSHOTS=("$SCREENSHOT_DIR/frame_3s.png" "$SCREENSHOT_DIR/frame_6s.png" "$SCREENSHOT_DIR/frame_9s.png")

# Check if screenshots exist
if [ ! -f "${SCREENSHOTS[0]}" ]; then
  echo "WARN: No screenshots captured, skipping vision evaluation"
  echo '{"pass": "unknown", "reason": "no_screenshots", "syntax_ok": true, "fdecay": "'$FDECAY'", "noise_count": '$NOISE_COUNT'}'
  exit 0
fi

# Encode screenshot to base64 and send to vision model
SCREENSHOT_B64=$(base64 -w0 "${SCREENSHOTS[1]}")  # Use the 6-second frame

VISION_RESPONSE=$(curl -sk --max-time 60 "$LLM_URL" \
  -H "Authorization: Bearer $LLM_KEY" \
  -H "Content-Type: application/json" \
  -d "$(jq -n \
    --arg img "$SCREENSHOT_B64" \
    '{
      model: "vision",
      messages: [{
        role: "user",
        content: [
          {type: "text", text: "Rate this music visualizer screenshot. It should be a calm, beautiful ambient visualization with warm colors and organic motion. Score each 1-5:\n\nBEAUTY: (visual appeal, interesting patterns)\nCOLOR_HARMONY: (pleasing palette, warm tones preferred)\nORGANIC: (natural, flowing motion vs mechanical/repetitive)\nCALMNESS: (peaceful, not chaotic or overwhelming)\n\nRespond ONLY with scores in format: BEAUTY=N COLOR_HARMONY=N ORGANIC=N CALMNESS=N"},
          {type: "image_url", image_url: {url: ("data:image/png;base64," + $img)}}
        ]
      }],
      max_tokens: 100
    }'
  )" 2>/dev/null | jq -r '.choices[0].message.content // "VISION_ERROR"')

echo "  Vision response: $VISION_RESPONSE"

# Parse scores
BEAUTY=$(echo "$VISION_RESPONSE" | grep -oP 'BEAUTY=\K\d' || echo 0)
COLOR=$(echo "$VISION_RESPONSE" | grep -oP 'COLOR_HARMONY=\K\d' || echo 0)
ORGANIC=$(echo "$VISION_RESPONSE" | grep -oP 'ORGANIC=\K\d' || echo 0)
CALMNESS=$(echo "$VISION_RESPONSE" | grep -oP 'CALMNESS=\K\d' || echo 0)
AVG=$(echo "scale=1; ($BEAUTY + $COLOR + $ORGANIC + $CALMNESS) / 4" | bc)

PASS=$(echo "$AVG >= 3.5" | bc)

echo ""
echo "=== EVALUATION: $PRESET_NAME ==="
echo "  Beauty:       $BEAUTY/5"
echo "  Color Harmony: $COLOR/5"
echo "  Organic:      $ORGANIC/5"
echo "  Calmness:     $CALMNESS/5"
echo "  Average:      $AVG/5"
echo "  Pass:         $([ "$PASS" = "1" ] && echo "YES" || echo "NO (need ≥3.5)")"
echo ""

echo "{\"pass\": $([ "$PASS" = "1" ] && echo "true" || echo "false"), \"beauty\": $BEAUTY, \"color_harmony\": $COLOR, \"organic\": $ORGANIC, \"calmness\": $CALMNESS, \"average\": $AVG, \"fdecay\": \"$FDECAY\", \"noise_count\": $NOISE_COUNT}"
