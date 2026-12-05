#!/usr/bin/env bash
# Ship the worker to the Linux node over SSH (key-based) and (re)start it. Run from Git Bash / WSL / Linux.
#   scripts/deploy-agent.sh user@vm-ip --install --host-ip 192.168.1.10    first time: full installation
#   scripts/deploy-agent.sh user@vm-ip                                     later: new jar + restart
# The jar comes from the Docker image marketplace-worker (docker compose build), so no local Maven is needed.
# shellcheck disable=SC2029  # $REMOTE is meant to expand on this machine
set -euo pipefail

export MSYS_NO_PATHCONV=1
TARGET="${1:-}"
[[ -n "$TARGET" && "$TARGET" != -* ]] || { echo "usage: $0 user@host [--install --host-ip IP [install-worker options]]" >&2; exit 1; }
shift

INSTALL=0
INSTALL_ARGS=()
if [[ "${1:-}" == "--install" ]]; then
    INSTALL=1
    shift
    INSTALL_ARGS=("$@")
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT

echo "[deploy] taking worker.jar and lib/ from the image marketplace-worker"
cid="$(docker create marketplace-worker)"
docker cp "$cid:/app/worker.jar" "$STAGE/worker.jar"
docker cp "$cid:/app/lib" "$STAGE/lib"
docker rm "$cid" >/dev/null

REMOTE=/tmp/marketplace-install
if [[ $INSTALL -eq 1 ]]; then
    mkdir -p "$STAGE/pkg/jar" "$STAGE/pkg/deploy"
    cp "$STAGE/worker.jar" "$STAGE/pkg/jar/worker.jar"
    cp -r "$STAGE/lib" "$STAGE/pkg/jar/lib"
    cp -r "$ROOT/scripts" "$STAGE/pkg/scripts"
    cp -r "$ROOT/deploy/linux" "$STAGE/pkg/deploy/linux"

    echo "[deploy] uploading the installation package to $TARGET:$REMOTE"
    ssh "$TARGET" "rm -rf $REMOTE && mkdir -p $REMOTE"
    scp -r "$STAGE/pkg/." "$TARGET:$REMOTE/"
    # files that went through a Windows checkout may have CRLF line endings
    ssh "$TARGET" "find $REMOTE/scripts $REMOTE/deploy -type f -exec sed -i 's/\r\$//' {} +"
    ssh -t "$TARGET" "sudo bash $REMOTE/scripts/install-worker.sh ${INSTALL_ARGS[*]}"
else
    echo "[deploy] uploading the new jar to $TARGET"
    ssh "$TARGET" "rm -rf $REMOTE/jar && mkdir -p $REMOTE/jar"
    scp -r "$STAGE/worker.jar" "$STAGE/lib" "$TARGET:$REMOTE/jar/"
    ssh -t "$TARGET" "sudo install -m 0644 $REMOTE/jar/worker.jar /opt/marketplace/worker.jar && sudo rm -rf /opt/marketplace/lib && sudo cp -r $REMOTE/jar/lib /opt/marketplace/lib && sudo chmod -R a+rX /opt/marketplace && sudo systemctl restart marketplace-agent && sleep 3 && systemctl is-active marketplace-agent"
fi
echo "[deploy] done"
