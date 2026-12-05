#!/usr/bin/env bash
# Runs as root before the agent starts (ExecStartPre=+ in the unit).
# The task area is a tmpfs, empty after every reboot, so its permissions are set here and not once at install time.
#   - owner agent, mode 750: nobody else can list or read it
#   - ACL: taskrunner (the unprivileged user tasks run as) may write inside, and every new file or
#     directory inherits "agent can read/write" so the agent always reads and deletes task output
set -euo pipefail

DIR="${1:-/var/lib/marketplace/tasks}"

chown agent:agent "$DIR"
chmod 0750 "$DIR"
setfacl -m u:taskrunner:rwx,d:u:taskrunner:rwx,d:u:agent:rwx "$DIR"
