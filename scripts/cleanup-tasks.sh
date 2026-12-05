#!/usr/bin/env bash
# Remove task directories nobody touched for MAX_AGE_MIN minutes (leftovers of crashed or killed tasks).
# Run by marketplace-cleanup.timer every 10 minutes. The agent deletes its own task directories when a task ends;
# this is the safety net. Active tasks keep writing, so their directories are never old.
set -euo pipefail

TASK_DIR="${TASK_DIR:-/var/lib/marketplace/tasks}"
MAX_AGE_MIN="${MAX_AGE_MIN:-120}"
LOG="${LOG:-/var/log/marketplace/maintenance.log}"

[[ -d "$TASK_DIR" ]] || { echo "no task directory $TASK_DIR" >&2; exit 0; }

removed=0
while IFS= read -r -d '' dir; do
    rm -rf -- "$dir"
    echo "$(date -Is) cleanup removed $dir" >> "$LOG"
    removed=$((removed + 1))
done < <(find "$TASK_DIR" -mindepth 1 -maxdepth 1 -type d -mmin +"$MAX_AGE_MIN" -print0)

echo "$(date -Is) cleanup done, removed=$removed, max_age_min=$MAX_AGE_MIN" >> "$LOG"
