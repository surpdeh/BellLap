#!/usr/bin/env python3
"""Downloads the FSD50K eval split from zenodo.org and prepares the bell-free CC0 and CC-BY clips (F50b).

FSD50K (https://zenodo.org/records/4060432) labels each Freesound clip with AudioSet classes and carries its own
licence. BellLap uses the eval split only (10,231 clips, 6.3 GB) and keeps a clip when
  - its licence is CC0 or CC-BY (CC-BY-NC and Sampling+ are dropped), and
  - none of its labels is in the bell family (the bells YAMNet knows, plus FSD50K's generic `Alarm`).
That leaves 7,678 clips (measured). Each is resampled to 16 kHz mono int16 under DEST/clips16k/<id>.wav, and
DEST/catalog.json lists id, uploader, licence, title, url and labels for dataset.py.

Every file is checked against the md5 in the Zenodo record. A rerun with the files present downloads nothing.
Downloads resume from a .part file with a byte range. If zenodo.org is refused, request the host; never mirror.

Usage: fsd50k.py [--dest build/fsd50k] [--limit N]
"""
import argparse
import csv
import hashlib
import json
import pathlib
import subprocess
import sys
import urllib.request
import wave
import zipfile

import numpy as np

RECORD_URL = "https://zenodo.org/api/records/4060432"
FILES = [
    "FSD50K.metadata.zip",
    "FSD50K.ground_truth.zip",
    "FSD50K.eval_audio.z01",
    "FSD50K.eval_audio.zip",
]
RATE = 16000
SOURCE_RATE_HINT = 44100
CHUNK = 1 << 20

# Labels as FSD50K writes them. These are YAMNetBellFamily (audio/bell YamnetClassMap) plus the generic Alarm class.
# Removing Alarm takes the licence-clean eval set from 8,403 clips to 7,678, the count the F50 plan measured.
BELL_FAMILY = {
    "Bell", "Church_bell", "Jingle_bell", "Bicycle_bell", "Cowbell", "Tubular_bells", "Chime", "Wind_chime",
    "Tuning_fork", "Change_ringing_(campanology)", "Ding", "Ding-dong", "Doorbell", "Telephone_bell_ringing",
    "Alarm_clock", "Alarm",
}
LICENCES = {
    "http://creativecommons.org/publicdomain/zero/1.0/": "CC0",
    "http://creativecommons.org/licenses/by/3.0/": "CC-BY",
}


def md5sum(path: pathlib.Path) -> str:
    h = hashlib.md5()
    with open(path, "rb") as f:
        while block := f.read(CHUNK):
            h.update(block)
    return h.hexdigest()


def record(dest: pathlib.Path) -> dict:
    """name -> {md5, size, url} from the Zenodo record, cached so an offline rerun still works."""
    cache = dest / "record.json"
    if cache.exists():
        return json.loads(cache.read_text())
    with urllib.request.urlopen(RECORD_URL, timeout=60) as r:
        doc = json.load(r)
    files = {
        f["key"]: {"md5": f["checksum"].removeprefix("md5:"), "size": f["size"], "url": f["links"]["self"]}
        for f in doc["files"]
        if f["key"] in FILES
    }
    missing = set(FILES) - set(files)
    if missing:
        raise SystemExit(f"Zenodo record has no {sorted(missing)}")
    cache.write_text(json.dumps(files, indent=1))
    return files


def download(name: str, meta: dict, dest: pathlib.Path) -> None:
    final = dest / name
    marker = dest / f"{name}.md5ok"
    if final.exists() and final.stat().st_size == meta["size"] and marker.exists() and marker.read_text() == meta["md5"]:
        print(f"{name}: present, md5 already checked")
        return
    part = dest / f"{name}.part"
    have = part.stat().st_size if part.exists() else 0
    if have < meta["size"]:
        req = urllib.request.Request(meta["url"], headers={"Range": f"bytes={have}-"})
        with urllib.request.urlopen(req, timeout=120) as r, open(part, "ab" if have else "wb") as out:
            if have and r.status != 206:
                out.seek(0)
                out.truncate()
            while block := r.read(CHUNK):
                out.write(block)
    if part.stat().st_size != meta["size"]:
        raise SystemExit(f"{name}: got {part.stat().st_size} bytes, record says {meta['size']}")
    got = md5sum(part)
    if got != meta["md5"]:
        part.unlink()
        raise SystemExit(f"{name}: md5 {got} differs from the Zenodo record {meta['md5']}; deleted, rerun to refetch")
    part.rename(final)
    marker.write_text(got)
    print(f"{name}: downloaded, md5 ok")


def read_wav(data: bytes) -> np.ndarray:
    import io
    with wave.open(io.BytesIO(data)) as w:
        if w.getsampwidth() != 2:
            raise ValueError("not 16-bit PCM")
        x = np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype(np.float32) / 32768.0
        ch = w.getnchannels()
        if ch > 1:
            x = x.reshape(-1, ch).mean(axis=1)
        return resample(x, w.getframerate())


def resample(x: np.ndarray, rate: int) -> np.ndarray:
    if rate == RATE:
        return x
    from scipy.signal import resample_poly
    g = np.gcd(rate, RATE)
    return resample_poly(x, RATE // g, rate // g).astype(np.float32)


def write_wav(path: pathlib.Path, x: np.ndarray) -> None:
    pcm = (np.clip(x, -1, 1) * 32767).astype("<i2")
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(pcm.tobytes())


def select(dest: pathlib.Path) -> list:
    """The eval clips this project may use, from the metadata alone."""
    with zipfile.ZipFile(dest / "FSD50K.metadata.zip") as z:
        info = json.loads(z.read("FSD50K.metadata/eval_clips_info_FSD50K.json"))
    with zipfile.ZipFile(dest / "FSD50K.ground_truth.zip") as z:
        rows = list(csv.DictReader(z.read("FSD50K.ground_truth/eval.csv").decode().splitlines()))
    out = []
    for r in rows:
        meta = info[r["fname"]]
        licence = LICENCES.get(meta["license"])
        labels = r["labels"].split(",")
        if licence is None or BELL_FAMILY & set(labels):
            continue
        out.append({
            "id": r["fname"], "uploader": meta["uploader"], "licence": licence, "title": meta["title"],
            "url": f"https://freesound.org/s/{r['fname']}/", "labels": labels,
        })
    return sorted(out, key=lambda c: int(c["id"]))


def prepare(dest: pathlib.Path, limit: int | None) -> list:
    chosen = select(dest)
    if limit:
        chosen = chosen[:limit]
    catalog = dest / "catalog.json"
    clips = dest / "clips16k"
    if catalog.exists() and json.loads(catalog.read_text()) == chosen and all((clips / f"{c['id']}.wav").exists() for c in chosen):
        print(f"{len(chosen)} clips already prepared")
        return chosen
    clips.mkdir(exist_ok=True)
    joined = dest / "eval_audio_joined.zip"
    if not joined.exists():  # a split archive: `zip -s 0` stitches the .z01 and .zip parts into one
        subprocess.run(["zip", "-q", "-s", "0", str(dest / "FSD50K.eval_audio.zip"), "--out", str(joined)], check=True)
    with zipfile.ZipFile(joined) as z:
        for i, c in enumerate(chosen):
            target = clips / f"{c['id']}.wav"
            if target.exists():
                continue
            write_wav(target, read_wav(z.read(f"FSD50K.eval_audio/{c['id']}.wav")))
            if i % 500 == 0:
                print(f"  prepared {i}/{len(chosen)}", flush=True)
    joined.unlink()
    catalog.write_text(json.dumps(chosen, indent=1))
    print(f"{len(chosen)} clips -> {clips}")
    return chosen


def main(argv) -> None:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--dest", default="build/fsd50k")
    ap.add_argument("--limit", type=int, help="prepare only the first N clips (testing)")
    args = ap.parse_args(argv)
    dest = pathlib.Path(args.dest)
    dest.mkdir(parents=True, exist_ok=True)
    files = record(dest)
    for name in FILES:
        download(name, files[name], dest)
    chosen = prepare(dest, args.limit)
    by = {}
    for c in chosen:
        by[c["licence"]] = by.get(c["licence"], 0) + 1
    print(f"usable clips: {len(chosen)} {by}")


if __name__ == "__main__":
    main(sys.argv[1:])
