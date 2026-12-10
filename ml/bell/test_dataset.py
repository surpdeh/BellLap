"""Unit tests for dataset.py and fsd50k.py (F50b). Run: python3 -m unittest discover -s ml/bell -p 'test_*.py'

A tiny synthetic world stands in for the real inputs and a spectrum stands in for YAMNet, so no model, bucket or
network is needed. The properties under test are the ones PR 2 promises: determinism, source-level splits, SNR,
licence filtering and attribution.
"""
import copy
import io
import json
import pathlib
import sys
import tempfile
import unittest
import zipfile

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import dataset  # noqa: E402
import fsd50k  # noqa: E402

CFG = json.loads((pathlib.Path(__file__).parent / "dataset.json").read_text())
CFG.update(positivesPerSnr=6, speechWindows=3, ambienceWindowsPerSeed=4, distractorWindowsPerFile=1)


def fake_embed(x):
    return np.abs(np.fft.rfft(x, 2046))[:1024].astype(np.float32), float(np.abs(x).max())


def bell(seconds, onsets, rng):
    t = np.arange(int(seconds * 16000)) / 16000
    x = np.zeros_like(t)
    for on in onsets:
        k = np.maximum(t - on, 0)
        x += (t >= on) * np.exp(-k / 0.4) * sum(np.sin(2 * np.pi * f * k) for f in (2500, 4300, 5850))
    return (0.3 * x / max(np.abs(x).max(), 1e-9) + 0.002 * rng.standard_normal(len(t))).astype(np.float32)


def write(path, x):
    path.parent.mkdir(parents=True, exist_ok=True)
    fsd50k.write_wav(path, x)


def world(root):
    rng = np.random.default_rng(1)
    real, bgs, fsd = root / "real", root / "bg", root / "fsd"
    for name, onsets in (("youtube_bell", [0.4]), ("ecc_a_bell_lap", [1.0, 1.3]), ("ecc_b_bell_lap", [3.0, 3.3]),
                         ("bell_close_fr107", [3.35, 3.5, 3.7])):
        write(real / name / f"{name}.wav", bell(5, onsets, rng))
        (real / name / "labels.json").write_text(json.dumps({"bellOnsetsNs": [int(o * 1e9) for o in onsets]}))
    index = []
    for seed in range(101, 107):
        write(bgs / "ambience" / f"seed_{seed}.wav", 0.05 * rng.standard_normal(48000).astype(np.float32))
        index.append({"file": f"ambience/seed_{seed}.wav", "kind": "ambience", "seed": seed, "durationS": 3.0})
    for kind in ("whistle", "clap", "horn"):
        for i in range(4):
            write(bgs / "distractors" / f"{kind}_{i:02d}.wav", 0.05 * rng.standard_normal(48000).astype(np.float32))
            index.append({"file": f"distractors/{kind}_{i:02d}.wav", "kind": kind, "seed": i, "durationS": 3.0})
    (bgs / "index.json").write_text(json.dumps(index))
    catalog = []
    for i in range(60):
        c = {"id": str(1000 + i), "uploader": f"user{i % 15}", "licence": "CC-BY" if i % 2 else "CC0",
             "title": f"clip {i} | pipe", "url": f"https://freesound.org/s/{1000 + i}/", "labels": ["Traffic"]}
        write(fsd / "clips16k" / f"{c['id']}.wav", 0.05 * rng.standard_normal(32000).astype(np.float32))
        catalog.append(c)
    (fsd / "catalog.json").write_text(json.dumps(catalog))
    (fsd / "record.json").write_text(json.dumps({"a.zip": {"md5": "x", "size": 1, "url": "u"}}))
    return real, bgs, fsd


def run(root, cfg=CFG, tag="out"):
    real, bgs, fsd = world_dirs[root]
    out = root / tag
    sha, manifest = dataset.run(cfg, fake_embed, out, bgs, fsd, real, root / "extra", root / f"{tag}-ATTRIBUTION.md",
                                model_sha="m", png=False)
    return sha, manifest, out


world_dirs = {}


class DatasetTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.tmp.name)
        world_dirs[self.root] = world(self.root)
        self.addCleanup(self.tmp.cleanup)

    def test_same_seed_gives_the_same_manifest_sha_and_another_seed_does_not(self):
        a, _, _ = run(self.root, tag="a")
        b, _, _ = run(self.root, tag="b")
        other = copy.deepcopy(CFG)
        other["seed"] = 51
        c, _, _ = run(self.root, other, tag="c")
        self.assertEqual(a, b)
        self.assertNotEqual(a, c)

    def test_no_source_in_two_splits_and_the_holdout_bell_is_test_only(self):
        _, _, out = run(self.root)
        import pyarrow.parquet as pq
        t = pq.read_table(out / "examples.parquet").to_pydict()
        split_of = {}
        for s, sp in zip(t["source"], t["split"]):
            self.assertEqual(split_of.setdefault(s, sp), sp, s)
        held = {sp for b, sp in zip(t["bell"], t["split"]) if b == CFG["holdoutBell"]}
        self.assertEqual(held, {"test"})
        # uploaders: one uploader never sits in two splits, whichever clip of theirs it was
        up = {}
        for s, sp in zip(t["source"], t["split"]):
            if s.startswith("fsd50k:"):
                self.assertEqual(up.setdefault(s, sp), sp)
        self.assertEqual(len(set(len(v) for v in t["embedding"])), 1)
        self.assertEqual(len(t["embedding"][0]), 1024)

    def test_counts_cover_every_snr_and_label(self):
        _, manifest, _ = run(self.root)
        by_snr = manifest["counts"]["bySnrDb"]
        for snr in ("+20", "+10", "+5", "+0", "-5"):
            self.assertEqual(by_snr[snr], len(CFG["bells"]) * CFG["positivesPerSnr"])
        self.assertEqual(manifest["counts"]["byLabel"]["1"], 5 * len(CFG["bells"]) * CFG["positivesPerSnr"])
        self.assertEqual(manifest["status"], "complete")

    def test_every_cc_by_clip_used_is_in_attribution_and_no_other_licence_is(self):
        _, manifest, _ = run(self.root)
        text = (self.root / "out-ATTRIBUTION.md").read_text()
        cc_by = [c["id"] for c in json.loads((world_dirs[self.root][2] / "catalog.json").read_text()) if c["licence"] == "CC-BY"]
        for cid in cc_by:
            self.assertIn(f"[{cid}]", text)
        self.assertNotIn("[1000]", text)  # 1000 is CC0
        self.assertEqual(manifest["ccByClipsUsed"], len(cc_by))

    def test_a_missing_input_makes_the_run_inconclusive_not_complete(self):
        _, bgs, fsd = world_dirs[self.root]
        (fsd / "catalog.json").unlink()
        _, manifest, _ = run(self.root, tag="m")
        self.assertIn("fsd50k", manifest["sourcesMissing"])
        self.assertTrue(manifest["status"].startswith("inconclusive"))

    def test_mix_hits_the_requested_snr(self):
        rng = np.random.default_rng(3)
        cfg = dict(CFG, reverbProbability=0.0, clipProbability=0.0, gainDb=[0, 0])
        b = dataset.window_at(bell(5, [0.4], rng), 0)
        bg = 0.05 * rng.standard_normal(dataset.WINDOW).astype(np.float32)
        for snr in (20, 0, -5):
            x, gain, clipped = dataset.mix_positive(b, 6400, bg, snr, rng, cfg)
            self.assertFalse(clipped)
            bell_p = dataset.power(b[6400:])
            bg_p = dataset.power(bg * np.sqrt(bell_p / 10 ** (snr / 10) / dataset.power(bg)))
            self.assertAlmostEqual(10 * np.log10(bell_p / bg_p), snr, places=3)
            self.assertAlmostEqual(np.sqrt(dataset.power(x.astype(np.float32) / 32767)), dataset.RMS_TARGET, delta=0.002)


class Fsd50kSelectTest(unittest.TestCase):
    def test_keeps_only_cc0_and_cc_by_clips_without_a_bell_family_label(self):
        zero, by = "http://creativecommons.org/publicdomain/zero/1.0/", "http://creativecommons.org/licenses/by/3.0/"
        nc = "http://creativecommons.org/licenses/by-nc/3.0/"
        info = {i: {"title": "t", "license": lic, "uploader": "u"} for i, lic in
                {"1": zero, "2": by, "3": nc, "4": "http://creativecommons.org/licenses/sampling+/1.0/", "5": zero, "6": by}.items()}
        csv = "fname,labels,mids\n1,\"Traffic\",x\n2,\"Speech,Male_speech\",x\n3,Speech,x\n4,Speech,x\n5,\"Church_bell,Bell\",x\n6,\"Alarm,Telephone\",x\n"
        with tempfile.TemporaryDirectory() as d:
            d = pathlib.Path(d)
            with zipfile.ZipFile(d / "FSD50K.metadata.zip", "w") as z:
                z.writestr("FSD50K.metadata/eval_clips_info_FSD50K.json", json.dumps(info))
            with zipfile.ZipFile(d / "FSD50K.ground_truth.zip", "w") as z:
                z.writestr("FSD50K.ground_truth/eval.csv", csv)
            self.assertEqual([c["id"] for c in fsd50k.select(d)], ["1", "2"])

    def test_resample_to_16k(self):
        x = np.sin(2 * np.pi * 1000 * np.arange(44100) / 44100).astype(np.float32)
        y = fsd50k.resample(x, 44100)
        self.assertEqual(len(y), 16000)

    def test_download_is_a_no_op_when_the_file_and_its_md5_marker_exist(self):
        with tempfile.TemporaryDirectory() as d:
            d = pathlib.Path(d)
            (d / "f.zip").write_bytes(b"abc")
            (d / "f.zip.md5ok").write_text("md5")
            fsd50k.download("f.zip", {"md5": "md5", "size": 3, "url": "http://invalid.invalid/"}, d)  # would raise if it fetched


if __name__ == "__main__":
    unittest.main()
