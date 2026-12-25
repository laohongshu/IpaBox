#!/usr/bin/env bash
# Daily sync of upstream (wkbin/IpaBox) into this fork's main, keeping local
# commits. A merge (not a rebase/reset) preserves both histories and the
# commits already pushed, so Releases/tags pointing at them stay valid.
#
# Usage (from the repo root, on branch main):
#   bash scripts/sync-upstream.sh          # fetch + merge, push on success
#   SYNC_NO_PUSH=1 bash scripts/sync-upstream.sh   # merge only, review first
#
# On a conflict the merge is aborted and the working tree is left clean, so
# nothing half-synced is pushed; resolve by hand and re-run.
set -euo pipefail
cd "$(dirname "$0")/.."

[ "$(git rev-parse --abbrev-ref HEAD)" = "main" ] || { echo "Run on branch main." >&2; exit 1; }
[ -z "$(git status --porcelain)" ] || { echo "Working tree is not clean; commit or stash first." >&2; exit 1; }

git fetch upstream --prune
if git merge-base --is-ancestor upstream/main main; then
  echo "Already up to date with upstream/main (nothing new to sync)."
  exit 0
fi

if ! git merge --no-edit upstream/main; then
  echo "Merge conflict with upstream/main. Aborting; resolve manually, then re-run." >&2
  git merge --abort
  exit 1
fi

echo "Merged upstream/main: $(git log --oneline -1)"
if [ "${SYNC_NO_PUSH:-0}" != "1" ]; then
  git push origin main
fi
