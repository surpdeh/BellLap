"""Writes audio/bell/src/test/resources/bell_head_random.json (F50d): a seeded random 1024->8->1 head, 16 embeddings and
the scores numpy gives them. BellHeadTest checks the Kotlin forward pass against these within 1e-5.
Rerun: python3 ml/bell/make_head_fixture.py   (numpy only). A change in the output means the head format changed."""
import json
import pathlib

import numpy as np

HIDDEN = 8


def main():
    rng = np.random.default_rng(50)
    w1 = (rng.normal(size=(HIDDEN, 1024)) * 0.05).astype(np.float32)
    b1 = (rng.normal(size=HIDDEN) * 0.1).astype(np.float32)
    w2 = rng.normal(size=(1, HIDDEN)).astype(np.float32)
    b2 = rng.normal(size=1).astype(np.float32)
    x = rng.normal(size=(16, 1024)).astype(np.float32)
    h = np.maximum(x @ w1.T + b1, 0)
    z = (h @ w2.T + b2)[:, 0]
    s = 1.0 / (1.0 + np.exp(-z.astype(np.float64)))

    def num(a):
        return [float(f"{v:.7g}") for v in np.asarray(a, dtype=np.float32).reshape(-1)]

    head = {
        "schemaVersion": 1, "kind": "mlp", "embeddingDim": 1024,
        "layers": [
            {"inputDim": 1024, "outputDim": HIDDEN, "activation": "relu", "weights": num(w1), "bias": num(b1)},
            {"inputDim": HIDDEN, "outputDim": 1, "activation": "sigmoid", "weights": num(w2), "bias": num(b2)},
        ],
        "operatingPoints": {"LOW": 0.9, "MEDIUM": 0.6, "HIGH": 0.3},
    }
    # Scores from the rounded numbers the file holds, so the file is self-consistent.
    w1r, b1r = np.array(head["layers"][0]["weights"], np.float32).reshape(HIDDEN, 1024), np.array(head["layers"][0]["bias"], np.float32)
    w2r, b2r = np.array(head["layers"][1]["weights"], np.float32).reshape(1, HIDDEN), np.array(head["layers"][1]["bias"], np.float32)
    xr = np.array([num(r) for r in x], np.float32)
    zr = (np.maximum(xr @ w1r.T + b1r, 0) @ w2r.T + b2r)[:, 0]
    sr = 1.0 / (1.0 + np.exp(-zr.astype(np.float64)))
    doc = {"head": head, "embeddings": [num(r) for r in xr], "expected": [float(v) for v in sr]}
    out = pathlib.Path(__file__).resolve().parents[2] / "audio/bell/src/test/resources/bell_head_random.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(doc, separators=(",", ":")) + "\n")
    print(f"wrote {out} ({out.stat().st_size} bytes)")


main()
