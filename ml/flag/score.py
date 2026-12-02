"""Quick keyframe hit rate of detection dumps, for sanity only (the Kotlin harness scores the official numbers).

Usage: score.py FIXTURES_DIR DUMP_DIR CLIP [CLIP ...] [--thresholds 0.3,0.5]

hit: on a labelled keyframe, the best detection has score >= threshold and overlaps the label box at all (as
ReplayRunner.flagBoxes). recall = hits / keyframes; precision = hits / keyframes with a detection >= threshold;
false = share of frames outside every flag interval with any detection >= threshold.
"""

import argparse
import json
import os


def overlaps(d, k):
    return d["x"] < k["x"] + k["width"] and k["x"] < d["x"] + d["width"] and \
        d["y"] < k["y"] + k["height"] and k["y"] < d["y"] + d["height"]


def score(labels, frames, thr):
    keys = [k for k in labels["flagBoxes"] if k["frame"] < len(frames)]
    top = [frames[k["frame"]][0] if frames[k["frame"]] and frames[k["frame"]][0]["score"] >= thr else None for k in keys]
    hits = sum(1 for t, k in zip(top, keys) if t is not None and overlaps(t, k))
    reported = sum(1 for t in top if t is not None)
    fps = labels["fps"]
    spans = [(s["startNs"], s["endNs"]) for s in labels["flagIntervals"]]
    off = [i for i in range(len(frames)) if not any(a <= round(i * 1e9 / fps) < b for a, b in spans)]
    false = sum(1 for i in off if any(d["score"] >= thr for d in frames[i]))
    return {"keyframes": len(keys), "recall": hits / len(keys), "precision": hits / reported if reported else 0.0,
            "off_frames": len(off), "false_rate": false / len(off) if off else None}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("fixtures")
    ap.add_argument("dumps")
    ap.add_argument("clips", nargs="+")
    ap.add_argument("--thresholds", default="0.3,0.5")
    a = ap.parse_args()
    out = {}
    for clip in a.clips:
        labels = json.load(open(os.path.join(a.fixtures, clip, "labels.json")))
        frames = json.load(open(os.path.join(a.dumps, clip + ".json")))["frames"]
        for thr in (float(t) for t in a.thresholds.split(",")):
            r = score(labels, frames, thr)
            out["%s@%.2f" % (clip, thr)] = r
            off = "-" if r["false_rate"] is None else "%.3f of %d" % (r["false_rate"], r["off_frames"])
            print("%-18s thr %.2f  recall %.3f  precision %.3f  (%d keyframes)  false %s" % (
                clip, thr, r["recall"], r["precision"], r["keyframes"], off))
    with open(os.path.join(a.dumps, "score.json"), "w") as f:
        json.dump(out, f, indent=1)


if __name__ == "__main__":
    main()
