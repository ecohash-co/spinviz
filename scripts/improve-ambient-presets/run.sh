#!/usr/bin/env bash
# Improve SpinViz ambient .milk presets via the homelab coder route (Qwen3.8-27B).
# Usage:
#   ./run.sh                          # all presets, sequential
#   ./run.sh "Nebula" "Rothko"        # only presets whose filename matches
# Output: improved/<name>.milk + critiques/<name>.critique.md — originals untouched.
# Sequential on purpose: the backend serves 4 prod slots; don't fan out.
set -euo pipefail
cd "$(dirname "$0")"

PRESET_DIR="../../apple-tv/SpinVizTV/presets/ambient"
LITELLM="http://localhost:4000/v1/chat/completions"
KEY="sk-litellm-homelab-2026"
mkdir -p improved critiques

shopt -s nullglob
files=("$PRESET_DIR"/*.milk)
if [[ $# -gt 0 ]]; then
  sel=()
  for f in "${files[@]}"; do for pat in "$@"; do [[ "$(basename "$f")" == *"$pat"* ]] && sel+=("$f"); done; done
  files=("${sel[@]}")
fi
echo "${#files[@]} preset(s) queued."

for f in "${files[@]}"; do
  name="$(basename "$f" .milk)"
  out="improved/$name.milk"
  [[ -s "$out" ]] && { echo "SKIP (exists): $name"; continue; }
  echo "=== $name"

  ok=0
  for attempt in 1 2; do
    [[ $attempt -eq 2 ]] && echo "  retry (attempt 2)..."
    if python3 - "$f" "$name" << 'PYEOF'
import json, re, sys, urllib.request, pathlib

src, name = sys.argv[1], sys.argv[2]
content = pathlib.Path(src).read_text()
prompt = pathlib.Path("PROMPT.md").read_text()
prompt = prompt.replace("{PRESET_NAME}", name).replace("{PRESET_CONTENT}", content)

# Thinking model: needs big max_tokens or content comes back EMPTY (2026-08-14 lesson).
body = json.dumps({
    "model": "coder",
    "messages": [{"role": "user", "content": prompt}],
    "max_tokens": 16000,
}).encode()
req = urllib.request.Request(
    "http://localhost:4000/v1/chat/completions", body,
    {"Content-Type": "application/json", "Authorization": "Bearer sk-litellm-homelab-2026"})
r = json.load(urllib.request.urlopen(req, timeout=1800))
choice = r["choices"][0]
text = choice["message"]["content"] or ""

m = re.search(r"```milk\n(.*?)```", text, re.S)
critique = text[:m.start()].strip() if m else text.strip()
pathlib.Path(f"critiques/{name}.critique.md").write_text(critique + "\n")

if not m:
    print(f"  FAIL: no ```milk block (finish_reason={choice.get('finish_reason')}) — critique saved, no file written")
    sys.exit(1)
new = m.group(1)
problems = []
if not new.startswith("MILKDROP_PRESET_VERSION"):
    problems.append("missing header")
if "comp_1=" not in new and "warp_1=" not in new:
    problems.append("no shader lines")
if choice.get("finish_reason") == "length":
    problems.append("TRUNCATED (finish_reason=length)")
warp_code = "\n".join(l.split("`",1)[1] for l in new.splitlines() if re.match(r"warp_\d+=`", l))
if "sampler_main" in warp_code and len([l for l in warp_code.splitlines() if l.strip()]) <= 5:
    problems.append("passthrough warp (no feedback pass)")
real_pf = [l for l in new.splitlines() if re.match(r"per_frame_\d+=\S", l)]
if len(real_pf) < 4:
    problems.append(f"per_frame EEL layer too thin ({len(real_pf)} non-empty lines)")
# strip empty shader/EEL lines, then RENUMBER sequentially — projectM reads
# numbered lines by incrementing index, so a gap truncates the shader.
kept = [l for l in new.splitlines()
        if not re.match(r"(warp|comp|per_frame|per_frame_init|per_pixel)_\d+=[`\\]?\s*$", l)]
counters, out_lines = {}, []
for l in kept:
    m = re.match(r"(per_frame_init|per_frame|per_pixel|warp|comp)_(\d+)=(.*)", l)
    if m:
        counters[m.group(1)] = counters.get(m.group(1), 0) + 1
        out_lines.append(f"{m.group(1)}_{counters[m.group(1)]}={m.group(3)}")
    else:
        out_lines.append(l)
new = "\n".join(out_lines) + "\n"
if problems:
    pathlib.Path(f"improved/{name}.milk.REJECTED").write_text(new)
    print(f"  FAIL: {', '.join(problems)} — wrote .REJECTED for inspection")
    sys.exit(1)

pathlib.Path(f"improved/{name}.milk").write_text(new)
u = r.get("usage", {})
print(f"  OK: {len(new)} bytes  (completion_tokens={u.get('completion_tokens')})")
PYEOF
    then ok=1; break; fi
  done
  [[ $ok -eq 0 ]] && echo "  GAVE UP on $name after 2 attempts"
done
echo "Done. Review improved/ + critiques/, then copy keepers into BOTH preset dirs (apple-tv and android-tv)."
