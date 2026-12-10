#!/usr/bin/env python3
"""Builds the bell training set: YAMNet embeddings of bell and not-bell windows (F50b).

Positives are strike-aligned windows of the real bells (golden/youtube_bell, golden/bell_close_fr107, plus any
clip listed under "extra" in the config) mixed over background sound at 20, 10, 5, 0 and -5 dB SNR, with gain,
a time shift inside the window, clipping and a synthetic room reverb. Negatives are FSD50K clips (fsd50k.py),
`:testing:fixtures:bellBackgrounds` ambience and distractors (whistle, claps, horn) and the speech before the bell
in bell_close_fr107. Every window goes through the two-output YAMNet (expose_embedding.py) for its 1024 embedding.

Splits are by source, never by window, because windows overlap:
  * FSD50K clips split by uploader (`fsd50k:<uploader>`), ambience by seed, distractors by file.
  * A positive's source is `<bell>+<background source>` and it takes its background's split.
  * `holdoutBell` is only ever mixed over test backgrounds, so that clip appears in `test` alone.
The time base is the sample index of a 16 kHz clip, as everywhere in BellLap. Same seed, same bytes.

Usage: dataset.py --model build/yamnet_emb.tflite [--config ml/bell/dataset.json] [--out build/bell-dataset]
Writes OUT/examples.parquet, OUT/manifest.json and OUT/inventory.png, and ml/bell/ATTRIBUTION.md for FSD50K.
"""
import argparse
import functools
import hashlib
import json
import pathlib
import sys

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import fsd50k  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parents[2]
RATE = 16000
WINDOW = 15600
EMBEDDING_DIM = 1024
# YamnetClassMap.BELL_FAMILY in :audio:bell; the base score the head has to beat.
BELL_FAMILY = {
    "Bell", "Church bell", "Jingle bell", "Bicycle bell", "Cowbell", "Tubular bells", "Chime", "Wind chime",
    "Tuning fork", "Change ringing (campanology)", "Ding", "Ding-dong", "Doorbell", "Telephone bell ringing",
    "Alarm clock",
}
RMS_TARGET = 0.1
LICENCE_NAMES = {"CC0": "CC0 1.0", "CC-BY": "CC BY 3.0"}
SPLITS = ("train", "val", "test")


@functools.lru_cache(maxsize=256)
def load_wav(path: pathlib.Path) -> np.ndarray:
    return fsd50k.read_wav(path.read_bytes())


def sha_file(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def split_of(key: str, cfg: dict) -> str:
    """Stable split for a source key: a hash of the seed and the key, so it never depends on set order."""
    h = int(hashlib.sha256(f"{cfg['seed']}:{key}".encode()).hexdigest()[:8], 16) / 2**32
    frac = cfg["split"]
    return "train" if h < frac["train"] else "val" if h < frac["train"] + frac["val"] else "test"


def window_at(x: np.ndarray, start: int, wrap: bool = False) -> np.ndarray:
    """WINDOW samples from `start`. Past either end it is zero (a bell clip) or wraps (a background)."""
    idx = np.arange(start, start + WINDOW)
    if wrap:
        return x[idx % len(x)]
    out = np.zeros(WINDOW, dtype=np.float32)
    ok = (idx >= 0) & (idx < len(x))
    out[ok] = x[idx[ok]]
    return out


def reverb(x: np.ndarray, rt60: float, rng: np.random.Generator) -> np.ndarray:
    """Direct sound plus an exponentially decaying noise tail, the cheap model of a room."""
    n = int(rt60 * RATE)
    tail = rng.standard_normal(n) * np.exp(-6.9 * np.arange(n) / n)
    tail *= 0.5 / np.sqrt(np.sum(tail**2))
    ir = np.concatenate([[1.0], tail])
    size = 1 << int(np.ceil(np.log2(len(x) + len(ir))))
    y = np.fft.irfft(np.fft.rfft(x, size) * np.fft.rfft(ir, size), size)[: len(x)]
    return y.astype(np.float32)


def power(x: np.ndarray) -> float:
    return float(np.mean(x.astype(np.float64) ** 2))


def finish(mix: np.ndarray, rng: np.random.Generator, cfg: dict):
    """Level, drive and clip a mixture the same way for positives and negatives, so level is no shortcut."""
    gain_db = rng.uniform(*cfg["gainDb"])
    clipped = bool(rng.random() < cfg["clipProbability"])
    if clipped:
        gain_db += rng.uniform(*cfg["clipDriveDb"])
    gain = RMS_TARGET / max(np.sqrt(power(mix)), 1e-9) * 10 ** (gain_db / 20)
    out = np.clip(mix * gain, -1.0, 1.0)
    return np.round(out * 32767).astype(np.int16), float(gain), clipped


def mix_positive(bell, strike, background, snr_db, rng, cfg):
    """Bell window (strike at sample `strike`) over a background at snr_db. Returns int16, gain, clipped, snr."""
    if rng.random() < cfg["reverbProbability"]:
        bell = reverb(bell, rng.uniform(*cfg["rt60S"]), rng)
    ringing = bell[strike:]
    bell_power, bg_power = power(ringing), power(background)
    if bell_power < 1e-12:
        return None
    scale = np.sqrt(bell_power / 10 ** (snr_db / 10) / max(bg_power, 1e-12))
    samples, gain, clipped = finish(bell + background * scale, rng, cfg)
    return samples, gain, clipped


class Source:
    """One thing negatives or backgrounds are cut from: an id, a split, a licence and its audio (read on use)."""

    def __init__(self, key, split, licence, path, clip="", kind=""):
        self.key, self.split, self.licence, self.path, self.clip, self.kind = key, split, licence, path, clip, kind

    @property
    def audio(self):
        return load_wav(self.path)


def gather(cfg, bg_dir, fsd_dir, real_dir, extra_dir):
    """Reads every input that exists. Returns bells, negative sources, background sources, and what is missing."""
    missing, bells, negatives, backgrounds = [], {}, [], []

    for name in cfg["bells"]:
        wav = real_dir / name / f"{name}.wav"
        labels = real_dir / name / "labels.json"
        if not wav.exists() or not labels.exists():
            missing.append(f"bell:{name}")
            continue
        onsets = [n / 1e9 for n in json.loads(labels.read_text())["bellOnsetsNs"]]
        bells[name] = {"audio": load_wav(wav), "onsets": onsets, "sha": sha_file(wav)}
    for item in cfg.get("extra", []):
        path = extra_dir / item["file"]
        if not path.exists():
            missing.append(f"extra:{item['file']}")
        elif item["kind"] == "bell":
            bells[item["name"]] = {"audio": load_wav(path), "onsets": item["onsetsS"], "sha": sha_file(path)}
        else:
            negatives.append(Source(f"extra:{item['name']}", split_of(item["name"], cfg), "own", path, kind="extra"))

    index = bg_dir / "index.json"
    if index.exists():
        for e in json.loads(index.read_text()):
            audio = bg_dir / e["file"]
            if e["kind"] == "ambience":
                s = e["seed"]
                split = "test" if s in cfg["ambienceTestSeeds"] else "val" if s in cfg["ambienceValSeeds"] else "train"
                src = Source(f"ambience:{s}", split, "own", audio, kind="ambience")
                negatives.append(src)
                backgrounds.append(src)
            else:
                stem = pathlib.Path(e["file"]).stem
                negatives.append(Source(f"distractor:{stem}", split_of(stem, cfg), "own", audio, kind=e["kind"]))
    else:
        missing.append("bellBackgrounds")

    catalog = fsd_dir / "catalog.json"
    clips = []
    if catalog.exists():
        for c in json.loads(catalog.read_text()):
            clips.append(dict(c, path=fsd_dir / "clips16k" / f"{c['id']}.wav"))
    else:
        missing.append("fsd50k")
    return bells, negatives, backgrounds, clips, missing


def build(cfg, embed, bg_dir, fsd_dir, real_dir, extra_dir, keep_audio=None):
    """The examples as a list of dicts (embedding filled by `embed`) and the list of CC-BY clip ids used."""
    bells, negatives, backgrounds, clips, missing = gather(cfg, bg_dir, fsd_dir, real_dir, extra_dir)
    rows, audio_sha = [], hashlib.sha256()
    counter = [0]

    def add(samples, **row):
        counter[0] += 1
        audio_sha.update(samples.tobytes())
        audio_sha.update(f"{row['source']}|{row['split']}|{row['label']}|{row['snr_db']}|{row['gain']:.6f}".encode())
        row["embedding"], row["base_score"] = embed(samples.astype(np.float32) / 32768.0)
        rows.append(row)
        if keep_audio is not None:
            keep_audio(samples, row)

    def rng_for(n):
        return np.random.default_rng([cfg["seed"], n])

    used_clips = set()
    fsd_sources = []
    for c in clips:
        s = Source(f"fsd50k:{c['uploader']}", split_of(f"fsd50k:{c['uploader']}", cfg), c["licence"], c["path"], clip=c["id"], kind="fsd50k")
        fsd_sources.append(s)
        negatives.append(s)
    pool = backgrounds + fsd_sources
    pools = {sp: [s for s in pool if s.split == sp] for sp in SPLITS}

    # Negatives: one source at a time, in a fixed order.
    for src in sorted(negatives, key=lambda s: (s.kind, s.key, s.clip)):
        if src.kind == "ambience":
            n = cfg["ambienceWindowsPerSeed"]
        elif src.kind == "fsd50k":
            n = cfg["fsd50kWindowsPerClip"][src.split]
        else:
            n = cfg["distractorWindowsPerFile"]
        for _ in range(n):
            rng = rng_for(counter[0])
            if src.kind in ("whistle", "clap", "horn"):  # the event starts 0.6 s in; keep it inside the window
                start = int(rng.integers(0, int(0.6 * RATE)))
            else:
                start = int(rng.integers(0, max(1, len(src.audio) - WINDOW + 1)))
            seg = window_at(src.audio, start, wrap=True)
            samples, gain, clipped = finish(seg, rng, cfg)
            add(samples, source=src.key, background=src.clip, licence=src.licence, split=src.split, label=0,
                snr_db=np.nan, gain=gain, clipped=clipped, bell="", seed=int(counter[0]), kind=src.kind)
            if src.kind == "fsd50k" and src.licence == "CC-BY":
                used_clips.add(src.clip)

    # Speech before the bell: a negative that shares the bell's recording and so its split.
    for name, until in cfg.get("speechBeforeBellS", {}).items():
        if name not in bells:
            continue
        audio = bells[name]["audio"][: int(until * RATE)]
        split = "test" if name == cfg["holdoutBell"] else split_of(f"speech:{name}", cfg)
        for _ in range(cfg["speechWindows"]):
            rng = rng_for(counter[0])
            seg = window_at(audio, int(rng.integers(0, max(1, len(audio) - WINDOW + 1))), wrap=True)
            samples, gain, clipped = finish(seg, rng, cfg)
            add(samples, source=f"speech:{name}", background="", licence="own", split=split, label=0,
                snr_db=np.nan, gain=gain, clipped=clipped, bell="", seed=int(counter[0]), kind="speech")

    # Positives: strike-aligned windows over backgrounds. The held-out bell only sees test backgrounds.
    for name in sorted(bells):
        bell = bells[name]
        eligible = pools["test"] if name == cfg["holdoutBell"] else pool
        if not eligible or not bell["onsets"]:
            missing.append(f"backgrounds-for:{name}")
            continue
        eligible = sorted(eligible, key=lambda s: (s.key, s.clip))
        for snr in cfg["snrDb"]:
            for k in range(cfg["positivesPerSnr"]):
                rng = rng_for(counter[0])
                onset = int(bell["onsets"][k % len(bell["onsets"])] * RATE)
                strike = int(rng.uniform(*cfg["strikeOffsetS"]) * RATE)  # time shift: where the strike sits
                seg = window_at(bell["audio"], onset - strike)
                src = eligible[int(rng.integers(len(eligible)))]
                bg = window_at(src.audio, int(rng.integers(0, len(src.audio))), wrap=True)
                made = mix_positive(seg, strike, bg, snr, rng, cfg)
                if made is None:
                    continue
                samples, gain, clipped = made
                add(samples, source=f"{name}+{src.key}", background=src.clip, licence=src.licence,
                    split="test" if name == cfg["holdoutBell"] else src.split, label=1, snr_db=float(snr),
                    gain=gain, clipped=clipped, bell=name, seed=int(counter[0]), kind="bell", strike=strike)
                if src.kind == "fsd50k" and src.licence == "CC-BY":
                    used_clips.add(src.clip)
    meta = {"audioSha": audio_sha.hexdigest(), "missing": sorted(set(missing)),
            "bellShas": {n: b["sha"] for n, b in sorted(bells.items())}}
    return rows, sorted(used_clips, key=int), clips, meta


def check_splits(rows, holdout):
    """No source in two splits, and the held-out bell nowhere but test."""
    seen = {}
    for r in rows:
        if seen.setdefault(r["source"], r["split"]) != r["split"]:
            raise SystemExit(f"source {r['source']} sits in {seen[r['source']]} and {r['split']}")
        if r["bell"] == holdout and r["split"] != "test":
            raise SystemExit(f"held-out bell {holdout} leaked into {r['split']}")


def counts(rows):
    def tally(keyfn):
        out = {}
        for r in rows:
            k = keyfn(r)
            out[k] = out.get(k, 0) + 1
        return dict(sorted(out.items()))

    return {
        "total": len(rows),
        "bySplit": tally(lambda r: r["split"]),
        "byLabel": tally(lambda r: str(r["label"])),
        "bySnrDb": tally(lambda r: "none" if np.isnan(r["snr_db"]) else f"{r['snr_db']:+g}"),
        "bySplitLabel": tally(lambda r: f"{r['split']}/{r['label']}"),
        "bySplitSnrDb": tally(lambda r: f"{r['split']}/{'none' if np.isnan(r['snr_db']) else format(r['snr_db'], '+g')}"),
        "byKind": tally(lambda r: r["kind"]),
        "sources": len({r["source"] for r in rows}),
    }


def write_attribution(path, used_ids, clips):
    by_id = {c["id"]: c for c in clips}
    lines = [
        "# FSD50K clips used under CC BY 3.0",
        "",
        "The bell training set (`ml/bell/dataset.py`) uses these Freesound clips from "
        "[FSD50K](https://zenodo.org/records/4060432). Each is licensed CC BY 3.0 by its uploader. "
        "Regenerated by `dataset.py`; do not edit by hand.",
        "",
        f"{len(used_ids)} clips.",
        "",
        "| Clip | Title | Uploader |",
        "| --- | --- | --- |",
    ]
    for i in used_ids:
        c = by_id[i]
        title = c["title"].replace("|", "/").replace("\n", " ")
        lines.append(f"| [{i}]({c['url']}) | {title} | {c['uploader'].replace('|', '/')} |")
    pathlib.Path(path).write_text("\n".join(lines) + "\n")


def spectrogram(x, height=128, width=256):
    from PIL import Image
    n, hop = 512, 256
    x = np.pad(x.astype(np.float32), (0, max(0, n - len(x))))
    frames = np.stack([x[i:i + n] * np.hanning(n) for i in range(0, len(x) - n + 1, hop)])
    mag = np.log10(np.abs(np.fft.rfft(frames, axis=1)).T[::-1] + 1e-4)
    lo, hi = np.percentile(mag, 5), mag.max()
    img = np.clip((mag - lo) / max(hi - lo, 1e-6), 0, 1)
    stops = np.array([[0, 0, 20], [90, 20, 110], [220, 80, 40], [255, 240, 150]], dtype=np.float32)
    pos = img * (len(stops) - 1)
    lo_i = np.minimum(pos.astype(int), len(stops) - 2)
    rgb = stops[lo_i] * (1 - (pos - lo_i))[..., None] + stops[lo_i + 1] * (pos - lo_i)[..., None]
    return Image.fromarray(rgb.astype(np.uint8)).resize((width, height), Image.BILINEAR)


def inventory(path, tiles):
    """tiles: [(title, audio, tick_s or None)]. A grid, 4 across, one spectrogram each, strike marked in green."""
    from PIL import Image, ImageDraw
    w, h, pad, label_h, cols = 256, 128, 6, 14, 4
    rows = (len(tiles) + cols - 1) // cols
    sheet = Image.new("RGB", (cols * (w + pad) + pad, rows * (h + label_h + pad) + pad), (24, 24, 24))
    d = ImageDraw.Draw(sheet)
    for i, (title, audio, tick) in enumerate(tiles):
        x0 = pad + (i % cols) * (w + pad)
        y0 = pad + (i // cols) * (h + label_h + pad)
        d.text((x0, y0), title[:44], fill=(235, 235, 235))
        sheet.paste(spectrogram(audio, h, w), (x0, y0 + label_h))
        if tick is not None:
            tx = x0 + int(tick * RATE / max(len(audio), 1) * w)
            d.line([(tx, y0 + label_h), (tx, y0 + label_h + 12)], fill=(60, 255, 90), width=2)
    sheet.save(path)


def make_embedder(model):
    """embed(x) -> (1024 embedding, base YAMNet bell-family score): the max of the family's classes, as the app's
    YamnetClassMap.bellScore does. Output 0 is the base model's, bit for bit (expose_embedding.py)."""
    import zipfile
    from ai_edge_litert.interpreter import Interpreter
    with zipfile.ZipFile(model) as z:
        names = z.read("yamnet_label_list.txt").decode().strip().splitlines()
    family = [i for i, n in enumerate(names) if n in BELL_FAMILY]
    if len(family) != len(BELL_FAMILY):
        raise SystemExit(f"{model}: label list has {len(family)} of the {len(BELL_FAMILY)} bell-family classes")
    it = Interpreter(model_path=str(model))
    it.allocate_tensors()
    inp = it.get_input_details()[0]["index"]
    outs = it.get_output_details()
    if len(outs) != 2:
        raise SystemExit(f"{model}: expected the two-output model from expose_embedding.py, got {len(outs)} outputs")

    def embed(x):
        it.set_tensor(inp, x.astype("<f4"))
        it.invoke()
        e = it.get_tensor(outs[1]["index"]).reshape(-1)
        if e.size != EMBEDDING_DIM:
            raise SystemExit(f"embedding has {e.size} values, expected {EMBEDDING_DIM}")
        scores = it.get_tensor(outs[0]["index"]).reshape(-1)
        return e.astype(np.float32), float(scores[family].max())

    return embed


def write_parquet(path, rows):
    import pyarrow as pa
    import pyarrow.parquet as pq
    cols = {k: [r[k] for r in rows] for k in ("source", "background", "licence", "split", "label", "snr_db", "gain", "clipped", "bell", "seed", "kind", "base_score")}
    cols["label"] = pa.array(cols["label"], pa.int8())
    cols["snr_db"] = pa.array([None if np.isnan(v) else v for v in cols["snr_db"]], pa.float32())
    cols["gain"] = pa.array(cols["gain"], pa.float32())
    cols["base_score"] = pa.array(cols["base_score"], pa.float32())
    emb = pa.FixedSizeListArray.from_arrays(pa.array(np.concatenate([r["embedding"] for r in rows]), pa.float32()), EMBEDDING_DIM)
    pq.write_table(pa.table({**cols, "embedding": emb}), path, compression="zstd")


def run(cfg, embed, out, bg_dir, fsd_dir, real_dir, extra_dir, attribution, model_sha="", png=True):
    out.mkdir(parents=True, exist_ok=True)
    shown = {"pos": [], "neg": {}}

    def keep(samples, row):
        x = samples.astype(np.float32) / 32768.0
        if row["label"] == 1 and row["snr_db"] == 0 and sum(p[0].startswith(f"+ {row['bell']}") for p in shown["pos"]) < 2:
            shown["pos"].append((f"+ {row['bell']} on {row['source'].split('+')[1]} 0dB", x, row["strike"] / RATE))
        elif row["label"] == 0 and row["kind"] not in shown["neg"] and len(shown["neg"]) < 3:
            shown["neg"][row["kind"]] = (f"- {row['source']}", x, None)

    rows, used, clips, meta = build(cfg, embed, bg_dir, fsd_dir, real_dir, extra_dir, keep_audio=keep)
    if not rows:
        raise SystemExit("no examples: no input was found")
    check_splits(rows, cfg["holdoutBell"])
    write_parquet(out / "examples.parquet", rows)
    if clips:
        write_attribution(attribution, used, clips)
    inputs = {"model": model_sha, "bells": meta["bellShas"]}
    if (fsd_dir / "catalog.json").exists():
        inputs["fsd50kCatalog"] = sha_file(fsd_dir / "catalog.json")
        inputs["fsd50kRecord"] = {k: v["md5"] for k, v in json.loads((fsd_dir / "record.json").read_text()).items()}
    if (bg_dir / "index.json").exists():
        inputs["bellBackgrounds"] = sha_file(bg_dir / "index.json")
    manifest = {
        "schemaVersion": 1, "config": cfg, "inputs": inputs, "audioSha": meta["audioSha"],
        "counts": counts(rows),
        "sourcesMissing": meta["missing"],
        "status": "complete" if not meta["missing"] else "inconclusive: missing " + ", ".join(meta["missing"]),
        "ccByClipsUsed": len(used),
    }
    text = json.dumps(manifest, indent=1, sort_keys=True) + "\n"
    (out / "manifest.json").write_text(text)
    if png:
        tiles = [t for t in shown["pos"]] + list(shown["neg"].values())
        inventory(out / "inventory.png", tiles + inventory_sources(cfg, bg_dir, fsd_dir, real_dir))
    return hashlib.sha256(text.encode()).hexdigest(), manifest


def inventory_sources(cfg, bg_dir, fsd_dir, real_dir):
    """One tile per source kind: each bell with its strikes, the speech, each ambience seed, each distractor kind
    and six FSD50K clips from different uploaders."""
    tiles = []
    for name in cfg["bells"]:
        wav = real_dir / name / f"{name}.wav"
        if wav.exists():
            tiles.append((f"bell {name}", load_wav(wav)[: 7 * RATE], None))
    index = bg_dir / "index.json"
    if index.exists():
        seen = set()
        for e in json.loads(index.read_text()):
            if e["kind"] != "ambience" and e["kind"] in seen:
                continue
            seen.add(e["kind"])
            tiles.append((f"{e['kind']} {pathlib.Path(e['file']).stem}", load_wav(bg_dir / e["file"])[: 4 * RATE], None))
    catalog = fsd_dir / "catalog.json"
    if catalog.exists():
        seen_up = set()
        for c in json.loads(catalog.read_text()):
            if c["uploader"] in seen_up:
                continue
            seen_up.add(c["uploader"])
            if len(seen_up) % 400 == 1 and len(seen_up) <= 2001:
                tiles.append((f"fsd50k {c['id']} {c['labels'][0]}", load_wav(fsd_dir / "clips16k" / f"{c['id']}.wav")[: 4 * RATE], None))
    return tiles


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--model", required=True, help="yamnet_emb.tflite from expose_embedding.py")
    ap.add_argument("--config", default=str(ROOT / "ml/bell/dataset.json"))
    ap.add_argument("--out", default=str(ROOT / "build/bell-dataset"))
    ap.add_argument("--backgrounds", default=str(ROOT / "build/bell-backgrounds"))
    ap.add_argument("--fsd50k", default=str(ROOT / "build/fsd50k"))
    ap.add_argument("--real", default=str(ROOT / "testing/fixtures/real"))
    ap.add_argument("--extra", default=str(ROOT / "ml/bell/extra"))
    ap.add_argument("--attribution", default=str(ROOT / "ml/bell/ATTRIBUTION.md"))
    ap.add_argument("--seed", type=int, help="overrides the config seed")
    ap.add_argument("--holdout", help="overrides the config's holdoutBell (leave-one-bell-out runs); `none` trains on every bell")
    args = ap.parse_args(argv)
    cfg = json.loads(pathlib.Path(args.config).read_text())
    if args.seed is not None:
        cfg["seed"] = args.seed
    if args.holdout == "none":  # every bell trains; no bell is unseen (the head to ship, not an evaluation)
        cfg["holdoutBell"] = None
    elif args.holdout:
        if args.holdout not in cfg["bells"]:
            raise SystemExit(f"--holdout {args.holdout} is not in bells {cfg['bells']}")
        cfg["holdoutBell"] = args.holdout
    sha, manifest = run(cfg, make_embedder(args.model), pathlib.Path(args.out), pathlib.Path(args.backgrounds),
                        pathlib.Path(args.fsd50k), pathlib.Path(args.real), pathlib.Path(args.extra),
                        pathlib.Path(args.attribution), model_sha=sha_file(pathlib.Path(args.model)))
    print(json.dumps(manifest["counts"], indent=1))
    print(f"status: {manifest['status']}")
    print(f"manifest sha256: {sha}")


if __name__ == "__main__":
    main(sys.argv[1:])
