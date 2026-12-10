#!/usr/bin/env bash
# Adopt a published flag model: the operator's decision, never run on your own. Steps 1 to 3 of the swap; the
# on-device parity constants (step 4) are edited by hand from the printed values.
# Usage: scripts/flag/swap-pin.sh NEW_MODEL.tflite
#   1. checks models/flag/<sha8>/flag_lite0_int8.tflite in the bucket is byte-identical to NEW_MODEL (r2api.py get)
#   2. sets belllap.flagModel.sha256 in gradle.properties and copies the model to vision/android/model/
#   3. builds :vision:android:assembleDebug (the build checks the sha) and prints parity.py for the new model
# Needs FIXTURES_CF_ACCOUNT as r2api.py does. Run parity.py on the OLD model first (see the skill).
set -euo pipefail
cd "$(dirname "$0")/../.."
new=$1
sha=$(sha256sum "$new" | cut -d' ' -f1)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
python3 scripts/fixtures/r2api.py get "models/flag/${sha:0:8}/flag_lite0_int8.tflite" "$tmp/m.tflite"
[ "$(sha256sum "$tmp/m.tflite" | cut -d' ' -f1)" = "$sha" ] || { echo "bucket object differs from $new" >&2; exit 1; }
sed -i "s/^belllap.flagModel.sha256=.*/belllap.flagModel.sha256=$sha/" gradle.properties
mkdir -p vision/android/model
cp "$new" vision/android/model/flag_lite0_int8.tflite
./gradlew :vision:android:assembleDebug -q
ml/flag/build/venv-litert/bin/python ml/flag/parity.py "$new"
echo "pin now $sha. Update the constants in LiteRtFlagModelOnDeviceTest.kt, then docs/PLAN.md (F35)."
