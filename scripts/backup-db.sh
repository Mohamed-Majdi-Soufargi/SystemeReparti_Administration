#!/usr/bin/env bash
# Dump the marketplace database from the Postgres container into a compressed file; keep the last KEEP dumps.
# Run it where Docker runs (Git Bash or WSL on Windows). Cron / Task Scheduler example: every night at 02:00.
#   scripts/backup-db.sh [backup-dir]
set -euo pipefail

export MSYS_NO_PATHCONV=1   # Git Bash must not rewrite /paths given to docker
PG_CONTAINER="${PG_CONTAINER:-pg1}"
PG_USER="${PG_USER:-marketplace}"
PG_DB="${PG_DB:-marketplace}"
KEEP="${KEEP:-14}"
DIR="${1:-backups}"

mkdir -p "$DIR"
out="$DIR/${PG_DB}-$(date +%Y%m%d-%H%M%S).sql.gz"

docker exec "$PG_CONTAINER" pg_dump -U "$PG_USER" "$PG_DB" | gzip > "$out"
[[ -s "$out" ]] || { echo "ERROR: empty backup $out" >&2; rm -f "$out"; exit 1; }
echo "backup written: $out ($(wc -c < "$out") bytes)"

# retention: delete everything but the newest $KEEP dumps
# shellcheck disable=SC2012
ls -1t "$DIR/${PG_DB}"-*.sql.gz | tail -n +"$((KEEP + 1))" | while read -r old; do
    rm -f -- "$old"
    echo "old backup removed: $old"
done

# restore (into an empty database):  gunzip -c <file> | docker exec -i pg1 psql -U marketplace marketplace
