#!/usr/bin/env bash
# SSH with keys only: no passwords, no root login. Refuses to run unless an authorized key exists for ADMIN_USER,
# otherwise you would lock yourself out.
#   sudo ADMIN_USER=ubuntu bash harden-ssh.sh
set -euo pipefail

ADMIN_USER="${ADMIN_USER:-${SUDO_USER:-}}"
[[ $EUID -eq 0 ]] || { echo "run as root" >&2; exit 1; }
[[ -n "$ADMIN_USER" ]] || { echo "set ADMIN_USER" >&2; exit 1; }

KEYS="$(getent passwd "$ADMIN_USER" | cut -d: -f6)/.ssh/authorized_keys"
if [[ ! -s "$KEYS" ]]; then
    echo "ERROR: $KEYS is missing or empty. Install your public key first (ssh-copy-id / see deploy/linux/README.md)." >&2
    exit 1
fi

CONF=/etc/ssh/sshd_config.d/00-marketplace.conf
cat > "$CONF" <<CFG
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin no
PubkeyAuthentication yes
MaxAuthTries 3
CFG

if sshd -t; then
    systemctl reload ssh 2>/dev/null || systemctl reload sshd
    echo "SSH is now key-only. Keep this session open and test a second login before you close it."
else
    rm -f "$CONF"
    echo "ERROR: sshd rejected the configuration, change removed" >&2
    exit 1
fi
