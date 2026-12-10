#!/usr/bin/env bash
# Tooling for the F35 flag detector, all under ml/flag/build/ (gitignored). Idempotent: reruns skip what exists.
#   venv39       Python 3.9 + TFLite Model Maker 0.4.3 (TF 2.8.1), pinned by ml/flag/requirements-train.txt: dataset and training
#   venv-litert  host python3 + ai-edge-litert 2.3.0 (as scripts/bell/replay-yamnet.sh): detection dumps and latency
#   transplant   the COCO starting checkpoint for train.py: MediaPipe's float32 EfficientDet-Lite0 (Apache-2.0),
#                sha256-pinned, with its folded weights put back into the AutoML Keras model by ml/flag/transplant.py.
#                The AutoML efficientdet-lite0.tgz is no longer served (403) and tfhub.dev is not reachable.
# Needs uv (for Python 3.9), python3 and network for PyPI and storage.googleapis.com.
set -euo pipefail
cd "$(dirname "$0")/../.."
B=ml/flag/build
SRC_URL=https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/float32/latest/efficientdet_lite0.tflite
SRC_SHA256=40338edf5ec70d43e318b0a716a84d4564cd1802759a7a07170c7e43796dbf58
SRC=$B/ckpt/efficientdet_lite0_mp_f32.tflite
mkdir -p "$B"

if ! "$B/venv39/bin/python" -c "import tflite_model_maker" >/dev/null 2>&1; then
  uv venv -q -p 3.9 "$B/venv39"
  uv pip install -q --python "$B/venv39/bin/python" -r ml/flag/requirements-train.txt
fi

if ! "$B/venv-litert/bin/python" -c "import ai_edge_litert, PIL" >/dev/null 2>&1; then
  python3 -m venv "$B/venv-litert"
  "$B/venv-litert/bin/pip" install -q "ai-edge-litert==2.3.0" "numpy<3" "pillow==11.3.0"
fi

if [ ! -f "$B/transplant/model.index" ]; then
  mkdir -p "$B/ckpt"
  [ -f "$SRC" ] || curl -fsSL -o "$SRC" "$SRC_URL"
  echo "$SRC_SHA256  $SRC" | sha256sum -c --quiet
  PYTHONDONTWRITEBYTECODE=1 "$B/venv39/bin/python" ml/flag/transplant.py "$SRC" "$B/transplant" | tail -3
fi
echo "flag tooling ready in $B"
