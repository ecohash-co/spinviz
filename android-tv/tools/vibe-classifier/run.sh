#!/bin/bash
# Vibe classifier orchestration script.
#
# First run: sets up a venv, installs Playwright + Chromium.
# Subsequent runs: reuses the venv, starts classifying.
#
# Usage:
#   ./run.sh --limit 20                 # smoke test with 20 presets
#   ./run.sh --categories ambient       # just one category
#   ./run.sh                            # the whole 9,819
#   ./run.sh --workers 8 --vision-concurrency 12   # push harder

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
VENV="${SCRIPT_DIR}/.venv"

if [[ ! -d "${VENV}" ]]; then
    echo "Creating venv at ${VENV}..."
    python3 -m venv "${VENV}"
    "${VENV}/bin/pip" install --upgrade pip
    "${VENV}/bin/pip" install -r "${SCRIPT_DIR}/requirements.txt"
    "${VENV}/bin/playwright" install chromium
fi

# Make sure the preset-eval node deps are there (convert-milk.js needs them).
PE_DIR="${SCRIPT_DIR}/../preset-eval"
if [[ ! -d "${PE_DIR}/node_modules" ]]; then
    echo "Installing preset-eval node deps..."
    (cd "${PE_DIR}" && npm install)
fi

exec "${VENV}/bin/python3" "${SCRIPT_DIR}/classify.py" "$@"
