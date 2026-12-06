#!/usr/bin/env bash
# One-shot helper (compose service pg-setup): creates the replication role on whichever node is the primary.
# Idempotent, so it is safe to run at every "docker compose up".
set -uo pipefail

ADMIN_USER="${POSTGRES_USER:-marketplace}"
export PGPASSWORD="${POSTGRES_PASSWORD:-marketplace}"
REPL_USER="${REPLICATION_USER:-replicator}"
REPL_PASSWORD="${REPLICATION_PASSWORD:-replicator}"

primary=""
for _ in $(seq 1 60); do
    for host in pg1 pg2; do
        if [[ "$(psql -h "$host" -U "$ADMIN_USER" -d postgres -Atq -c 'select not pg_is_in_recovery()' 2>/dev/null)" == "t" ]]; then
            primary="$host"
            break 2
        fi
    done
    sleep 2
done
[[ -n "$primary" ]] || { echo "[pg-setup] no primary found after 120 s" >&2; exit 1; }

psql -h "$primary" -U "$ADMIN_USER" -d postgres -v ON_ERROR_STOP=1 -q <<SQL
DO \$\$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '$REPL_USER') THEN
        CREATE ROLE $REPL_USER WITH REPLICATION LOGIN PASSWORD '$REPL_PASSWORD';
    END IF;
END
\$\$;
SQL
echo "[pg-setup] replication role '$REPL_USER' ready on $primary"
