#!/usr/bin/env bash
# Source this (". scripts/flag/gpu-env.sh") before training on an NVIDIA GPU, WSL2 included. Idempotent.
# TF 2.8.1 wants CUDA 11.x and cuDNN 8; the wheels below go into ml/flag/build/cuda11 (no system install) and
# LD_LIBRARY_PATH is set to them. NVIDIA_TF32_OVERRIDE=0 is required: TF32 on Ampere broke the transplant gate
# (2.5e-2 against 1e-3; 1.7e-5 with it off). With no GPU it does nothing and training runs on the CPU.
# Verified on an RTX 3070 under WSL2 (driver libs in /usr/lib/wsl/lib). The same seed gives different models on
# CPU and GPU, so name the device with every result.
_B=ml/flag/build
if command -v nvidia-smi >/dev/null 2>&1 && [ -x "$_B/venv39/bin/python" ]; then
  if [ ! -d "$_B/cuda11/nvidia" ]; then
    uv pip install -q --python "$_B/venv39/bin/python" --target "$_B/cuda11" --no-deps \
      nvidia-cuda-runtime-cu11==11.8.89 nvidia-cublas-cu11==11.11.3.6 nvidia-cufft-cu11==10.9.0.58 \
      nvidia-curand-cu11==10.3.0.86 nvidia-cusolver-cu11==11.4.1.48 nvidia-cusparse-cu11==11.7.5.86 \
      nvidia-cudnn-cu11==8.6.0.163
  fi
  _L=$(ls -d "$PWD/$_B"/cuda11/nvidia/*/lib | tr '\n' ':')
  export LD_LIBRARY_PATH="${_L}/usr/lib/wsl/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
  export NVIDIA_TF32_OVERRIDE=0
  "$_B/venv39/bin/python" -c "import tensorflow as tf; print('GPUs:', tf.config.list_physical_devices('GPU') or 'none (CPU)')" 2>&1 | grep GPUs
fi
unset _B _L
