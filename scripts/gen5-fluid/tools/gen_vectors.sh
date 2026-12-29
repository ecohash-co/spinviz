#!/usr/bin/env bash
# gen_vectors.sh — regenerate BOTH golden vector files from the CANONICAL
# C++ conductor, harness/fluid_conductor.h. That header is the conductor the
# gpu-rig rig scores (fluid_gate.cpp #includes it), so the goldens can never
# drift from the rig implementation.
#
# Two files, two schemas, one conductor:
#   params/test_vectors.json  (tools/gen_vectors_kt.cpp) -> FluidConductorGoldenTest.kt
#   test_vectors.json         (tools/gen_vectors.cpp)    -> FluidConductorTests (Swift)
# Re-run after any conductor or params change, then re-run BOTH platform
# test suites — a stale pair shows up as a params_hash mismatch.
set -euo pipefail
cd "$(dirname "$0")"

python3 gen_params.py  # ensure fluid_params.h is fresh first

# --- Kotlin-facing goldens: params/test_vectors.json ---
g++ -O2 -I ../harness -o /tmp/fluid_gen_vectors_kt gen_vectors_kt.cpp -lm
mkdir -p ../params
/tmp/fluid_gen_vectors_kt ../params/test_vectors.json
rm -f /tmp/fluid_gen_vectors_kt

# Snapshot into the Android module's test resources so the golden test runs
# inside the builder container (which mounts only android-tv/).
TESTRES=../../../android-tv/visualizer-core/src/test/resources/gen5-fluid
if [ -d "$(dirname "$TESTRES")" ]; then
    mkdir -p "$TESTRES"
    cp ../params/test_vectors.json "$TESTRES/test_vectors.json"
    echo "OK: params/test_vectors.json regenerated (+ test-resource snapshot)"
else
    echo "OK: params/test_vectors.json regenerated (no android-tv tree here)"
fi

# --- Swift-facing goldens: test_vectors.json ---
g++ -O2 -I ../harness -o /tmp/fluid_gen_vectors gen_vectors.cpp -lm
/tmp/fluid_gen_vectors > ../test_vectors.json
rm -f /tmp/fluid_gen_vectors
echo "OK: test_vectors.json regenerated"
