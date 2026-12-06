#!/usr/bin/env bash
# Entrypoint of both PostgreSQL nodes (pg1, pg2): same script, same image. The DATA DIRECTORY decides the role:
#
#   empty data dir      -> pg1 on a brand-new stack initializes itself as the primary.
#                          Any other empty node waits for the peer to be a primary and clones it (pg_basebackup).
#   has standby.signal  -> starts as a standby of the peer.
#   was a primary       -> if the peer is a primary too, the node with the OLDER timeline is stale and refuses to
#                          start (two primaries would split the data). The newer one carries on as primary.
#
# Failover is a promotion of the standby (scripts/pg-failover.ps1). The old primary is never taken back by itself:
# it refuses to start until scripts/pg-rebuild-replica.ps1 wipes it and clones the new primary. Replication is
# asynchronous: the last commits before a crash can be lost; the coordinator reconciles with the workers' reports.
#
# Environment overrides exist only so the logic can be tested outside Docker (RUN_AS, PG_BIN, START_CMD, ...).
set -uo pipefail

NODE="${NODE_NAME:?NODE_NAME is required (pg1 or pg2)}"
PEER_HOST="${PEER_HOST:?PEER_HOST is required}"
PEER_PORT="${PEER_PORT:-5432}"
PGDATA="${PGDATA:-/var/lib/postgresql/data}"
ADMIN_USER="${POSTGRES_USER:-marketplace}"
ADMIN_PASSWORD="${POSTGRES_PASSWORD:-marketplace}"
REPL_USER="${REPLICATION_USER:-replicator}"
REPL_PASSWORD="${REPLICATION_PASSWORD:-replicator}"
INITIAL_PRIMARY="${INITIAL_PRIMARY:-false}"
RUN_AS="${RUN_AS-gosu postgres}"
PG_BIN="${PG_BIN:-}"
START_CMD="${START_CMD:-docker-entrypoint.sh postgres}"
HBA_FILE="${HBA_FILE:-/etc/postgresql/pg_hba.conf}"
EXTRA_FLAGS="${EXTRA_FLAGS:-}"
REFUSE_CMD="${REFUSE_CMD:-sleep infinity}"
SLOT="slot_$(echo "$NODE" | tr 'A-Z' 'a-z')"   # replication slot names allow lower case only

log() { echo "[ha-entrypoint $NODE] $*"; }

runas() {
    if [[ -n "$RUN_AS" ]]; then
        # shellcheck disable=SC2086
        $RUN_AS "$@"
    else
        "$@"
    fi
}

peer_psql() {
    PGPASSWORD="$ADMIN_PASSWORD" "${PG_BIN}psql" -h "$PEER_HOST" -p "$PEER_PORT" -U "$ADMIN_USER" -d postgres -Atq -c "$1" 2>/dev/null
}

peer_is_primary() {
    [[ "$(peer_psql 'select not pg_is_in_recovery()')" == "t" ]]
}

# Timeline the peer is writing on (first 8 hex digits of the current WAL file name).
peer_timeline() {
    peer_psql "select ('x' || substr(pg_walfile_name(pg_current_wal_lsn()), 1, 8))::bit(32)::int"
}

# Timeline of this data directory: the highest NNNNNNNN.history file in pg_wal (a promoted node has one), else 1.
my_timeline() {
    local f
    f="$(ls "$PGDATA"/pg_wal/*.history 2>/dev/null | sort | tail -1)"
    if [[ -z "$f" ]]; then
        echo 1
    else
        printf '%d' "0x$(basename "$f" .history)"
    fi
}

start_postgres() {
    local flags=(-c "listen_addresses=*" -c wal_level=replica -c max_wal_senders=10 -c max_replication_slots=10
                 -c hot_standby=on -c max_slot_wal_keep_size=1GB -c "hba_file=$HBA_FILE")
    log "starting PostgreSQL ($1)"
    # shellcheck disable=SC2086
    exec $START_CMD "${flags[@]}" $EXTRA_FLAGS
}

refuse() {
    log "REFUSING TO START: $1"
    log "Rebuild this node as a replica of the current primary: scripts/pg-rebuild-replica.ps1 -Node $NODE"
    # shellcheck disable=SC2086
    exec $REFUSE_CMD
}

base_backup() {
    until peer_is_primary; do
        log "waiting for $PEER_HOST to be a primary..."
        sleep 3
    done
    while true; do
        log "cloning the primary $PEER_HOST (pg_basebackup, slot $SLOT)"
        # a slot of ours left over from an earlier clone would make -C fail
        peer_psql "select pg_drop_replication_slot(slot_name) from pg_replication_slots where slot_name = '$SLOT' and not active" >/dev/null
        mkdir -p "$PGDATA"
        find "$PGDATA" -mindepth 1 -delete 2>/dev/null
        chown postgres:postgres "$PGDATA" 2>/dev/null
        chmod 700 "$PGDATA"
        export PGPASSWORD="$REPL_PASSWORD"
        if runas "${PG_BIN}pg_basebackup" -h "$PEER_HOST" -p "$PEER_PORT" -U "$REPL_USER" -D "$PGDATA" \
                -X stream -R -C -S "$SLOT" --checkpoint=fast; then
            unset PGPASSWORD
            log "base backup done"
            return 0
        fi
        unset PGPASSWORD
        log "base backup failed (replication role not ready yet?), retrying in 5 s"
        sleep 5
    done
}

# ---------------------------------------------------------------- decide the role

if [[ ! -s "$PGDATA/PG_VERSION" ]]; then
    if [[ "$INITIAL_PRIMARY" == "true" ]] && ! peer_is_primary; then
        log "empty data directory and no primary anywhere: initializing as the initial primary"
        start_postgres "initial primary"
    fi
    base_backup
    start_postgres "standby of $PEER_HOST"
fi

if [[ -f "$PGDATA/standby.signal" ]]; then
    start_postgres "standby of $PEER_HOST"
fi

# This data directory was a primary.
if peer_is_primary; then
    mine="$(my_timeline)"
    theirs="$(peer_timeline)"
    log "the peer $PEER_HOST is a primary too: my timeline $mine, its timeline ${theirs:-unknown}"
    if [[ -z "$theirs" || "$mine" -le "$theirs" ]]; then
        refuse "I am a stale primary (timeline $mine, the peer's is ${theirs:-unknown}); starting would create two primaries"
    fi
    log "my timeline is newer: the peer is the stale one and will refuse to start"
fi
start_postgres "primary"
