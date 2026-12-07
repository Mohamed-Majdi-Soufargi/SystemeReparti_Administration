#!/usr/bin/env bash
# Health of one worker. Exit 0 = healthy, 1 = unhealthy. One line per check.
# On the VM it checks the systemd service; in a container (Docker HEALTHCHECK) it checks the java process.
# Settings come from /etc/marketplace/worker.env when present, otherwise from the environment.
set -u

ENV_FILE=/etc/marketplace/worker.env
if [[ -r "$ENV_FILE" ]]; then
    set -a
    # shellcheck disable=SC1090
    . "$ENV_FILE"
    set +a
fi

WORKER_NAME="${WORKER_NAME:-w0}"
BROKER_URL="${BROKER_URL:-tcp://localhost:61616}"
COORDINATOR_URLS="${COORDINATOR_URLS:-http://localhost:8080}"
TASK_DIR="${TASK_DIR:-/var/lib/marketplace/tasks}"
DISK_LIMIT_PCT="${DISK_LIMIT_PCT:-90}"
HEARTBEAT_MAX_AGE_SEC="${HEARTBEAT_MAX_AGE_SEC:-30}"
WORKER_TOKEN="${WORKER_TOKEN:-}"

status=0
ok() { echo "OK   $1: $2"; }
fail() { echo "FAIL $1: $2"; status=1; }

tcp_open() { # host port
    timeout 3 bash -c "exec 3<>/dev/tcp/$1/$2" 2>/dev/null
}

# 1. the agent runs
if [[ -d /run/systemd/system ]] && command -v systemctl >/dev/null 2>&1; then
    if systemctl is-active --quiet marketplace-agent; then
        ok agent "service marketplace-agent is active"
    else
        fail agent "service marketplace-agent is not active"
    fi
else
    found=0
    for f in /proc/[0-9]*/cmdline; do
        if tr '\0' ' ' < "$f" 2>/dev/null | grep -q 'worker\.jar'; then
            found=1
            break
        fi
    done
    if [[ $found -eq 1 ]]; then ok agent "worker.jar process found"; else fail agent "no worker.jar process"; fi
fi

# 2. the broker accepts connections (first host of the URL)
broker_hostport="$(echo "$BROKER_URL" | sed -E 's#^\(?tcp://##; s#[,)?].*$##')"
broker_host="${broker_hostport%%:*}"
broker_port="${broker_hostport##*:}"
if tcp_open "$broker_host" "$broker_port"; then
    ok broker "$broker_host:$broker_port reachable"
else
    fail broker "$broker_host:$broker_port not reachable"
fi

# 3. at least one coordinator answers
api_ok=0
api_url=""
IFS=',' read -ra urls <<< "$COORDINATOR_URLS"
for u in "${urls[@]}"; do
    u="$(echo "$u" | tr -d ' ')"
    hp="$(echo "$u" | sed -E 's#^https?://##; s#/.*$##')"
    if tcp_open "${hp%%:*}" "${hp##*:}"; then
        api_ok=1
        api_url="$u"
        break
    fi
done
if [[ $api_ok -eq 1 ]]; then ok coordinator "$api_url reachable"; else fail coordinator "no coordinator URL reachable"; fi

# 4. the task area is not full
if [[ -d "$TASK_DIR" ]]; then
    used="$(df --output=pcent "$TASK_DIR" | tail -1 | tr -dc '0-9')"
    if [[ -n "$used" && "$used" -lt "$DISK_LIMIT_PCT" ]]; then
        ok disk "task area ${used}% used"
    else
        fail disk "task area ${used:-?}% used (limit ${DISK_LIMIT_PCT}%)"
    fi
fi

# 5. the coordinator sees fresh heartbeats from this worker (needs curl and python3; skipped otherwise)
if [[ $api_ok -eq 1 ]] && command -v curl >/dev/null 2>&1 && command -v python3 >/dev/null 2>&1; then
    if verdict="$(curl -fs --max-time 4 -H "X-Worker-Token: $WORKER_TOKEN" "$api_url/api/workers" | python3 -c '
import sys, json, datetime
name, max_age = sys.argv[1], int(sys.argv[2])
try:
    workers = json.load(sys.stdin)
except Exception:
    print("unreadable answer"); sys.exit(2)
w = next((x for x in workers if x.get("name") == name), None)
if w is None:
    print("worker unknown to the coordinator"); sys.exit(2)
hb = w.get("lastHeartbeat")
age = None
if hb:
    ts = datetime.datetime.fromisoformat(hb.replace("Z", "+00:00"))
    age = (datetime.datetime.now(datetime.timezone.utc) - ts).total_seconds()
print("status %s, last heartbeat %s s ago" % (w.get("status"), "?" if age is None else int(age)))
sys.exit(0 if w.get("status") == "ONLINE" and age is not None and age <= max_age else 2)
' "$WORKER_NAME" "$HEARTBEAT_MAX_AGE_SEC")"; then
        ok heartbeat "$verdict"
    else
        fail heartbeat "${verdict:-coordinator did not answer}"
    fi
fi

exit $status
