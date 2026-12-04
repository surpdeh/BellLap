#!/usr/bin/env bash
# Fetch the F35 flag model from the private fixture bucket into vision/android/model/ (gitignored), where the
# :vision:android build packs it as an asset after checking belllap.flagModel.sha256 in gradle.properties.
# The model is trained on consented footage and the repo is public, so it is never committed.
#
# Env: FIXTURES_S3_BUCKET, FIXTURES_S3_ENDPOINT, AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY (as scripts/fixtures/fetch.sh).
# Without them it prints SKIPPED and exits 0: the app then builds without the model and falls back to the F16
# texture detector. Set FLAG_MODEL_REQUIRED=1 (release builds) to fail instead.
set -euo pipefail
cd "$(dirname "$0")/../.."
sha=$(grep '^belllap.flagModel.sha256=' gradle.properties | cut -d= -f2-)
dest=vision/android/model/flag_lite0_int8.tflite
key="models/flag/${sha:0:8}/flag_lite0_int8.tflite"

if echo "$sha  $dest" | sha256sum -c --quiet >/dev/null 2>&1; then
  echo "flag model already present ($dest)"
  exit 0
fi
if [[ -z "${FIXTURES_S3_BUCKET:-}" || -z "${FIXTURES_S3_ENDPOINT:-}" || -z "${AWS_ACCESS_KEY_ID:-}" || -z "${AWS_SECRET_ACCESS_KEY:-}" ]]; then
  if [[ "${FLAG_MODEL_REQUIRED:-0}" == 1 ]]; then
    echo "error: FLAG_MODEL_REQUIRED=1 but the fixture bucket credentials are not set" >&2
    exit 1
  fi
  echo "SKIPPED: fixture bucket credentials not set; building without the flag model (F16 fallback)."
  exit 0
fi
command -v aws >/dev/null || { echo "error: aws CLI not found" >&2; exit 1; }
mkdir -p "$(dirname "$dest")"
aws s3 cp "s3://${FIXTURES_S3_BUCKET}/${key}" "$dest" \
  --endpoint-url "$FIXTURES_S3_ENDPOINT" --region "${AWS_DEFAULT_REGION:-auto}" --only-show-errors
echo "$sha  $dest" | sha256sum -c --quiet || { rm -f "$dest"; echo "error: $key does not match belllap.flagModel.sha256" >&2; exit 1; }
echo "Fetched the flag model into $dest"
