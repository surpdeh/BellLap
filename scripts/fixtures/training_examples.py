#!/usr/bin/env python3
"""Shows a reviewer what a pull request adds to the training set, without putting any media in the public repo.

A case is a real fixture spec (testing/fixtures/real-specs/*.json) or a bell in ml/bell/dataset.json. For every case
whose labels are new or changed since the base branch, `publish` picks a few examples, draws the labels on them and
stores the sheet in the private bucket as review/<case>/<label hash>.png. CI links the sheets in a PR comment. The
links open the Cloudflare dashboard, so only someone signed in to the account sees the media. Never use presigned
or public URLs: the repo and its pull requests are public.

Usage: training_examples.py publish [--base REF]   make and upload the missing sheets (needs ffmpeg for bells, Pillow)
       training_examples.py check [--base REF]     are all the sheets in the bucket?
       training_examples.py comment [--base REF]   the same check, and prints the PR comment (nothing when no case changed)
       --base REF    compare with the merge base of REF and HEAD (default origin/main); uncommitted edits count too

Exit code: 0 done, or no case changed; 1 a sheet is missing; 2 the bucket could not be read (inconclusive).
Env: FIXTURES_CF_ACCOUNT as in r2api.py, or FIXTURES_S3_BUCKET, FIXTURES_S3_ENDPOINT and AWS_* as in fetch.sh.
"""
import argparse
import dataclasses
import hashlib
import json
import os
import pathlib
import re
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse

import r2api

ROOT = pathlib.Path(__file__).resolve().parents[2]
SPECS = "testing/fixtures/real-specs"
BELLS = "ml/bell/dataset.json"
MARKER = "<!-- belllap-training-examples -->"
LABEL_KEYS = ("flagFrames", "flagBoxes", "finishLine", "crossings", "distractors")
PER_CASE = 6
NS = 1_000_000_000


class BucketError(Exception):
    """The bucket could not be read or written, so nothing is known about the sheets."""


@dataclasses.dataclass(frozen=True)
class Case:
    name: str
    kind: str  # positive, negative, or positive and negative
    shows: str
    labels: dict
    changed: bool = False  # relabelled, rather than new

    @property
    def is_bell(self):
        return "bell" in self.labels

    @property
    def sheet_key(self):
        digest = hashlib.sha256(json.dumps(self.labels, sort_keys=True).encode()).hexdigest()[:8]
        return f"review/{self.name}/{digest}.png"


def spec_case(name, spec):
    labels = {k: spec[k] for k in LABEL_KEYS if spec.get(k)}
    if labels.get("flagFrames"):
        return Case(name, "positive", "flag shown, detector must fire", labels)
    if any(k == "furled_flag" for k, _ in labels.get("distractors", [])):
        return Case(name, "negative", "no flag shown, detector must stay silent", labels)
    if labels.get("crossings"):
        return Case(name, "positive", f"{len(labels['crossings'])} finish-line crossings", labels)
    return Case(name, "unlabelled", "no flag, distractor or crossing labels", labels)


def bell_cases(cfg):
    speech = cfg.get("speechBeforeBellS", {})
    for name in cfg["bells"]:
        labels = {"bell": name, "speechBeforeBellS": speech.get(name)}
        if name in speech:
            yield Case(name, "positive and negative", f"bell; the first {speech[name]} s, without a bell, are negatives", labels)
        else:
            yield Case(name, "positive", "bell", labels)
    for e in cfg.get("extra", []):  # its strikes are in the entry, so golden/<name>/ only needs the .wav
        labels = {"bell": e["name"], "extra": e}
        if e["kind"] == "bell":
            yield Case(e["name"], "positive", "bell", labels)
        else:
            yield Case(e["name"], "negative", "no bell, detector must stay silent", labels)


def cases(files):
    """All cases in {repo path: text}."""
    out = {}
    for path, text in sorted(files.items()):
        if path == BELLS:
            out.update({("bell", c.name): c for c in bell_cases(json.loads(text))})
        else:
            name = pathlib.PurePosixPath(path).stem
            out[("spec", name)] = spec_case(name, json.loads(text))
    return out


def changed_cases(before, after):
    old = cases(before)
    return [dataclasses.replace(c, changed=k in old) for k, c in cases(after).items()
            if k not in old or old[k].labels != c.labels]


def git(*args):
    return subprocess.run(["git", "-C", str(ROOT), *args], check=True, capture_output=True, text=True).stdout


def files_at_base(ref):
    base = git("merge-base", ref, "HEAD").strip()
    names = git("ls-tree", "-r", "--name-only", base, "--", SPECS, BELLS).split("\n")
    return {n: git("show", f"{base}:{n}") for n in names if n.endswith(".json")}


def files_now():
    paths = [*(ROOT / SPECS).glob("*.json"), ROOT / BELLS]
    return {p.relative_to(ROOT).as_posix(): p.read_text() for p in paths if p.exists()}


class RestBucket:
    """Through the Cloudflare API, where FIXTURES_CF_ACCOUNT is set."""

    def __init__(self):
        self.account = os.environ["FIXTURES_CF_ACCOUNT"]

    def keys(self, prefix):
        return {o["key"] for o in r2api.listing(prefix)}

    def get(self, key, dest):
        r2api.get(key, str(dest))

    def put(self, src, key):
        r2api.put(str(src), key)


class S3Bucket:
    """Through the aws CLI, with an S3 key pair (CI and the operator's machine)."""

    def __init__(self):
        host = urllib.parse.urlparse(os.environ["FIXTURES_S3_ENDPOINT"]).hostname or ""
        self.account = host.split(".")[0]

    def aws(self, *args):
        cmd = ["aws", "s3api", *args, "--bucket", bucket_name(), "--endpoint-url", os.environ["FIXTURES_S3_ENDPOINT"],
               "--region", os.environ.get("AWS_DEFAULT_REGION", "auto"), "--output", "json"]
        return subprocess.run(cmd, check=True, capture_output=True, text=True).stdout

    def keys(self, prefix):
        page = json.loads(self.aws("list-objects-v2", "--prefix", prefix) or "{}")
        return {o["Key"] for o in page.get("Contents") or []}

    def get(self, key, dest):
        pathlib.Path(dest).parent.mkdir(parents=True, exist_ok=True)
        self.aws("get-object", "--key", key, str(dest))

    def put(self, src, key):
        self.aws("put-object", "--key", key, "--body", str(src), "--content-type", "image/png", "--if-none-match", "*")


def bucket_name():
    return os.environ.get("FIXTURES_S3_BUCKET") or "belllap-fixtures"


def open_bucket():
    if os.environ.get("FIXTURES_CF_ACCOUNT"):
        return RestBucket()
    if all(os.environ.get(v) for v in ("FIXTURES_S3_ENDPOINT", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY")):
        return S3Bucket()
    raise BucketError("no bucket credentials: set FIXTURES_CF_ACCOUNT, or FIXTURES_S3_ENDPOINT and AWS_*")


def dashboard(account):
    return f"https://dash.cloudflare.com/{account}/r2/default/buckets/{bucket_name()}"


def object_link(account, key):
    return f"{dashboard(account)}/objects/{urllib.parse.quote(key, safe='')}/details"


def folder_link(account, prefix):
    return f"{dashboard(account)}?prefix={urllib.parse.quote(prefix, safe='')}"


def comment(changed, missing, account):
    lines = [MARKER, "## Training examples", "",
             f"This pull request adds or relabels {len(changed)} training case(s). The links open the private fixture "
             "bucket and need a sign-in to its Cloudflare account.", "",
             "| Case | Example of | What it shows | Examples | All files |", "|---|---|---|---|---|"]
    for c in changed:
        sheet = "**missing**" if c in missing else f"[labelled examples]({object_link(account, c.sheet_key)})"
        if c.is_bell:
            sheet += f", [audio]({object_link(account, f'golden/{c.name}/{c.name}.wav')})"
        folders = f"[examples]({folder_link(account, f'review/{c.name}/')}), [clip]({folder_link(account, f'golden/{c.name}/')})"
        lines.append(f"| `{c.name}`{' (relabelled)' if c.changed else ''} | {c.kind} | {c.shows} | {sheet} | {folders} |")
    if missing:
        lines += ["", "Some examples are missing. Run `python3 scripts/fixtures/training_examples.py publish`, then rerun this check."]
    return "\n".join(lines)


def spread(items, n):
    """Up to n items, evenly spaced, first and last included."""
    items = list(items)
    if len(items) <= n:
        return items
    return [items[round(i * (len(items) - 1) / (n - 1))] for i in range(n)]


def pick_frames(labels, count):
    """[(frame, caption, box or None)] for the sheet of a video case."""
    if labels.get("flagFrames"):
        inside = lambda f: any(a <= f < b for a, b in labels["flagFrames"])  # noqa: E731
        without = [(f, "no flag", None) for f in spread([f for f in range(count) if not inside(f)], 2)]
        boxes = [(f, "flag", tuple(box)) for f, *box in labels.get("flagBoxes", []) if f < count]
        shown = boxes or [(f, "flag, no box labelled", None) for f in range(count) if inside(f)]
        return sorted(spread(shown, PER_CASE - len(without)) + without, key=lambda e: e[0])
    if labels.get("crossings"):
        return [(f, f"crossing, group {g}", None) for f, g in spread(labels["crossings"], PER_CASE) if f < count]
    return [(f, "no flag" if labels.get("distractors") else "unlabelled", None) for f in spread(range(count), PER_CASE)]


def draw_video_sheet(case, examples, frame_path, out):
    from PIL import Image, ImageDraw

    zoom = 240 if any(box for _, _, box in examples) else 0
    cells = []
    for f, caption, box in examples:
        img = Image.open(frame_path(f)).convert("RGB")
        scale = 720 / img.width
        cell = Image.new("RGB", (720 + zoom, round(img.height * scale) + 24), "black")
        small = img.resize((720, round(img.height * scale)))
        draw = ImageDraw.Draw(small)
        if box:
            x, y, w, h = box
            draw.rectangle([x * scale - 2, y * scale - 2, (x + w) * scale + 2, (y + h) * scale + 2], outline="red", width=2)
            side = max(w, h) * 1.3
            cx, cy = x + w / 2, y + h / 2
            crop = img.crop([round(v) for v in (cx - side / 2, cy - side / 2, cx + side / 2, cy + side / 2)])
            cell.paste(crop.resize((zoom, zoom)), (720, 24))
        if case.labels.get("finishLine"):
            draw.line([v * scale for v in case.labels["finishLine"]], fill="red", width=2)
        cell.paste(small, (0, 24))
        ImageDraw.Draw(cell).text((6, 6), f"{case.name}  frame {f}  {caption}", fill="white")
        cells.append(cell)
    w, h = cells[0].size
    sheet = Image.new("RGB", (w * 2, h * ((len(cells) + 1) // 2)), "black")
    for i, cell in enumerate(cells):
        sheet.paste(cell, (i % 2 * w, i // 2 * h))
    sheet.save(out)


def draw_bell_sheet(case, wav, onsets_s, out):
    """The clip's spectrogram, 0 to 8 kHz, with each labelled strike as a red tick below it."""
    import wave

    from PIL import Image, ImageDraw

    width, height = 1400, 400
    with wave.open(str(wav)) as w:
        seconds = w.getnframes() / w.getframerate()
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run(["ffmpeg", "-v", "error", "-i", str(wav), "-lavfi",
                        f"showspectrumpic=s={width}x{height}:legend=0:mode=combined", f"{tmp}/s.png"], check=True)
        spectrogram = Image.open(f"{tmp}/s.png").convert("RGB")
    sheet = Image.new("RGB", (width, height + 70), "black")
    sheet.paste(spectrogram, (0, 24))
    draw = ImageDraw.Draw(sheet)
    draw.text((6, 6), f"{case.name}  {seconds:.1f} s  {len(onsets_s)} strike(s), red ticks", fill="white")
    for t in onsets_s:
        x = t / seconds * width
        draw.line([x, height + 26, x, height + 44], fill="red", width=2)
    for s in range(int(seconds) + 1):
        draw.text((s / seconds * width + 2, height + 50), f"{s} s", fill="white")
    until = case.labels.get("speechBeforeBellS")
    if until:
        x = until / seconds * width
        draw.line([0, height + 46, x, height + 46], fill="cyan", width=3)
        draw.text((6, height + 30), "used as negatives (no bell)", fill="cyan")
    sheet.save(out)


def make_sheet(case, bucket, tmp):
    """Fetches only the frames or the audio the sheet needs; the clip must already be under golden/."""
    golden = f"golden/{case.name}/"
    keys = bucket.keys(golden) if case.is_bell else bucket.keys(golden + "frames/")
    out = tmp / "sheet.png"
    if case.is_bell:
        wav, labels, extra = f"{golden}{case.name}.wav", f"{golden}labels.json", case.labels.get("extra")
        if wav not in keys or (extra is None and labels not in keys):
            raise SystemExit(f"{case.name}: upload the clip to {golden} first (scripts/fixtures/r2api.py push)")
        bucket.get(wav, tmp / "bell.wav")
        if extra is None:
            bucket.get(labels, tmp / "labels.json")
            onsets = [ns / NS for ns in json.loads((tmp / "labels.json").read_text())["bellOnsetsNs"]]
        else:
            onsets = extra.get("onsetsS", [])
        draw_bell_sheet(case, tmp / "bell.wav", onsets, out)
        return out
    frames = sorted(k for k in keys if re.search(r"frame_\d+\.png$", k))
    if not frames:
        raise SystemExit(f"{case.name}: upload the clip to {golden} first (scripts/fixtures/r2api.py push)")
    examples = pick_frames(case.labels, len(frames))
    for f, _, _ in examples:
        bucket.get(frames[f], tmp / f"{f}.png")
    draw_video_sheet(case, examples, lambda f: tmp / f"{f}.png", out)
    return out


def publish(changed, bucket):
    for case in changed:
        if case.sheet_key in bucket.keys(case.sheet_key):
            print(f"kept {case.sheet_key}")
            continue
        with tempfile.TemporaryDirectory() as tmp:
            bucket.put(make_sheet(case, bucket, pathlib.Path(tmp)), case.sheet_key)
        print(f"published {case.sheet_key}")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("command", choices=("publish", "check", "comment"))
    ap.add_argument("--base", default="origin/main")
    args = ap.parse_args()
    try:
        changed = changed_cases(files_at_base(args.base), files_now())
        if not changed:
            if args.command != "comment":
                print("training examples: no training case added or relabelled")
            return 0
        bucket = open_bucket()
        if args.command == "publish":
            publish(changed, bucket)
        missing = [c for c in changed if c.sheet_key not in bucket.keys(c.sheet_key)]
    except (BucketError, urllib.error.URLError, subprocess.CalledProcessError) as e:
        print(f"training examples: INCONCLUSIVE: {e} {getattr(e, 'stderr', None) or ''}".rstrip(), file=sys.stderr)
        return 2
    if args.command == "comment":
        print(comment(changed, missing, bucket.account))
    elif not missing:
        print(f"training examples: all {len(changed)} sheet(s) are in the bucket")
    if missing:
        print("training examples: no example sheet for " + ", ".join(c.name for c in missing)
              + ". Run: python3 scripts/fixtures/training_examples.py publish", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
