#!/usr/bin/env bash
# First-time setup of a worker node on Ubuntu 22.04 / 24.04. Run as root, normally through deploy-agent.sh --install:
#   sudo bash install-worker.sh --host-ip 192.168.1.10 [--name w3 --dept C --cpu 1500 --mem 1536 --slots 2]
# Expects, next to the scripts/ folder: deploy/linux/ (units, templates) and jar/ (worker.jar + lib/).
set -euo pipefail

NAME=w3
DEPT=C
CPU=1500        # millicores offered
MEM=1536        # MB offered
SLOTS=2
HOST_IP=""
TOKEN="shared-secret"
BROKER_USER="artemis"
BROKER_PASSWORD="artemis"
TMPFS_SIZE="256m"

die() { echo "ERROR: $*" >&2; exit 1; }
log() { echo "[install] $*"; }

while [[ $# -gt 0 ]]; do
    case "$1" in
        --host-ip) HOST_IP="$2"; shift 2 ;;
        --name) NAME="$2"; shift 2 ;;
        --dept) DEPT="$2"; shift 2 ;;
        --cpu) CPU="$2"; shift 2 ;;
        --mem) MEM="$2"; shift 2 ;;
        --slots) SLOTS="$2"; shift 2 ;;
        --token) TOKEN="$2"; shift 2 ;;
        --broker-user) BROKER_USER="$2"; shift 2 ;;
        --broker-password) BROKER_PASSWORD="$2"; shift 2 ;;
        --tmpfs-size) TMPFS_SIZE="$2"; shift 2 ;;
        *) die "unknown option $1" ;;
    esac
done

[[ $EUID -eq 0 ]] || die "run as root (sudo)"
[[ -n "$HOST_IP" ]] || die "--host-ip is required (the machine that runs the broker and the coordinator)"

SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
[[ -f "$SRC/jar/worker.jar" && -d "$SRC/jar/lib" ]] || die "missing $SRC/jar/worker.jar or $SRC/jar/lib"
[[ -d "$SRC/deploy/linux" ]] || die "missing $SRC/deploy/linux"

log "packages"
export DEBIAN_FRONTEND=noninteractive
apt-get update -y
apt-get install -y openjdk-17-jre-headless acl logrotate ufw curl sudo python3

log "users: agent (runs the worker) and taskrunner (runs the tasks, no login, no sudo)"
id agent >/dev/null 2>&1 || useradd --system --home-dir /var/lib/marketplace --shell /usr/sbin/nologin agent
id taskrunner >/dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin taskrunner

log "directories"
install -d -m 0755 /opt/marketplace
install -d -o agent -g agent -m 0750 /var/lib/marketplace
install -d -o agent -g agent -m 0750 /var/lib/marketplace/tasks
install -d -m 0755 /var/log/marketplace
install -d -o root -g agent -m 0750 /etc/marketplace

log "task area: tmpfs of $TMPFS_SIZE, nosuid,nodev,noexec (it counts against the VM's RAM)"
AGENT_UID="$(id -u agent)"
AGENT_GID="$(id -g agent)"
FSTAB_LINE="tmpfs /var/lib/marketplace/tasks tmpfs size=${TMPFS_SIZE},mode=0750,uid=${AGENT_UID},gid=${AGENT_GID},nosuid,nodev,noexec 0 0"
if grep -q ' /var/lib/marketplace/tasks ' /etc/fstab; then
    log "fstab already has the task area, left unchanged"
else
    echo "$FSTAB_LINE" >> /etc/fstab
fi
systemctl daemon-reload
mountpoint -q /var/lib/marketplace/tasks || mount /var/lib/marketplace/tasks

log "agent files"
install -m 0644 "$SRC/jar/worker.jar" /opt/marketplace/worker.jar
rm -rf /opt/marketplace/lib
cp -r "$SRC/jar/lib" /opt/marketplace/lib
for f in prepare-task-dir.sh healthcheck.sh cleanup-tasks.sh; do
    sed 's/\r$//' "$SRC/scripts/$f" > "/opt/marketplace/$f"
    chmod 0755 "/opt/marketplace/$f"
done
chmod -R a+rX /opt/marketplace

log "sudo rule: agent may start tasks as taskrunner, through timeout and prlimit only"
SUDOERS=/etc/sudoers.d/marketplace-agent
cat > "$SUDOERS.tmp" <<SUDO
# Resource Marketplace: the worker agent runs each task as the unprivileged user taskrunner.
agent ALL=(taskrunner) NOPASSWD: /usr/bin/timeout, /usr/bin/prlimit
SUDO
chmod 0440 "$SUDOERS.tmp"
visudo -cf "$SUDOERS.tmp" >/dev/null || { rm -f "$SUDOERS.tmp"; die "generated sudoers rule is invalid"; }
mv "$SUDOERS.tmp" "$SUDOERS"

log "worker configuration: /etc/marketplace/worker.env"
cat > /etc/marketplace/worker.env <<ENV
WORKER_NAME="$NAME"
WORKER_DEPARTMENT="$DEPT"
OFFER_CPU_MILLIS="$CPU"
OFFER_MEM_MB="$MEM"
MAX_TASKS="$SLOTS"
BROKER_URL="(tcp://$HOST_IP:61616,tcp://$HOST_IP:61617)?reconnectAttempts=-1&retryInterval=1000"
BROKER_USER="$BROKER_USER"
BROKER_PASSWORD="$BROKER_PASSWORD"
WORKER_TOKEN="$TOKEN"
COORDINATOR_URLS="http://$HOST_IP:8080,http://$HOST_IP:8081"
TASK_DIR="/var/lib/marketplace/tasks"
HEARTBEAT_SEC="5"
SANDBOX_USER="taskrunner"
ENV
chown root:agent /etc/marketplace/worker.env
chmod 0640 /etc/marketplace/worker.env

log "systemd units (service limit = offer + 256 MB / 0.25 core for the agent JVM itself)"
MEM_MAX=$((MEM + 256))
CPU_QUOTA=$(((CPU + 250) / 10))
sed -e "s/@MEMORY_MAX@/${MEM_MAX}/" -e "s/@CPU_QUOTA@/${CPU_QUOTA}/" \
    "$SRC/deploy/linux/marketplace-agent.service" > /etc/systemd/system/marketplace-agent.service
install -m 0644 "$SRC/deploy/linux/marketplace-cleanup.service" /etc/systemd/system/marketplace-cleanup.service
install -m 0644 "$SRC/deploy/linux/marketplace-cleanup.timer" /etc/systemd/system/marketplace-cleanup.timer
install -m 0644 "$SRC/deploy/linux/marketplace-logrotate" /etc/logrotate.d/marketplace
systemctl daemon-reload
systemctl enable --now marketplace-agent.service marketplace-cleanup.timer

sleep 5
systemctl --no-pager --lines=5 status marketplace-agent.service || true
log "done. Next: sudo bash scripts/firewall.sh --host-ip $HOST_IP --admin-cidr <your LAN, e.g. 192.168.1.0/24>"
