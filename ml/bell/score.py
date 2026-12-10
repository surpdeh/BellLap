#!/usr/bin/env python3
"""Scores bell_head.json against base YAMNet on the held-out `test` split and writes score.md and score.json (F50c).

Decision rule, fixed before the first run (docs/F50-bell-transfer-plan.md, PR 3), amended once on 2026-12-10 (see below).
Ship the head only if, on `test`:
  1. for the held-out bell clip, head recall at MEDIUM is at least base YAMNet's recall plus 0.3, at 0 dB and 10 dB;
  2. head false alarms per hour are no higher than base's (at base's 0.1 threshold) on the held-out AmbienceStream seed, the
     distractors and the test FSD50K clips (FSD50K is also listed by class);
  2b. head false alarms per hour at MEDIUM are at most 5, the budget for a false bell, on the same three groups;
  3. the spread over 5 training seeds (max minus min of the recall in 1) is smaller than the gap to base.
If a condition fails the pipeline still lands and this report names it.

Amendment, after the first runs. Rule 1 first set base at its 0.1 threshold, where base lets about 94 false alarms per hour
of FSD50K through, against about 2 for the head: unequal operating points. Base is now taken at the threshold that lets
through the same false alarms per hour on `val` as MEDIUM does (counted the same way), so both models are compared at an equal
false-alarm rate. Rule 1 as first written (base at 0.1, +0.3) is still printed, as information, and it is the easier-to-fail
reading. Rule 2b is new: it applies the 5-per-hour budget that was decided after the first runs. Rule 2 is unchanged.

Base YAMNet is the max over the 15 bell-family classes, the app's YamnetClassMap rule, stored as `base_score`.
A window counts as a hit at score >= threshold. False alarms per hour assume windows back to back (0.975 s).

Usage: score.py --examples X.parquet --head bell_head.json --out DIR [--catalog build/fsd50k/catalog.json]
"""
import argparse
import hashlib
import json
import pathlib
import sys

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import train  # noqa: E402

BASE_THRESHOLD = 0.1
MARGIN = 0.3
SNRS = (20, 10, 5, 0, -5)
RULE_SNRS = (0, 10)
SEEDS = (0, 1, 2, 3, 4)
GROUPS = {"ambience": ("ambience",), "distractors": ("whistle", "clap", "horn"), "fsd50k": ("fsd50k",), "speech": ("speech",)}
RULE_GROUPS = ("ambience", "distractors", "fsd50k")
BUDGET_PER_HOUR = 5.0


def recall(hits):
    return float(hits.mean()) if len(hits) else float("nan")


def per_hour(fp, n):
    return fp / (n * train.WINDOW_HOURS) if n else float("nan")


def metrics(pos_scores, neg_scores, threshold):
    tp, fp = int((pos_scores >= threshold).sum()), int((neg_scores >= threshold).sum())
    y = np.r_[np.ones(len(pos_scores)), np.zeros(len(neg_scores))]
    return {"recall": tp / len(pos_scores) if len(pos_scores) else float("nan"),
            "precision": tp / (tp + fp) if tp + fp else float("nan"), "tp": tp, "fp": fp,
            "ap": train.average_precision(y, np.r_[pos_scores, neg_scores])}


def pr_curve(pos, neg, points=200):
    """(recall, precision) over thresholds, for the plot."""
    ts = np.unique(np.concatenate([pos, neg]))[::-1]
    ts = ts[np.linspace(0, len(ts) - 1, min(points, len(ts))).astype(int)]
    out = []
    for t in ts:
        tp, fp = (pos >= t).sum(), (neg >= t).sum()
        out.append((float(tp / len(pos)), float(tp / (tp + fp)) if tp + fp else 1.0))
    return out


def evaluate(layers, medium, base_eq, test, holdout):
    """Head and base metrics for one head: per SNR on the held-out bell, and false alarms per hour by group."""
    head = train.logits(layers, test["embedding"]).astype(np.float64)  # thresholds are logits too
    base = test["base_score"].astype(np.float64)
    neg = test["label"] == 0
    res = {"holdout": {}, "seen_bell_unseen_background": {}, "falseAlarms": {}}
    for name, key in (("holdout", holdout), ("seen_bell_unseen_background", None)):
        if name == "holdout" and holdout is None:
            continue  # every bell was trained on: nothing is held out
        for snr in SNRS:
            sel = (test["label"] == 1) & (test["snr_db"] == snr)
            sel &= (test["bell"] == holdout) if key else (test["bell"] != (holdout or ""))
            if not sel.any():
                continue
            res[name][snr] = {"n": int(sel.sum()), "head": metrics(head[sel], head[neg], medium),
                              "base": metrics(base[sel], base[neg], base_eq),
                              "base01": metrics(base[sel], base[neg], BASE_THRESHOLD)}
    for group, kinds in GROUPS.items():
        sel = np.isin(test["kind"], kinds)
        res["falseAlarms"][group] = {"n": int(sel.sum()), "head": int((head[sel] >= medium).sum()),
                                     "base": int((base[sel] >= BASE_THRESHOLD).sum()),
                                     "baseEq": int((base[sel] >= base_eq).sum())}
    return res, head, base


def by_class(test, head, base, medium, catalog):
    labels = {c["id"]: c["labels"] for c in catalog}
    rows = {}
    for i in np.nonzero(test["kind"] == "fsd50k")[0]:
        for lab in labels.get(test["background"][i], ["?"]):
            r = rows.setdefault(lab, [0, 0, 0])
            r[0] += 1
            r[1] += int(head[i] >= medium)
            r[2] += int(base[i] >= BASE_THRESHOLD)
    return dict(sorted(rows.items(), key=lambda kv: (-kv[1][2], -kv[1][1], -kv[1][0])))


def plot(path, curves):
    from PIL import Image, ImageDraw
    size, pad = 360, 40
    img = Image.new("RGB", (size * len(curves), size + pad), "white")
    d = ImageDraw.Draw(img)
    for i, (title, series) in enumerate(curves.items()):
        ox = i * size
        d.text((ox + pad, 8), title, fill="black")
        d.rectangle([ox + pad, pad, ox + size - 10, size - 10], outline="grey")
        for (label, colour), pts in series.items():
            xy = [(ox + pad + r * (size - 10 - pad), size - 10 - p * (size - 10 - pad)) for r, p in pts]
            d.line(xy, fill=colour, width=2)
            d.text((ox + pad + 6, pad + 6 + (12 if colour == "red" else 0)), f"{label}", fill=colour)
        d.text((ox + size // 2, size - 8), "recall", fill="grey")
    img.save(path)


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--examples", required=True)
    ap.add_argument("--head", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--catalog", help="build/fsd50k/catalog.json, for the FSD50K class table")
    args = ap.parse_args(argv)
    data = train.load(args.examples)
    head_text = pathlib.Path(args.head).read_text()
    doc = json.loads(head_text)
    holdout = json.loads(pathlib.Path(args.examples).with_name("manifest.json").read_text())["config"]["holdoutBell"]
    test = train.part(data, "test")
    val = train.part(data, "val")
    base_eq = train.operating_points(val["base_score"][val["label"] == 0].astype(np.float64))["MEDIUM"]  # same val rate as MEDIUM
    medium = doc["operatingPointsLogit"]["MEDIUM"]
    res, head, base = evaluate(train.from_json(doc), medium, base_eq, test, holdout)
    classes = by_class(test, head, base, medium, json.loads(pathlib.Path(args.catalog).read_text())) if args.catalog else {}

    # Seeds: the shipped head is seed `doc.seed`; the others are retrained.
    seed_recall = {}
    for seed in SEEDS if holdout else ():
        if seed == doc["seed"]:
            r = res
        else:
            _, layers, points, _ = train.train(data, seed)
            r, _, _ = evaluate(layers, points["MEDIUM"], base_eq, test, holdout)  # points are logits
        seed_recall[seed] = {snr: r["holdout"][snr]["head"]["recall"] for snr in RULE_SNRS}

    failed, rule = [], {}
    for snr in RULE_SNRS if holdout else ():
        h, b = res["holdout"][snr]["head"]["recall"], res["holdout"][snr]["base"]["recall"]
        b01 = res["holdout"][snr]["base01"]["recall"]
        vals = [seed_recall[s][snr] for s in SEEDS]
        spread, gap = max(vals) - min(vals), (float(np.mean(vals)) - b)
        rule[snr] = {"headRecall": h, "baseRecall": b, "required": b + MARGIN, "spread": spread, "gapToBase": gap,
                     "baseRecallAt0.1": b01, "originalRuleRequired": b01 + MARGIN, "originalRule1Holds": bool(h >= b01 + MARGIN)}
        if not h >= b + MARGIN:
            failed.append(f"1: recall at {snr} dB is {h:.3f}, needs {b + MARGIN:.3f} (base at equal false-alarm rate {b:.3f} + {MARGIN})")
        if not spread < gap:
            failed.append(f"3: seed spread at {snr} dB is {spread:.3f}, not below the gap to base {gap:.3f}")
    for g in RULE_GROUPS:
        fa = res["falseAlarms"][g]
        if fa["head"] > fa["base"]:
            failed.append(f"2: {g} false alarms head {fa['head']} of {fa['n']} windows, base {fa['base']}")
        if per_hour(fa["head"], fa["n"]) > BUDGET_PER_HOUR:
            failed.append(f"2b: {g} false alarms {per_hour(fa['head'], fa['n']):.2f} per hour ({fa['head']} of {fa['n']} windows), budget {BUDGET_PER_HOUR:g}")
    verdict = "PASS: every condition holds" if not failed else "FAIL: " + "; ".join(failed)
    if holdout is None:
        verdict = ("NOT EVALUATED for conditions 1 and 3: every bell is in training, so none is unseen. Conditions 2 and 2b on `test` "
                   + ("hold." if not failed else "FAIL: " + "; ".join(failed)))

    out = pathlib.Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    neg = test["label"] == 0
    curves = {}
    for snr in RULE_SNRS if holdout else ():
        sel = (test["label"] == 1) & (test["snr_db"] == snr) & (test["bell"] == holdout)
        curves[f"{holdout} {snr} dB"] = {("head", "red"): pr_curve(head[sel], head[neg]), ("base", "blue"): pr_curve(base[sel], base[neg])}
    if curves:
        plot(out / "pr.png", curves)
    (out / "score.json").write_text(json.dumps({"verdict": verdict, "failed": failed, "rule": {str(k): v for k, v in rule.items()},
                                                "baseEqualRateThreshold": base_eq, "result": res, "fsd50kByClass": classes, "seedRecall": {str(s): {str(k): v for k, v in d.items()} for s, d in seed_recall.items()}},
                                               indent=1, sort_keys=True, default=float) + "\n")
    (out / "score.md").write_text(report(doc, head_text, holdout, res, rule, classes, seed_recall, verdict, test, base_eq))
    print(verdict)


def pct(v):
    return "n/a" if v != v else f"{v:.3f}"


def report(doc, head_text, holdout, res, rule, classes, seed_recall, verdict, test, base_eq):
    sha = hashlib.sha256(head_text.encode()).hexdigest()
    n_neg = int((test["label"] == 0).sum())
    L = [f"# Bell head score report", "",
         f"- head: `bell_head.json` sha256 `{sha}` (`{doc['kind']}`, seed {doc['seed']}), YAMNet model sha `{doc['yamnetSha256'][:16]}…`",
         f"- dataset manifest sha256 `{doc['datasetManifestSha256']}`",
         f"- operating points (logit): LOW {doc['operatingPointsLogit']['LOW']:.3f}, MEDIUM {doc['operatingPointsLogit']['MEDIUM']:.3f}, "
         f"HIGH {doc['operatingPointsLogit']['HIGH']:.3f}",
         f"- head scored at MEDIUM. Base YAMNet is scored at {base_eq:.4f}, the threshold with the same `val` false-alarm rate as MEDIUM "
         f"(equal rate), and, as information, at its shipped {BASE_THRESHOLD}; {n_neg} negative `test` windows ({n_neg * train.WINDOW_HOURS:.2f} h back to back)",
         (f"- held-out bell clip: `{holdout}`, mixed only over `test` backgrounds" if holdout else
          "- no held-out bell: this head trains on every bell. Its bell generalisation is the leave-one-bell-out evidence, not this report; "
          "`test` still holds unseen backgrounds and unseen uploaders"), "",
         f"## Verdict", "", f"**{verdict}**", "",
         "Rule (amended 2026-12-10, see `score.py`): (1) head recall at MEDIUM ≥ base recall at an equal false-alarm rate + 0.3 at 0 and "
         f"10 dB; (2) head false alarms per hour ≤ base at 0.1 on ambience, distractors and FSD50K; (2b) head false alarms per hour ≤ "
         f"{BUDGET_PER_HOUR:g} (the budget for a false bell) on the same groups; (3) 5-seed spread < gap to base. "
         "The operator reads this file before the sha is pinned.", "",
         ] + ([f"## Rule 1 and 3: `{holdout}` recall, by SNR", "",
         "| SNR | head recall | base recall (equal rate) | needed | base recall at 0.1 | original rule 1 (info) | gap to base (5-seed mean) | spread over 5 seeds |",
         "|---|---|---|---|---|---|---|---|"] if holdout else [])
    for snr, r in rule.items():
        L.append(f"| {snr} dB | {pct(r['headRecall'])} | {pct(r['baseRecall'])} | {pct(r['required'])} | {pct(r['baseRecallAt0.1'])} | "
                 f"{'holds' if r['originalRule1Holds'] else 'fails'} (needs {pct(r['originalRuleRequired'])}) | {pct(r['gapToBase'])} | {pct(r['spread'])} |")
    if seed_recall:
      L += ["", "Seeds: " + ", ".join(f"{s}: " + " / ".join(f"{pct(v)} @{k} dB" for k, v in d.items()) for s, d in seed_recall.items()), ""]
    for name, title in (("holdout", f"`{holdout}` (held out)"), ("seen_bell_unseen_background", "bells seen in training, over unseen backgrounds")):
        if not res[name]:
            continue
        L += [f"## Precision and recall per SNR: {title}", "",
              "| SNR | n | head recall | head precision | head AP | base recall (equal rate) | base precision | base AP |", "|---|---|---|---|---|---|---|---|"]
        for snr, r in res[name].items():
            L.append(f"| {snr} dB | {r['n']} | {pct(r['head']['recall'])} | {pct(r['head']['precision'])} | "
                     f"{pct(r['head']['ap'])} | {pct(r['base']['recall'])} | {pct(r['base']['precision'])} | {pct(r['base']['ap'])} |")
        L.append("")
    L += ["Precision counts every negative `test` window as a possible false positive, so it depends on the mix of negatives. "
          "AP is average precision over all thresholds: it compares the two rankings and does not depend on an operating point. "
          "It is information and does not enter the rule.", "",
          "![precision and recall](pr.png)", "", "## Rule 2: false alarms per hour on `test`", "",
          "| group | windows | head hits | head per hour | base hits at 0.1 | base per hour at 0.1 | base hits (equal rate) |", "|---|---|---|---|---|---|---|"]
    for g, fa in res["falseAlarms"].items():
        L.append(f"| {g}{'' if g in RULE_GROUPS else ' (not in rule)'} | {fa['n']} | {fa['head']} | {per_hour(fa['head'], fa['n']):.2f} | "
                 f"{fa['base']} | {per_hour(fa['base'], fa['n']):.2f} | {fa['baseEq']} |")
    if classes:
        L += ["", "### FSD50K by class (a clip counts under each of its labels; classes with a hit, then the five largest)", "",
              "| class | windows | head hits | base hits |", "|---|---|---|---|"]
        shown = [kv for kv in classes.items() if kv[1][1] or kv[1][2]]
        shown += sorted((kv for kv in classes.items() if not (kv[1][1] or kv[1][2])), key=lambda kv: -kv[1][0])[:5]
        for lab, (n, h, b) in shown:
            L.append(f"| {lab} | {n} | {h} | {b} |")
    return "\n".join(L) + "\n"


if __name__ == "__main__":
    main(sys.argv[1:])
