"""The flag detector's clip list and folds, derived from testing/fixtures/real-specs/*.json.

A clip is a flag clip when its spec has flagFrames (must fire) or a furled_flag distractor (must not fire).
A spec's optional "day" (e.g. "2026-12-09") groups the clips of one race day into one fold, so the held-out test is
a new day and not a sibling clip. A clip without a day is its own fold.

Usage: clips.py list    one clip name per line
       clips.py folds   one fold per line, clips comma-separated
"""
import json
import pathlib
import sys

SPECS = pathlib.Path(__file__).resolve().parents[2] / "testing/fixtures/real-specs"


def flag_specs():
    out = {}
    for p in sorted(SPECS.glob("*.json")):
        spec = json.loads(p.read_text())
        if spec.get("flagFrames") or any(k == "furled_flag" for k, _ in spec.get("distractors", [])):
            out[p.stem] = spec
    return out


def flag_clips():
    return tuple(flag_specs())


def folds():
    groups = {}
    for name, spec in flag_specs().items():
        groups.setdefault(spec.get("day") or name, []).append(name)
    return [tuple(g) for g in groups.values()]


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else ""
    if cmd == "list":
        print("\n".join(flag_clips()))
    elif cmd == "folds":
        print("\n".join(",".join(f) for f in folds()))
    else:
        sys.exit(__doc__)
