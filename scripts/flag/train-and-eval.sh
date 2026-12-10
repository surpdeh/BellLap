#!/usr/bin/env bash
# F35 flag detector, end to end: build the dataset, train an EfficientDet-Lite0 int8 model per left-out flag clip and
# one on all clips, dump per-frame detections for the Kotlin harness, and print a quick keyframe hit rate.
#   ml/flag/build/loo/<clip>.json     detections on <clip> from the model of the fold that left it out (held-out
#                                     numbers). A fold is one clip, or all the clips of one day (ECC 2026-12-09).
#   ml/flag/build/final/<clip>.json   detections on every flag clip from the model trained on all of them
#   ml/flag/build/final/flag_lite0_int8.tflite
# Usage: scripts/flag/train-and-eval.sh [--fresh]   (--fresh discards the dataset, models and dumps first; otherwise
#        finished steps are kept, so an interrupted run resumes). FLAG_SYNTH and FLAG_EPOCHS override the defaults.
# Needs the real fixtures in testing/fixtures/real (scripts/fixtures/fetch.sh). About 2.5 h on 4 CPUs.
set -euo pipefail
cd "$(dirname "$0")/../.."
if [ "${1:-}" = "--fresh" ]; then
  rm -rf ml/flag/build/data ml/flag/build/runs ml/flag/build/loo ml/flag/build/final
fi
scripts/flag/setup.sh
export PYTHONDONTWRITEBYTECODE=1
B=ml/flag/build
FIX=testing/fixtures/real
CKPT=$B/transplant/model
ECC=ecc_agrade_finish_flag,ecc_bgrade_finish_flag,ecc_agrade_bell_noflag,ecc_bgrade_bell_noflag
FOLDS=(agrade_side_flag nc_agrade_flag staged_flag bgrade_side_flag "$ECC")
read -ra CLIPS <<< "${FOLDS[*]//,/ }"
TRAIN_PY=$B/venv39/bin/python
LITERT_PY=$B/venv-litert/bin/python
MODEL=flag_lite0_int8.tflite

if [ ! -f "$B/data/manifest.json" ]; then
  "$TRAIN_PY" ml/flag/dataset.py "$FIX" "$B/data" --synth "${FLAG_SYNTH:-3200}"
fi

train() {  # train RUN_NAME [--holdout CLIP]
  local run=$B/runs/$1
  shift
  if [ ! -f "$run/$MODEL" ]; then
    mkdir -p "$run"
    "$TRAIN_PY" ml/flag/train.py "$B/data" "$CKPT" "$run" --epochs "${FLAG_EPOCHS:-3}" "$@" > "$run/train.log" 2>&1 \
      || { tail -30 "$run/train.log"; exit 1; }
  fi
  grep -h '^train:' "$run/train.log" || true
}

for fold in "${FOLDS[@]}"; do
  run=loo-${fold%%,*}
  train "$run" --holdout "$fold"
  "$LITERT_PY" ml/flag/detect.py "$B/runs/$run/$MODEL" "$FIX" "$B/loo" ${fold//,/ } 2>&1 | grep -v '^INFO:'
done
train final
mkdir -p "$B/final"
cp "$B/runs/final/$MODEL" "$B/final/$MODEL"
"$LITERT_PY" ml/flag/detect.py "$B/final/$MODEL" "$FIX" "$B/final" "${CLIPS[@]}" 2>&1 | grep -v '^INFO:'

echo "== held out (leave one clip out)"
"$LITERT_PY" ml/flag/score.py "$FIX" "$B/loo" "${CLIPS[@]}"
echo "== final model on its own training clips (not held out)"
"$LITERT_PY" ml/flag/score.py "$FIX" "$B/final" "${CLIPS[@]}"
ls -l "$B/final/$MODEL"
sha256sum "$B/final/$MODEL"
