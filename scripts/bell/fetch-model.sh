#!/usr/bin/env bash
# Fetch the F50 bell head from the private fixture bucket into audio/android/model/ (gitignored): yamnet_emb.tflite
# (two-output YAMNet) and bell_head.json, each checked against its sha in gradle.properties. The :audio:android build
# packs both when present and checks the shas again. The head is trained on bell recordings that are not ours to
# publish, so it is never committed.
#
# Env: FIXTURES_S3_BUCKET, FIXTURES_S3_ENDPOINT, AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY (as scripts/fixtures/fetch.sh).
# Without them it prints SKIPPED and exits 0: the app then builds with the public yamnet.tflite and the bell-family
# rule. Set BELL_MODEL_REQUIRED=1 (release builds) to fail instead.
set -euo pipefail
cd "$(dirname "$0")/../.."
prop() { grep "^belllap.$1=" gradle.properties | cut -d= -f2-; }
head_sha=$(prop bellHead.sha256)
dir=audio/android/model
prefix="models/bell/${head_sha:0:8}"
files=("yamnet_emb.tflite:$(prop bellModel.sha256)" "bell_head.json:$head_sha")

present() { echo "$2  $dir/$1" | sha256sum -c --quiet >/dev/null 2>&1; }
missing=()
for f in "${files[@]}"; do present "${f%%:*}" "${f#*:}" || missing+=("$f"); done
if [ ${#missing[@]} -eq 0 ]; then
  echo "bell head already present ($dir)"
  exit 0
fi
if [[ -z "${FIXTURES_S3_BUCKET:-}" || -z "${FIXTURES_S3_ENDPOINT:-}" || -z "${AWS_ACCESS_KEY_ID:-}" || -z "${AWS_SECRET_ACCESS_KEY:-}" ]]; then
  if [[ "${BELL_MODEL_REQUIRED:-0}" == 1 ]]; then
    echo "error: BELL_MODEL_REQUIRED=1 but the fixture bucket credentials are not set" >&2
    exit 1
  fi
  echo "SKIPPED: fixture bucket credentials not set; building without the bell head (base YAMNet fallback)."
  exit 0
fi
command -v aws >/dev/null || { echo "error: aws CLI not found" >&2; exit 1; }
mkdir -p "$dir"
for f in "${missing[@]}"; do
  name="${f%%:*}" sha="${f#*:}"
  aws s3 cp "s3://${FIXTURES_S3_BUCKET}/${prefix}/${name}" "$dir/$name" \
    --endpoint-url "$FIXTURES_S3_ENDPOINT" --region "${AWS_DEFAULT_REGION:-auto}" --only-show-errors
  present "$name" "$sha" || { rm -f "$dir/$name"; echo "error: $prefix/$name does not match its sha in gradle.properties" >&2; exit 1; }
done
echo "Fetched the bell head into $dir"
