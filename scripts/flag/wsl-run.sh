#!/usr/bin/env bash
# WSL/RTX 3070 variant of train-and-eval.sh: same folds and steps, but everything lands in ml/flag/build/wsl-<TAG>/,
# with seed, epochs, freeze and extra train.py args as parameters. Shares the dataset in ml/flag/build/data.
# Usage: scripts/flag/wsl-run.sh TAG [--seed N] [--epochs N] [--freeze REGEX] [-- extra train.py args]
set -euo pipefail
cd "$(dirname "$0")/../.."
TAG=$1; shift
SEED=35; EPOCHS=3; FREEZE=efficientnet; EXTRA=()
while [ $# -gt 0 ]; do case $1 in
  --seed) SEED=$2; shift 2;; --epochs) EPOCHS=$2; shift 2;; --freeze) FREEZE=$2; shift 2;;
  --) shift; EXTRA=("$@"); break;; *) echo "bad arg $1"; exit 2;; esac; done
. ml/flag/build/cuda-env.sh
export PYTHONDONTWRITEBYTECODE=1 NVIDIA_TF32_OVERRIDE=0
B=ml/flag/build; O=$B/wsl-$TAG; FIX=testing/fixtures/real; CKPT=$B/transplant/model
ECC=ecc_agrade_finish_flag,ecc_bgrade_finish_flag,ecc_agrade_bell_noflag,ecc_bgrade_bell_noflag
FOLDS=(agrade_side_flag nc_agrade_flag staged_flag bgrade_side_flag "$ECC")
read -ra CLIPS <<< "${FOLDS[*]//,/ }"
M=flag_lite0_int8.tflite
mkdir -p "$O"
train() {
  local run=$O/runs/$1; shift
  if [ ! -f "$run/$M" ]; then
    mkdir -p "$run"
    "$B/venv39/bin/python" ml/flag/train.py "$B/data" "$CKPT" "$run" --epochs "$EPOCHS" --seed "$SEED" \
      --freeze "$FREEZE" "$@" "${EXTRA[@]}" > "$run/train.log" 2>&1 || { tail -30 "$run/train.log"; exit 1; }
    rm -rf "$run/cache" "$run/model_dir"
  fi
}
for fold in "${FOLDS[@]}"; do
  run=loo-${fold%%,*}
  train "$run" --holdout "$fold"
  "$B/venv-litert/bin/python" ml/flag/detect.py "$O/runs/$run/$M" "$FIX" "$O/loo" ${fold//,/ } 2>&1 | grep -v '^INFO:'
done
train final
mkdir -p "$O/final"; cp "$O/runs/final/$M" "$O/final/$M"
"$B/venv-litert/bin/python" ml/flag/detect.py "$O/final/$M" "$FIX" "$O/final" "${CLIPS[@]}" 2>&1 | grep -v '^INFO:'
{ echo "== held out"; "$B/venv-litert/bin/python" ml/flag/score.py "$FIX" "$O/loo" "${CLIPS[@]}"
  echo "== final (trained on these, not held out)"; "$B/venv-litert/bin/python" ml/flag/score.py "$FIX" "$O/final" "${CLIPS[@]}"
  sha256sum "$O/final/$M"; } | tee "$O/score.txt"
