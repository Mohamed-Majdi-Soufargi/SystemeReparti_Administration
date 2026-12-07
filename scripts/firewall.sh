#!/usr/bin/env bash
# ufw policy for a worker node: deny everything, allow only what the worker needs.
#   in : SSH from the admin network only   (+ broker / API ports with --ha-node, for the standby services later)
#   out: broker port and API port of the host machine, DNS, DHCP, NTP   (+ 80/443 with --allow-web, e.g. for apt)
#   sudo bash firewall.sh --host-ip 192.168.1.10 --admin-cidr 192.168.1.0/24 [--allow-web] [--ha-node]
set -euo pipefail

HOST_IP=""
ADMIN_CIDR=""
ALLOW_WEB=0
HA_NODE=0

while [[ $# -gt 0 ]]; do
    case "$1" in
        --host-ip) HOST_IP="$2"; shift 2 ;;
        --admin-cidr) ADMIN_CIDR="$2"; shift 2 ;;
        --allow-web) ALLOW_WEB=1; shift ;;
        --ha-node) HA_NODE=1; shift ;;
        *) echo "unknown option $1" >&2; exit 1 ;;
    esac
done
[[ $EUID -eq 0 ]] || { echo "run as root" >&2; exit 1; }
[[ -n "$HOST_IP" && -n "$ADMIN_CIDR" ]] || { echo "--host-ip and --admin-cidr are required (a wrong admin network locks you out of SSH)" >&2; exit 1; }

ufw --force reset
ufw default deny incoming
ufw default deny outgoing

ufw allow in from "$ADMIN_CIDR" to any port 22 proto tcp comment 'ssh from the admin network'
ufw allow out to "$HOST_IP" port 61616 proto tcp comment 'JMS broker'
ufw allow out to "$HOST_IP" port 61617 proto tcp comment 'JMS standby broker'
ufw allow out to "$HOST_IP" port 8080 proto tcp comment 'coordinator API'
ufw allow out to "$HOST_IP" port 8081 proto tcp comment 'coordinator standby API'
ufw allow out 53 comment 'dns'
ufw allow out 67/udp comment 'dhcp'
ufw allow out 123/udp comment 'ntp'

if [[ $ALLOW_WEB -eq 1 ]]; then
    ufw allow out 80/tcp comment 'web (apt)'
    ufw allow out 443/tcp comment 'web (apt)'
fi
if [[ $HA_NODE -eq 1 ]]; then
    ufw allow in from "$HOST_IP" to any port 61616 proto tcp comment 'standby broker'
    ufw allow in from "$HOST_IP" to any port 8080 proto tcp comment 'standby coordinator'
fi

ufw --force enable
ufw status verbose
