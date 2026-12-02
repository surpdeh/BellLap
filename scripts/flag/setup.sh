#!/usr/bin/env bash
# Tooling for the F35 flag detector, all under ml/flag/build/ (gitignored). Idempotent: reruns skip what exists.
#   venv39       Python 3.9 + TFLite Model Maker 0.4.3 (TF 2.8.1), pinned by ml/flag/requirements-train.txt: dataset and training
#   venv-litert  host python3 + ai-edge-litert 2.3.0 (as scripts/bell/replay-yamnet.sh): detection dumps and latency
#   ckpt         AutoML EfficientDet-Lite0 COCO checkpoint (Apache-2.0), sha256-pinned. tfhub.dev, Model Maker's
#                default source, is not reachable from the cloud container; this bucket is.
# Needs uv (for Python 3.9), python3 and network for PyPI and storage.googleapis.com.
set -euo pipefail
cd "$(dirname "$0")/../.."
B=ml/flag/build
CKPT_URL=https://storage.googleapis.com/cloud-tpu-checkpoints/efficientdet/coco/efficientdet-lite0.tgz
CKPT_SHA256=14ef53b68bf341f16988e54be8bd26924ab46e33f442757bbb6bde262a19b3f1
mkdir -p "$B"

if ! "$B/venv39/bin/python" -c "import tflite_model_maker" >/dev/null 2>&1; then
  uv venv -q -p 3.9 "$B/venv39"
  uv pip install -q --python "$B/venv39/bin/python" -r ml/flag/requirements-train.txt
fi

if ! "$B/venv-litert/bin/python" -c "import ai_edge_litert, PIL" >/dev/null 2>&1; then
  python3 -m venv "$B/venv-litert"
  "$B/venv-litert/bin/pip" install -q "ai-edge-litert==2.3.0" "numpy<3" "pillow==11.3.0"
fi

if [ ! -f "$B/ckpt/efficientdet-lite0/model.index" ]; then
  mkdir -p "$B/ckpt"
  curl -fsSL -o "$B/ckpt/efficientdet-lite0.tgz" "$CKPT_URL"
  echo "$CKPT_SHA256  $B/ckpt/efficientdet-lite0.tgz" | sha256sum -c --quiet
  tar xzf "$B/ckpt/efficientdet-lite0.tgz" -C "$B/ckpt"
fi
echo "flag tooling ready in $B"
