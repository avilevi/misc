#!/usr/bin/env bash
# Run the watch-manager test suite. No device, no network.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
export PYTHONPATH="$PWD${PYTHONPATH:+:$PYTHONPATH}"
exec python3 -m unittest discover -s tests -v "$@"
