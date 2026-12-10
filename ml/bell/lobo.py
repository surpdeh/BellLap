#!/usr/bin/env python3
"""Summarises leave-one-bell-out runs (F50c): one row per held-out bell, from each run's score.json.

Each run trains on the other bells and scores the held-out one (score.py's rule, unchanged). Writes DIR/lobo.md.

Usage: lobo.py DIR      (DIR holds <bell>/head/score.json for each bell)
"""
import json
import pathlib
import sys

WINDOW_HOURS = 15600 / 16000 / 3600


def main(root: pathlib.Path) -> None:
    rows = []
    for path in sorted(root.glob("*/head/score.json")):
        d = json.loads(path.read_text())
        bell = path.parent.parent.name
        r = d["rule"]
        fa = d["result"]["falseAlarms"]["fsd50k"]
        rows.append((bell, r, fa, d["failed"]))
    L = ["# Leave-one-bell-out", "",
         "Each bell is held out once and scored by the F50c rule as amended (recall at MEDIUM against base at an equal false-alarm rate, plus 0.3; false alarms within the 5 per hour budget). "
         "Spread is over 5 training seeds.", "",
         "| held-out bell | head 0 dB | base 0 dB | head 10 dB | base 10 dB | FSD50K per hour, head | rule |", "|---|---|---|---|---|---|---|"]
    for bell, r, fa, failed in rows:
        L.append(f"| {bell} | {r['0']['headRecall']:.3f} | {r['0']['baseRecall']:.3f} | {r['10']['headRecall']:.3f} | "
                 f"{r['10']['baseRecall']:.3f} | {fa['head'] / (fa['n'] * WINDOW_HOURS):.1f} ({fa['head']} of {fa['n']}) | {'pass' if not failed else 'FAIL: ' + '; '.join(failed)} |")
    n_pass = sum(1 for *_, f in rows if not f)
    L += ["", f"{n_pass} of {len(rows)} held-out bells pass."]
    (root / "lobo.md").write_text("\n".join(L) + "\n")
    print("\n".join(L))


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    main(pathlib.Path(sys.argv[1]))
