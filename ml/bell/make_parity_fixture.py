"""Writes the head parity fixture for YamnetOnDeviceTest (F50e) under audio/android/src/androidTest/assets/head_parity/:
window.f32, one synthetic bell window (15600 little-endian float32 samples), and expected.json, the 1024-wide embedding
Python LiteRT gives it from yamnet_emb.tflite and the score the head gives that embedding in float64 (the model as
trained; the Kotlin BellHead sums in double too, so a float32 reference would be off by about 5e-4).
Output 1 of yamnet_emb.tflite is int8. The head was trained on the raw int8 codes cast to float, not on dequantized
values (scripts/bell/yamnet_score.py and ml/bell/dataset.py read it that way), so the embedding is stored as those codes.
The device test runs the same window through LiteRT and the Kotlin head and compares.

The window is the stage-0 window of the synthetic fixtures that the head scores highest: a ring of a synthetic bell. The expected score
depends on the pinned head, so expected.json records the head's sha256; the test asks for a rerun when they differ.

Rerun (after scripts/bell/replay-yamnet.sh, which builds the venv and dumps the windows; the head files come from
scripts/bell/fetch-model.sh):
  testing/harness/build/yamnet/venv/bin/python -I ml/bell/make_parity_fixture.py \
      audio/android/model/yamnet_emb.tflite audio/android/model/bell_head.json testing/harness/build/yamnet/windows
"""
import hashlib
import json
import pathlib
import sys

import numpy as np
from ai_edge_litert.interpreter import Interpreter

WINDOW = 15600


def head_score(head: dict, x: np.ndarray) -> float:
    h = x.astype(np.float64)
    for layer in head["layers"]:
        w = np.array(layer["weights"], np.float32).astype(np.float64).reshape(layer["outputDim"], layer["inputDim"])
        z = h @ w.T + np.array(layer["bias"], np.float32).astype(np.float64)
        h = np.maximum(z, 0) if layer["activation"] == "relu" else 1.0 / (1.0 + np.exp(-z))
    return float(h[0])


def main(model: str, head_path: str, window_dir: str) -> None:
    head_bytes = pathlib.Path(head_path).read_bytes()
    head = json.loads(head_bytes)
    model_sha = hashlib.sha256(pathlib.Path(model).read_bytes()).hexdigest()
    if head["yamnetSha256"] != model_sha:
        raise SystemExit(f"{head_path} was trained on model {head['yamnetSha256']}, but {model} is {model_sha}")
    interpreter = Interpreter(model_path=model)
    interpreter.allocate_tensors()
    inp = interpreter.get_input_details()[0]["index"]
    emb_out = interpreter.get_output_details()[1]["index"]
    best = None
    for path in sorted(pathlib.Path(window_dir).glob("*.f32")):
        x = np.fromfile(path, dtype="<f4")
        interpreter.set_tensor(inp, x)
        interpreter.invoke()
        e = interpreter.get_tensor(emb_out).reshape(-1).copy()  # int8 codes; the head reads them as floats
        s = head_score(head, e)
        if best is None or s > best[0]:
            best = (s, path.stem, x, e)
    if best is None:
        raise SystemExit(f"no *.f32 windows in {window_dir}")
    score, key, x, e = best
    out = pathlib.Path(__file__).resolve().parents[2] / "audio/android/src/androidTest/assets/head_parity"
    out.mkdir(parents=True, exist_ok=True)
    x.astype("<f4").tofile(out / "window.f32")
    doc = {
        "headSha256": hashlib.sha256(head_bytes).hexdigest(),
        "modelSha256": model_sha,
        "windowKey": key,
        "headScore": score,
        "embedding": [int(v) for v in e],
    }
    (out / "expected.json").write_text(json.dumps(doc, separators=(",", ":")) + "\n")
    print(f"window {key}: head score {score:.6f} -> {out}")


if __name__ == "__main__":
    if len(sys.argv) != 4:
        raise SystemExit(__doc__)
    main(*sys.argv[1:])
