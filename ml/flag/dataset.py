"""Build the flag detector's training pool as Pascal VOC (JPEG images + XML) with a manifest.

Three kinds of sample, each tagged with the clip it came from so a fold can leave a whole clip out:
  real   the labelled keyframes of each flag clip, one box each (written REAL_REPEATS times to weight them up);
  neg    frames outside every flagIntervals span (no flag in view, or furled: the whole of a *_noflag clip), no boxes;
  synth  synthetic flags and distractors (synth.py) on a background from one clip: a keyframe with its real flag
         painted out, or a negative frame.

Usage: dataset.py FIXTURES_DIR OUT_DIR [--synth N] [--seed S]
Writes OUT_DIR/images/**.jpg, OUT_DIR/Annotations/*.xml and OUT_DIR/manifest.json.
"""

import argparse
import json
import multiprocessing
import os
from xml.sax.saxutils import escape

import cv2
import numpy as np

import synth

FLAG_CLIPS = ("staged_flag", "bgrade_side_flag", "agrade_side_flag", "nc_agrade_flag", "ecc_agrade_finish_flag",
              "ecc_bgrade_finish_flag", "ecc_agrade_bell_noflag", "ecc_bgrade_bell_noflag")
REAL_REPEATS = 4
LABEL = "flag"


def load_clip(fixtures, name):
    labels = json.load(open(os.path.join(fixtures, name, "labels.json")))
    frames_dir = os.path.join(fixtures, name, labels.get("framesDir") or "frames")
    n = len([f for f in os.listdir(frames_dir) if f.startswith("frame_") and f.endswith(".png")])
    return labels, frames_dir, n


def frame_path(frames_dir, i):
    return os.path.join(frames_dir, "frame_%05d.png" % i)


def negative_frames(labels, n):
    """Frames whose PTS lies outside every flag interval."""
    fps = labels["fps"]
    spans = [(s["startNs"], s["endNs"]) for s in labels["flagIntervals"]]
    return [i for i in range(n) if not any(a <= round(i * 1e9 / fps) < b for a, b in spans)]


def box_px(box, w, h):
    return [box["x"] * w, box["y"] * h, (box["x"] + box["width"]) * w, (box["y"] + box["height"]) * h]


def paint_out(img, box, grow=0.3, pad=4):
    """Inpaint the flag's box, grown on every side, so the frame can be a flag-free background."""
    h, w = img.shape
    bw, bh = box[2] - box[0], box[3] - box[1]
    x0, y0 = int(max(0, box[0] - grow * bw / 2 - pad)), int(max(0, box[1] - grow * bh / 2 - pad))
    x1, y1 = int(min(w, box[2] + grow * bw / 2 + pad)), int(min(h, box[3] + grow * bh / 2 + pad))
    mask = np.zeros_like(img)
    mask[y0:y1, x0:x1] = 255
    return cv2.inpaint(img, mask, 7, cv2.INPAINT_TELEA)


def write_voc(path, filename, w, h, boxes):
    objs = "".join(
        "<object><name>%s</name><pose>Unspecified</pose><truncated>0</truncated><difficult>0</difficult>"
        "<bndbox><xmin>%d</xmin><ymin>%d</ymin><xmax>%d</xmax><ymax>%d</ymax></bndbox></object>"
        % (LABEL, *(round(c) for c in b)) for b in boxes)
    with open(path, "w") as f:
        f.write("<annotation><filename>%s</filename><size><width>%d</width><height>%d</height><depth>3</depth></size>"
                "%s</annotation>\n" % (escape(filename), w, h, objs))


def clip_box(b, w, h):
    return [max(0.0, b[0]), max(0.0, b[1]), min(float(w), b[2]), min(float(h), b[3])]


def backgrounds(fixtures):
    """Flag-free frames per clip: (clip, image, hint box or None)."""
    out = []
    for name in FLAG_CLIPS:
        labels, frames_dir, n = load_clip(fixtures, name)
        for k in labels["flagBoxes"]:
            img = cv2.imread(frame_path(frames_dir, k["frame"]), cv2.IMREAD_GRAYSCALE)
            b = box_px(k, img.shape[1], img.shape[0])
            out.append((name, paint_out(img, b), b))
        for i in negative_frames(labels, n):
            out.append((name, cv2.imread(frame_path(frames_dir, i), cv2.IMREAD_GRAYSCALE), None))
    return out


_BG = None


def _init_worker(bg):
    global _BG
    _BG = bg


def _synth_one(args):
    """One synthetic sample; its randomness depends only on (seed, index)."""
    seed, index, out_dir = args
    rng = np.random.default_rng([seed, index])
    clips = sorted({c for c, _, _ in _BG})
    clip = clips[int(rng.integers(len(clips)))]
    pool = [b for b in _BG if b[0] == clip]
    _, bg, hint = pool[int(rng.integers(len(pool)))]
    h, w = bg.shape
    zoom = rng.uniform(1.0, 1.6)
    cw, ch = w / zoom, h / zoom
    cx0, cy0 = rng.uniform(0, w - cw), rng.uniform(0, h - ch)
    m = np.float32([[zoom, 0, -cx0 * zoom], [0, zoom, -cy0 * zoom]])
    flip = rng.random() < 0.5
    if flip:
        m = np.float32([[-1, 0, w - 1], [0, 1, 0]]) @ np.vstack([m, [0, 0, 1]])
    bg = cv2.warpAffine(bg, m, (w, h), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REFLECT)
    if hint is not None:
        xs = sorted(m[0, 0] * x + m[0, 2] for x in (hint[0], hint[2]))
        ys = sorted(m[1, 1] * y + m[1, 2] for y in (hint[1], hint[3]))
        hint = [xs[0], ys[0], xs[1], ys[1]]
    img, boxes = synth.compose(rng, bg, hint)
    name = "synth_%06d" % index
    rel = "synth/%s.jpg" % name
    cv2.imwrite(os.path.join(out_dir, "images", rel), img, [cv2.IMWRITE_JPEG_QUALITY, int(rng.integers(40, 95))])
    boxes = [clip_box(b, w, h) for b in boxes]
    write_voc(os.path.join(out_dir, "Annotations", name + ".xml"), rel, w, h, boxes)
    return {"id": name, "kind": "synth", "clip": clip, "boxes": len(boxes)}


def build(fixtures, out_dir, n_synth, seed):
    for d in ("images/real", "images/neg", "images/synth", "Annotations"):
        os.makedirs(os.path.join(out_dir, d), exist_ok=True)
    manifest = []
    for name in FLAG_CLIPS:
        labels, frames_dir, n = load_clip(fixtures, name)
        for k in labels["flagBoxes"]:
            img = cv2.imread(frame_path(frames_dir, k["frame"]), cv2.IMREAD_GRAYSCALE)
            h, w = img.shape
            rel = "real/%s_%05d.jpg" % (name, k["frame"])
            cv2.imwrite(os.path.join(out_dir, "images", rel), img, [cv2.IMWRITE_JPEG_QUALITY, 95])
            for r in range(REAL_REPEATS):
                ident = "real_%s_%05d_r%d" % (name, k["frame"], r)
                write_voc(os.path.join(out_dir, "Annotations", ident + ".xml"), rel, w, h,
                          [clip_box(box_px(k, w, h), w, h)])
                manifest.append({"id": ident, "kind": "real", "clip": name, "boxes": 1})
        for i in negative_frames(labels, n):
            img = cv2.imread(frame_path(frames_dir, i), cv2.IMREAD_GRAYSCALE)
            rel = "neg/%s_%05d.jpg" % (name, i)
            cv2.imwrite(os.path.join(out_dir, "images", rel), img, [cv2.IMWRITE_JPEG_QUALITY, 95])
            ident = "neg_%s_%05d" % (name, i)
            write_voc(os.path.join(out_dir, "Annotations", ident + ".xml"), rel, img.shape[1], img.shape[0], [])
            manifest.append({"id": ident, "kind": "neg", "clip": name, "boxes": 0})
    bg = backgrounds(fixtures)
    with multiprocessing.Pool(os.cpu_count(), initializer=_init_worker, initargs=(bg,)) as pool:
        manifest += pool.map(_synth_one, [(seed, i, out_dir) for i in range(n_synth)], chunksize=16)
    with open(os.path.join(out_dir, "manifest.json"), "w") as f:
        json.dump({"seed": seed, "synth": n_synth, "samples": manifest}, f, indent=0)
    return manifest


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("fixtures")
    ap.add_argument("out")
    ap.add_argument("--synth", type=int, default=3000)
    ap.add_argument("--seed", type=int, default=35)
    a = ap.parse_args()
    m = build(a.fixtures, a.out, a.synth, a.seed)
    kinds = {}
    for s in m:
        kinds.setdefault((s["kind"], s["clip"]), 0)
        kinds[(s["kind"], s["clip"])] += 1
    for (kind, clip), n in sorted(kinds.items()):
        print("%-5s %-18s %5d" % (kind, clip, n))


if __name__ == "__main__":
    main()
