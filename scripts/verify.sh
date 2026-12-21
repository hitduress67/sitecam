#!/usr/bin/env bash
# Fast static verification: manifest/permissions, FEATURES.md,
# version consistency, no-secrets. Runs in seconds, no SDK needed.
# CI runs this as its own job alongside the APK build.
#
#   scripts/verify.sh                  # static checks only
#   scripts/verify.sh path/to/app.apk  # + APK badging check
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

# Syntax-gate the checkers themselves first (a broken checker
# that exits 0 would silently pass everything below).
python3 -c 'import glob,sys; [compile(open(f).read(), f, "exec") for f in sorted(glob.glob("scripts/*.py"))]'
# Shell syntax gate for the build pipeline itself, and the R8
# keep rules build.sh depends on must exist and be non-empty.
bash -n build.sh scripts/verify.sh
test -s scripts/r8-keep.pro || { echo "verify: scripts/r8-keep.pro missing/empty" >&2; exit 1; }
python3 scripts/check_manifest.py
python3 scripts/check_features.py
python3 scripts/check_versions.py
python3 scripts/check_no_secrets.py
python3 scripts/check_apk.py --self-test
if [ $# -ge 1 ]; then
  python3 scripts/check_apk.py "$1"
fi
echo "verify: all checks passed"
