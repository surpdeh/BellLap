#!/usr/bin/env bash
# Upserts the PR comment that links to examples of the training cases the PR adds (scripts/fixtures/training_examples.py).
# Exits with the script's code, so a missing sheet (1) or an unreadable bucket (2) fails the job.
# Required env: GH_TOKEN PR BASE GITHUB_REPOSITORY, and the bucket variables training_examples.py reads.
set -uo pipefail
MARKER="<!-- belllap-training-examples -->"
body=$(mktemp)
python3 scripts/fixtures/training_examples.py comment --base "$BASE" > "$body"; rc=$?

existing=$(gh api "repos/${GITHUB_REPOSITORY}/issues/${PR}/comments" --paginate \
  --jq ".[] | select(.body | startswith(\"${MARKER}\")) | .id") || exit 2
existing=$(head -n 1 <<< "$existing")
if [ ! -s "$body" ]; then
  [ "$rc" -eq 0 ] || exit "$rc"
  [ -n "$existing" ] || { echo "no training case added or relabelled"; exit 0; }
  printf '%s\n' "$MARKER" "## Training examples" "" "This pull request no longer adds or relabels training cases." > "$body"
fi
if [ -n "$existing" ]; then
  gh api -X PATCH "repos/${GITHUB_REPOSITORY}/issues/comments/${existing}" -F body=@"$body" >/dev/null || exit 2
else
  gh api "repos/${GITHUB_REPOSITORY}/issues/${PR}/comments" -F body=@"$body" >/dev/null || exit 2
fi
exit "$rc"
