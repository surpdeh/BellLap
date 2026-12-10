#!/usr/bin/env bash
# Rebuilds the bell head from a clean checkout (F50c): model, backgrounds, FSD50K, dataset, train, score.
# Usage: scripts/bell/train-and-eval.sh [--publish] [--lobo] [--final]
#   --final    also trains the head to ship on every bell (no held-out bell) into $BELL_WORK/final/. Its report scores
#              false alarms only; bell generalisation is what --lobo and the main run show.
#   --lobo     also holds out each bell in turn (leave-one-bell-out) into $BELL_WORK/lobo/<bell>/ and writes lobo.md.
#   --publish  also uploads yamnet_emb.tflite and bell_head.json to s3://$FIXTURES_S3_BUCKET/models/bell/<sha8>/.
#              It writes to the private bucket, so it is off by default and the operator reads score.md first.
# Needs: python3 with venv, JDK for gradle, `zip`, network for pip, storage.googleapis.com and zenodo.org, and the
# real bells under testing/fixtures/real/ (scripts/fixtures/fetch.sh fetches them when the bucket keys are set).
# Env: BELL_WORK (default build/bell), BELL_FSD50K (default build/fsd50k), BELL_REAL (default testing/fixtures/real).
# Output: $BELL_WORK/{yamnet_emb.tflite,dataset/,head/bell_head.json,head/score.md}; the last line is the head sha.
set -euo pipefail
cd "$(dirname "$0")/../.."
WORK="${BELL_WORK:-build/bell}"
FSD="${BELL_FSD50K:-build/fsd50k}"
REAL="${BELL_REAL:-testing/fixtures/real}"
mkdir -p "$WORK"
export OMP_NUM_THREADS=1 OPENBLAS_NUM_THREADS=1  # one BLAS thread: the head sha must not depend on the core count

if [ ! -x "$WORK/venv/bin/python" ]; then
  python3 -m venv "$WORK/venv"
  "$WORK/venv/bin/pip" install -q -r ml/bell/requirements.txt
fi
PY="$WORK/venv/bin/python -I"

prop() { grep "^belllap.yamnet.$1=" gradle.properties | cut -d= -f2-; }
MODEL="$WORK/yamnet.tflite"
if ! echo "$(prop sha256)  $MODEL" | sha256sum -c --quiet 2>/dev/null; then
  curl -fsSL -o "$MODEL" "$(prop url)"
  echo "$(prop sha256)  $MODEL" | sha256sum -c --quiet
fi
EMB="$WORK/yamnet_emb.tflite"
$PY ml/bell/expose_embedding.py --check "$MODEL" "$EMB" 2>&1 | grep -v "^INFO:"

./gradlew :testing:fixtures:bellBackgrounds --console=plain -q
$PY ml/bell/fsd50k.py --dest "$FSD"

if [ ! -f "$REAL/bell_close_fr107/bell_close_fr107.wav" ]; then
  BELLLAP_REAL_FIXTURES="$REAL" scripts/fixtures/fetch.sh
fi
[ -f "$REAL/bell_close_fr107/bell_close_fr107.wav" ] || { echo "inconclusive: the real bells are not in $REAL" >&2; exit 2; }

run_one() {  # run_one OUT [--holdout BELL]: dataset, head and score report in OUT
  local out="$1"; shift
  $PY ml/bell/dataset.py --model "$EMB" --out "$out/dataset" --fsd50k "$FSD" --real "$REAL" "$@"
  $PY ml/bell/train.py --examples "$out/dataset/examples.parquet" --model "$EMB" --out "$out/head"
  $PY ml/bell/score.py --examples "$out/dataset/examples.parquet" --head "$out/head/bell_head.json" --out "$out/head" \
    --catalog "$FSD/catalog.json" || true  # a failed rule is a result, not an error
}
run_one "$WORK"
[[ " $* " == *" --final "* ]] && run_one "$WORK/final" --holdout none --attribution "$WORK/final/ATTRIBUTION.unused.md"
if [[ " $* " == *" --lobo "* ]]; then
  for bell in $($PY -c "import json;print(' '.join(json.load(open('ml/bell/dataset.json'))['bells']))"); do
    run_one "$WORK/lobo/$bell" --holdout "$bell" --attribution "$WORK/lobo/ATTRIBUTION.unused.md"
  done
  $PY ml/bell/lobo.py "$WORK/lobo"
fi

[ -f "$WORK/final/head/bell_head.json" ] && echo "final head (all bells) sha256 $(sha256sum "$WORK/final/head/bell_head.json" | cut -d' ' -f1)"
SHA=$(sha256sum "$WORK/head/bell_head.json" | cut -d' ' -f1)
if [[ " $* " == *" --publish "* ]]; then
  : "${FIXTURES_S3_BUCKET:?}" "${FIXTURES_S3_ENDPOINT:?}"
  DEST="s3://$FIXTURES_S3_BUCKET/models/bell/${SHA:0:8}"
  for f in "$EMB" "$WORK/head/bell_head.json" "$WORK/head/score.md"; do
    aws s3 cp "$f" "$DEST/$(basename "$f")" --endpoint-url "$FIXTURES_S3_ENDPOINT" --region "${AWS_DEFAULT_REGION:-auto}" --only-show-errors
  done
  echo "published to $DEST"
fi
echo "bell_head.json sha256 $SHA"
