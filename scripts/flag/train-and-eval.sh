#!/usr/bin/env bash
# F35 flag detector, end to end: build the dataset, train an EfficientDet-Lite0 int8 model per left-out flag clip and
# one on all clips, dump per-frame detections for the Kotlin harness, and print a quick keyframe hit rate.
#   ml/flag/build/loo/<clip>.json     detections on <clip> from the model of the fold that left it out (held-out
#                                     numbers). A fold is one clip, or all the clips of one day (ECC 2026-12-09).
#   ml/flag/build/final/<clip>.json   detections on every flag clip from the model trained on all of them
#   ml/flag/build/final/flag_lite0_int8.tflite
# Usage: scripts/flag/train-and-eval.sh [--fresh]   (--fresh discards the dataset, models and dumps first; otherwise
#        finished steps are kept, so an interrupted run resumes). Overrides: FLAG_SYNTH, FLAG_EPOCHS, FLAG_SEED
#        (train.py default 35), FLAG_FREEZE (train.py --freeze regex), FLAG_TAG (outputs go to ml/flag/build/<tag>/
#        instead of ml/flag/build/, sharing the dataset; use it for every experiment run). The clips and folds come from
#        the specs (ml/flag/clips.py). On an NVIDIA GPU, run ". scripts/flag/gpu-env.sh" first.
# Trains on real footage only. The recipe up to model d7da8d2b added generated flags: FLAG_SYNTH=3200 FLAG_EPOCHS=3,
# about the same number of steps. Run it with --fresh, because the dataset is shared; see the retrain-flag skill.
# Needs the real fixtures in testing/fixtures/real (scripts/fixtures/fetch.sh). About 2.5 h on 4 CPUs.
set -euo pipefail
cd "$(dirname "$0")/../.."
B=ml/flag/build
O=$B${FLAG_TAG:+/$FLAG_TAG}
if [ "${1:-}" = "--fresh" ]; then
  rm -rf "$O/runs" "$O/loo" "$O/final"
  [ -n "${FLAG_TAG:-}" ] || rm -rf "$B/data"
fi
scripts/flag/setup.sh
export PYTHONDONTWRITEBYTECODE=1
FIX=testing/fixtures/real
CKPT=$B/transplant/model
mapfile -t FOLDS < <(python3 -I ml/flag/clips.py folds)
read -ra CLIPS <<< "${FOLDS[*]//,/ }"
TRAIN_PY=$B/venv39/bin/python
LITERT_PY=$B/venv-litert/bin/python
MODEL=flag_lite0_int8.tflite

if [ ! -f "$B/data/manifest.json" ]; then
  "$TRAIN_PY" ml/flag/dataset.py "$FIX" "$B/data" --synth "${FLAG_SYNTH:-0}"
fi

train() {  # train RUN_NAME [--holdout CLIP]
  local run=$O/runs/$1
  shift
  if [ ! -f "$run/$MODEL" ]; then
    mkdir -p "$run"
    "$TRAIN_PY" ml/flag/train.py "$B/data" "$CKPT" "$run" --epochs "${FLAG_EPOCHS:-9}" ${FLAG_SEED:+--seed "$FLAG_SEED"} ${FLAG_FREEZE+--freeze "$FLAG_FREEZE"} "$@" > "$run/train.log" 2>&1 \
      || { tail -30 "$run/train.log"; exit 1; }
  fi
  grep -h '^train:' "$run/train.log" || true
}

for fold in "${FOLDS[@]}"; do
  run=loo-${fold%%,*}
  train "$run" --holdout "$fold"
  "$LITERT_PY" ml/flag/detect.py "$O/runs/$run/$MODEL" "$FIX" "$O/loo" ${fold//,/ } 2>&1 | grep -v '^INFO:'
done
train final
mkdir -p "$O/final"
cp "$O/runs/final/$MODEL" "$O/final/$MODEL"
"$LITERT_PY" ml/flag/detect.py "$O/final/$MODEL" "$FIX" "$O/final" "${CLIPS[@]}" 2>&1 | grep -v '^INFO:'

echo "== held out (leave one clip out)"
"$LITERT_PY" ml/flag/score.py "$FIX" "$O/loo" "${CLIPS[@]}"
echo "== final model on its own training clips (not held out)"
"$LITERT_PY" ml/flag/score.py "$FIX" "$O/final" "${CLIPS[@]}"
ls -l "$O/final/$MODEL"
sha256sum "$O/final/$MODEL"
