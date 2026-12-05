#!/usr/bin/env bash
# Runs as root on the worker node and prints labelled sections (used by collect-evidence.ps1).
# Secrets (worker token, broker password) are masked.
set -u
sec() { printf '\n===== %s =====\n' "$1"; }

sec "host"
hostnamectl 2>/dev/null | head -8
uname -r

sec "users: agent runs the worker, taskrunner runs the tasks"
id agent
id taskrunner

sec "sudo rule (agent may start tasks as taskrunner through timeout and prlimit only)"
cat /etc/sudoers.d/marketplace-agent

sec "task area: tmpfs mount, permissions, ACL"
mount | grep /var/lib/marketplace/tasks
grep marketplace /etc/fstab
ls -ld /var/lib/marketplace /var/lib/marketplace/tasks
getfacl -p /var/lib/marketplace/tasks

sec "worker.env (secrets masked)"
sed -E 's/^(WORKER_TOKEN|BROKER_PASSWORD)=.*/\1="********"/' /etc/marketplace/worker.env

sec "systemd: status and enforced limits"
systemctl status marketplace-agent --no-pager -l | head -15
systemctl show marketplace-agent -p MemoryMax -p CPUQuotaPerSecUSec -p TasksMax -p Restart -p SuccessExitStatus

sec "systemd: unit file"
cat /etc/systemd/system/marketplace-agent.service

sec "systemd: cleanup timer"
systemctl list-timers --no-pager | grep -E 'NEXT|marketplace'

sec "logrotate (dry run)"
logrotate -d /etc/logrotate.d/marketplace 2>&1 | head -20

sec "firewall (ufw)"
ufw status verbose

sec "ssh hardening"
sshd -T | grep -Ei '^(passwordauthentication|permitrootlogin|pubkeyauthentication|maxauthtries|kbdinteractiveauthentication) '
ls -l /etc/ssh/sshd_config.d/

sec "healthcheck.sh"
sudo -u agent /opt/marketplace/healthcheck.sh

sec "cgroup vs host metrics (idle)"
CGROUP_DIR=/sys/fs/cgroup/system.slice/marketplace-agent.service bash /tmp/marketplace-install/scripts/compare-metrics.sh

sec "agent log (last 30 lines)"
journalctl -u marketplace-agent -n 30 --no-pager
