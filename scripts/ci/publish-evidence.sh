#!/usr/bin/env bash
# Publishes PR verification evidence (PNG/GIF and device-capabilities JSON) to the ci-evidence branch and upserts a single PR comment.
# Required env: GH_TOKEN PR SHA BUILD_RESULT E2E_RESULT RUN_URL GITHUB_REPOSITORY
set -euo pipefail
MARKER="<!-- belllap-evidence -->"
DEST="pr-${PR}/${SHA:0:8}"
WORK=$(mktemp -d)

git config --global user.name "belllap-ci"
git config --global user.email "ci@users.noreply.github.com"
REMOTE="https://x-access-token:${GH_TOKEN}@github.com/${GITHUB_REPOSITORY}.git"
if git ls-remote --exit-code --heads "$REMOTE" ci-evidence >/dev/null 2>&1; then
  git clone --depth 1 --branch ci-evidence "$REMOTE" "$WORK/ev"
else
  git init -q "$WORK/ev" && git -C "$WORK/ev" checkout -q --orphan ci-evidence
  git -C "$WORK/ev" remote add origin "$REMOTE"
fi
mkdir -p "$WORK/ev/$DEST"
find artifacts -type f \( -name '*.png' -o -name '*.gif' \) -size -8M | head -40 | while read -r f; do
  cp "$f" "$WORK/ev/$DEST/$(echo "${f#artifacts/}" | tr '/' '_')"
done
# Small probe JSON (F25) is published too, because the workflow artifact zip is not reachable from every client.
# test-timings.json (emulator-e2e) is kept here too, so per-test durations can be compared across runs later.
find artifacts -type f \( -name 'device-capabilities*.json' -o -name 'test-timings.json' \) -size -1000k | head -10 | while read -r f; do
  cp "$f" "$WORK/ev/$DEST/$(echo "${f#artifacts/}" | tr '/' '_')"
done
IMAGES=$(cd "$WORK/ev/$DEST" && ls 2>/dev/null | grep -E '\.(png|gif)$' || true)
JSONS=$(cd "$WORK/ev/$DEST" && ls 2>/dev/null | grep -E '\.json$' || true)
if [ -n "$IMAGES$JSONS" ]; then
  git -C "$WORK/ev" add -A && git -C "$WORK/ev" commit -qm "evidence for PR #${PR} @ ${SHA:0:8}"
  # Runs for other PRs push to the same branch, so a rejected push is retried on top of their commits.
  # Each PR writes only its own directory, so the rebase cannot conflict.
  pushed=false
  for attempt in 1 2 3 4 5; do
    if git -C "$WORK/ev" push -q origin ci-evidence; then pushed=true; break; fi
    echo "evidence push rejected (attempt $attempt), rebasing"
    sleep $((attempt * 2))
    git -C "$WORK/ev" fetch -q origin ci-evidence && git -C "$WORK/ev" rebase -q FETCH_HEAD
  done
  $pushed || { echo "could not push evidence after 5 attempts" >&2; exit 1; }
fi

RAW="https://github.com/${GITHUB_REPOSITORY}/blob/ci-evidence/${DEST}"
{
  echo "$MARKER"
  echo "## Verification evidence (${SHA:0:8})"
  echo
  echo "| Tier | Result |"
  echo "|---|---|"
  echo "| 1 build / unit / lint / screenshots | ${BUILD_RESULT} |"
  echo "| 2 emulator e2e | ${E2E_RESULT} |"
  echo
  METRICS=$(find artifacts -name metrics.json | head -1)
  if [ -n "$METRICS" ]; then echo "### Detector metrics"; echo '```json'; head -c 6000 "$METRICS"; echo; echo '```'; fi
  YAMNET=$(find artifacts -name metrics-yamnet.json | head -1)
  HEAD=$(find artifacts -name metrics-head.json | head -1)
  if [ -n "$YAMNET" ] && [ -n "$HEAD" ]; then
    # F50e: base YAMNet and the trained bell head on the same synthetic windows (replay-yamnet.sh --head).
    echo "### Bell stage 1: base YAMNet and the bell head"
    echo
    python3 - "$YAMNET" "$HEAD" <<'PY'
import collections, json, pathlib, sys
base, head = (json.load(open(p)) for p in sys.argv[1:3])
def reasons(metrics_path):  # bell-trace-<pass>.csv sits next to metrics-<pass>.json
    trace = pathlib.Path(metrics_path.replace("metrics-", "bell-trace-").replace(".json", ".csv"))
    if not trace.exists():
        return "n/a"
    rows = [r.split(",") for r in trace.read_text().splitlines()[1:]]
    n = collections.Counter(r[3].split()[0].removeprefix("reason=") for r in rows if r[1] == "detected")
    return ", ".join(f"{k} {v}" for k, v in sorted(n.items())) or "none"
keys = ["all.bell.recall", "all.bell.max_latency_ms", "ambience.bell.false_alarms_per_hour",
        "ambience.bell.candidates_per_hour"]
keys += sorted(k for k in base["metrics"] if k.endswith(".bell.recall") and k not in keys)
cell = lambda doc, k: "%.3f" % doc["metrics"][k] if k in doc["metrics"] else "n/a"
print("| metric | base YAMNet | head |")
print("|---|---:|---:|")
for k in keys:
    print(f"| `{k}` | {cell(base, k)} | {cell(head, k)} |")
print(f"| detections by reason | {reasons(sys.argv[1])} | {reasons(sys.argv[2])} |")
print(f"| threshold violations | {len(base['violations'])} | {len(head['violations'])} |")
print()
print(f"Base: {base['bellStage1']}. Head: {head['bellStage1']}.")
PY
    echo
  fi
  if [ -n "$YAMNET" ]; then
    echo "<details><summary>Bell metrics with YAMNet stage 1 (scripts/bell/replay-yamnet.sh)</summary>"
    echo; echo '```json'; grep -E '"(source|bellStage1|violations)"|bell\.' "$YAMNET" | head -c 6000; echo; echo '```'; echo "</details>"
  fi
  TIMINGS=$(find artifacts -name test-timings.md | head -1)
  if [ -n "$TIMINGS" ]; then
    echo "<details><summary>Instrumented test timings</summary>"; echo; head -c 8000 "$TIMINGS"; echo; echo "</details>"
  fi
  for j in $JSONS; do
    case "$j" in *test-timings.json) continue ;; esac # shown above as a table; the JSON is linked from ci-evidence
    echo "<details><summary>${j} ([raw](${RAW}/${j}?raw=true))</summary>"
    echo; echo '```json'; head -c 12000 "$WORK/ev/$DEST/$j"; echo; echo '```'; echo "</details>"
  done
  if [ -n "$IMAGES" ]; then
    echo "### Screens"
    for i in $IMAGES; do echo "<details><summary>${i}</summary><img src=\"${RAW}/${i}?raw=true\" width=\"360\"></details>"; done
  fi
  echo
  echo "Full reports, APK and screen recording (MP4): [workflow run artifacts](${RUN_URL})"
} > "$WORK/body.md"

EXISTING=$(gh api "repos/${GITHUB_REPOSITORY}/issues/${PR}/comments" --paginate --jq ".[] | select(.body | startswith(\"${MARKER}\")) | .id" | head -1)
if [ -n "$EXISTING" ]; then
  gh api -X PATCH "repos/${GITHUB_REPOSITORY}/issues/comments/${EXISTING}" -F body=@"$WORK/body.md" >/dev/null
else
  gh api "repos/${GITHUB_REPOSITORY}/issues/${PR}/comments" -F body=@"$WORK/body.md" >/dev/null
fi
