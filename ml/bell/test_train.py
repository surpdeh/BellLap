import json
import pathlib
import sys
import unittest

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import train  # noqa: E402

# Committed expected values for tiny(). A change means the fit changed: look before updating them.
EXPECTED_VAL_AP = {"logreg": 0.6925097140776172, "mlp": 0.36090672391476253}
EXPECTED_KEPT = "logreg"


def tiny():
    """A seeded stand-in for examples.parquet: 1024-wide embeddings, two overlapping Gaussian classes."""
    rng = np.random.default_rng(7)
    shift = np.zeros(1024)
    shift[:8] = 1.0
    cols = {"split": [], "label": [], "embedding": []}
    for split, n in (("train", 400), ("val", 200), ("test", 200)):
        y = (rng.random(n) < 0.3).astype(int)
        cols["split"] += [split] * n
        cols["label"] += list(y)
        cols["embedding"] += list(rng.normal(size=(n, 1024)) + np.outer(y, shift))
    return {"split": np.array(cols["split"]), "label": np.array(cols["label"]),
            "embedding": np.asarray(cols["embedding"], dtype=np.float32)}


class TrainTest(unittest.TestCase):
    def test_val_ap_reproduces(self):
        kind, _, _, aps = train.train(tiny(), 0)
        self.assertEqual(kind, EXPECTED_KEPT)
        for k, v in EXPECTED_VAL_AP.items():
            self.assertAlmostEqual(aps[k], v, delta=1e-6, msg=k)

    def test_same_seed_same_head(self):
        a = train.train(tiny(), 3)
        b = train.train(tiny(), 3)
        for la, lb in zip(a[1], b[1]):
            np.testing.assert_array_equal(la["weights"], lb["weights"])

    def test_json_round_trip_scores_the_same(self):
        data = tiny()
        kind, layers, points, aps = train.train(data, 0)
        doc = json.loads(json.dumps(train.head_json(kind, layers, points, aps, "m", "d", 0)))
        back = train.from_json(doc)
        x = data["embedding"][:50]
        np.testing.assert_allclose(train.logits(back, x), train.logits(layers, x), atol=1e-4)
        self.assertEqual(doc["embeddingDim"], 1024)
        self.assertEqual(doc["layers"][0]["inputDim"], 1024)
        self.assertEqual(set(doc["operatingPoints"]), {"LOW", "MEDIUM", "HIGH"})

    def test_mlp_has_the_documented_shape(self):
        data = tiny()
        tr = train.part(data, "train")
        layers = train.fit_mlp(tr["embedding"], tr["label"], 0)
        self.assertEqual([(l["inputDim"], l["outputDim"]) for l in layers], [(1024, 32), (32, 1)])

    def test_operating_points_count_false_positives_directly(self):
        z = np.random.default_rng(1).normal(size=20000)  # 20 000 windows = 5.42 h
        p = train.operating_points(z)
        hours = len(z) * train.WINDOW_HOURS
        for name, rate in train.POINTS.items():
            self.assertLessEqual(int((z >= p[name]).sum()), int(rate * hours), name)
            self.assertGreater(int((z >= p[name]).sum()), int(rate * hours) - 2, name)  # and not far below it
        self.assertLess(p["HIGH"], p["MEDIUM"])
        self.assertLess(p["MEDIUM"], p["LOW"])  # fewer false alarms means a higher threshold


if __name__ == "__main__":
    unittest.main()
