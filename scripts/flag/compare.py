#!/usr/bin/env python3
"""Markdown table of harness flag metrics for several models on the same clips, for the PR. Reads real-metrics.json
files written by `./gradlew :testing:harness:replayReal -Pflag.ml=DIR` (copy each to its own name after the run).

Usage: compare.py --clips CLIP[,CLIP...] LABEL=FILE[,FILE...] [LABEL=FILE...]
Several files under one label are seeds of one setting: each cell shows mean (min-max). Metrics are the model's
(flag_ml.*): iou and box_recall on a clip with flag boxes, false_visible_ms on a flag-negative clip. The F16 texture
detector (flag.*) is shown under the label "F16" from the first file.
Compare on the held-out fold of the new day only; a model has seen the other clips (see the retrain-flag skill).
"""
import json
import sys

METRICS = ("iou", "box_recall", "false_visible_ms")


def cell(vals):
    if not vals:
        return "n/a"
    m = sum(vals) / len(vals)
    f = "%.0f" if max(vals) > 20 else "%.2f"
    return (f % m) + ("" if len(vals) == 1 else " (%s-%s)" % (f % min(vals), f % max(vals)))


def main(argv):
    if len(argv) < 3 or argv[0] != "--clips":
        sys.exit(__doc__)
    clips = argv[1].split(",")
    runs = {}
    for a in argv[2:]:
        label, files = a.split("=", 1)
        runs[label] = [json.load(open(f))["metrics"] for f in files.split(",")]
    first = next(iter(runs.values()))[0]
    first_all = [first]
    cols = [("F16", "flag", [first])] + [(label, "flag_ml", ms) for label, ms in runs.items()]
    print("| clip | metric | " + " | ".join(c[0] for c in cols) + " |")
    print("|---|---|" + "---|" * len(cols))
    for clip in clips:
        negative = any("%s.flag.false_visible_ms" % clip in m for m in first_all)
        for metric in METRICS:
            if negative != (metric == "false_visible_ms"):
                continue
            row = [[m[k] for m in ms for k in ["%s.%s.%s" % (clip, ns, metric)] if k in m] for _, ns, ms in cols]
            if any(row):
                print("| %s | %s | %s |" % (clip, metric, " | ".join(cell(v) for v in row)))


main(sys.argv[1:])
