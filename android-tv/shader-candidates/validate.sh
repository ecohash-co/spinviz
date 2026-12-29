#!/usr/bin/env bash
# GLES2 compile gate for shader candidates: validates each .glsl as an
# OpenGL ES 1.00 fragment shader (what GLES20.glCompileShader accepts).
# The app loads files without a #version line (ES 1.00 implied); glslang
# defaults version-less sources to desktop 110, so we prepend `#version 100`
# to a temp copy — same dialect the device compiler applies.
set -uo pipefail
cd "$(dirname "$0")"
fail=0
for f in *.glsl; do
  [ "$f" = "validate.sh" ] && continue
  tmp=$(mktemp /tmp/shader-XXXX.frag)
  printf '#version 100\n' > "$tmp"
  cat "$f" >> "$tmp"
  out=$(glslangValidator -S frag "$tmp" 2>&1)
  if [ $? -ne 0 ] || echo "$out" | grep -q "ERROR"; then
    echo "FAIL: $f"
    echo "$out" | grep -E "ERROR" | head -5 | sed 's/^/    /'
    fail=1
  else
    echo "OK:   $f"
  fi
  rm -f "$tmp"
done
exit $fail
