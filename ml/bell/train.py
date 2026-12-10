#!/usr/bin/env python3
"""Fits the bell head on YAMNet embeddings and writes bell_head.json (F50c).

Reads OUT/examples.parquet from dataset.py. Fits a logistic regression and a 1024->32->1 MLP on `train`, keeps the one
with the better average precision on `val`, and picks three operating points on `val`:
  HIGH 5, MEDIUM 2 and LOW 0.5 false positives per hour of negative windows (windows back to back, 0.975 s).
The budget for a false bell is 5 per hour, so HIGH sits at the budget.
Input standardisation is folded into the first layer, so the head is plain dense layers on the raw embedding.

The `val` set holds about 9,000 negative windows (2.4 h of audio, several windows per FSD50K clip). The points are counted
directly on them: the lowest logit that lets at most rate x hours false positives through. 0.5 per hour allows one.
Windows of one clip are correlated, so the count is a little noisier than that many independent windows.

Usage: train.py --examples build/bell-dataset/examples.parquet --model build/yamnet_emb.tflite --out build/bell-head
"""
import argparse
import hashlib
import json
import pathlib
import sys

import numpy as np

WINDOW_HOURS = 15600 / 16000 / 3600  # one window of audio, back to back
POINTS = {"HIGH": 5.0, "MEDIUM": 2.0, "LOW": 0.5}  # false positives per hour of negative windows
HIDDEN = 32


def load(path):
    import pyarrow.parquet as pq
    t = pq.read_table(path).to_pydict()
    emb = np.asarray(t.pop("embedding"), dtype=np.float32)
    return {"embedding": emb, **{k: np.asarray(v) for k, v in t.items()}}


def part(data, split, mask=None):
    sel = data["split"] == split
    if mask is not None:
        sel &= mask
    return {k: v[sel] for k, v in data.items()}


def fit_logreg(x, y, seed):
    from sklearn.linear_model import LogisticRegression
    from sklearn.preprocessing import StandardScaler
    sc = StandardScaler().fit(x)
    m = LogisticRegression(C=0.1, class_weight="balanced", max_iter=2000, random_state=seed).fit(sc.transform(x), y)
    w = m.coef_[0] / sc.scale_
    b = m.intercept_[0] - float((m.coef_[0] * sc.mean_ / sc.scale_).sum())
    return [dense(w[None, :], [b], "sigmoid")]


def fit_mlp(x, y, seed):
    # alpha 1.0: chosen on `val` over 0.01, 0.1, 1 and 10 and 5 seeds each. At 0.01 the recall at the MEDIUM point swung from
    # 0.09 to 0.77 between seeds; at 1.0 it held 0.70 to 0.78 with the best mean AP.
    from sklearn.neural_network import MLPClassifier
    from sklearn.preprocessing import StandardScaler
    sc = StandardScaler().fit(x)
    m = MLPClassifier(hidden_layer_sizes=(HIDDEN,), alpha=1.0, max_iter=300, random_state=seed).fit(sc.transform(x), y)
    w1 = (m.coefs_[0] / sc.scale_[:, None]).T  # (HIDDEN, 1024)
    b1 = m.intercepts_[0] - (sc.mean_ / sc.scale_) @ m.coefs_[0]
    return [dense(w1, b1, "relu"), dense(m.coefs_[1].T, m.intercepts_[1], "sigmoid")]


def dense(w, b, activation):
    w = np.asarray(w, dtype=np.float32)
    return {"inputDim": int(w.shape[1]), "outputDim": int(w.shape[0]), "activation": activation,
            "weights": w, "bias": np.asarray(b, dtype=np.float32)}


def logits(layers, x):
    """The head's forward pass in float32, to the pre-sigmoid logit. Kotlin's BellHead does the same arithmetic."""
    h = x.astype(np.float32)
    for layer in layers[:-1]:
        h = np.maximum(h @ layer["weights"].T + layer["bias"], 0)
    last = layers[-1]
    return (h @ last["weights"].T + last["bias"])[:, 0]


def score(layers, x):
    return 1.0 / (1.0 + np.exp(-logits(layers, x).astype(np.float64)))


def average_precision(y, s):
    from sklearn.metrics import average_precision_score
    return float(average_precision_score(y, s))


def operating_points(neg_scores, rates=POINTS):
    """Thresholds counted directly on negative windows: the lowest score that lets at most `rate` false positives per
    hour through, windows back to back. Works on logits and on base YAMNet scores alike (`score >= t` is a hit)."""
    z = np.sort(np.asarray(neg_scores, dtype=np.float64))[::-1]
    hours = len(z) * WINDOW_HOURS
    return {name: float(np.nextafter(z[min(int(rate * hours), len(z) - 1)], np.inf)) for name, rate in rates.items()}


def train(data, seed):
    """Both candidates on `train`, the better on `val` AP kept. Returns (kind, layers, points, val AP per kind)."""
    tr, va = part(data, "train"), part(data, "val")
    best, aps = None, {}
    for kind, fit in (("logreg", fit_logreg), ("mlp", fit_mlp)):
        layers = fit(tr["embedding"], tr["label"], seed)
        aps[kind] = average_precision(va["label"], score(layers, va["embedding"]))
        if best is None or aps[kind] > aps[best[0]]:
            best = (kind, layers)
    kind, layers = best
    points = operating_points(logits(layers, va["embedding"][va["label"] == 0]))
    return kind, layers, points, aps


def head_json(kind, layers, points, aps, model_sha, manifest_sha, seed):
    def num(a):
        return [float(f"{v:.7g}") for v in np.asarray(a, dtype=np.float32).reshape(-1)]
    return {
        "schemaVersion": 1, "kind": kind, "seed": seed, "embeddingDim": 1024,
        "yamnetSha256": model_sha, "datasetManifestSha256": manifest_sha,
        "falsePositivesPerHour": POINTS, "valAveragePrecision": aps,
        "layers": [{"inputDim": l["inputDim"], "outputDim": l["outputDim"], "activation": l["activation"],
                    "weights": num(l["weights"]), "bias": num(l["bias"])} for l in layers],
        "operatingPointsLogit": {k: float(f"{points[k]:.7g}") for k in ("LOW", "MEDIUM", "HIGH")},
        "operatingPoints": {k: float(f"{1 / (1 + np.exp(-points[k])):.9f}") for k in ("LOW", "MEDIUM", "HIGH")},
    }


def from_json(doc):
    return [dense(np.asarray(l["weights"], dtype=np.float32).reshape(l["outputDim"], l["inputDim"]), l["bias"], l["activation"])
            for l in doc["layers"]]


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--examples", required=True)
    ap.add_argument("--model", required=True, help="yamnet_emb.tflite the embeddings came from")
    ap.add_argument("--manifest", help="manifest.json of the dataset (default: next to the examples)")
    ap.add_argument("--out", default="build/bell-head")
    ap.add_argument("--seed", type=int, default=0)
    args = ap.parse_args(argv)
    examples = pathlib.Path(args.examples)
    manifest = pathlib.Path(args.manifest) if args.manifest else examples.with_name("manifest.json")
    data = load(examples)
    kind, layers, points, aps = train(data, args.seed)
    doc = head_json(kind, layers, points, aps, hashlib.sha256(pathlib.Path(args.model).read_bytes()).hexdigest(),
                    hashlib.sha256(manifest.read_bytes()).hexdigest(), args.seed)
    text = json.dumps(doc, sort_keys=True, separators=(",", ":")) + "\n"
    out = pathlib.Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    (out / "bell_head.json").write_text(text)
    sha = hashlib.sha256(text.encode()).hexdigest()
    print(f"kept {kind}; val AP {aps}; operating points (logit) {doc['operatingPointsLogit']}")
    print(f"bell_head.json sha256: {sha}")


if __name__ == "__main__":
    main(sys.argv[1:])
