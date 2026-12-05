#!/usr/bin/env bash
# Report material: the same machine seen at two levels.
#   cgroup v2 : what THIS worker (container or service) really uses and is limited to  -> truthful per worker
#   host      : /proc/meminfo, /proc/stat, loadavg                                      -> shared by everything on the machine
# On the VM:      bash compare-metrics.sh
# In a container: docker exec -i w1 bash -s < scripts/compare-metrics.sh
set -u

SAMPLE_SEC="${SAMPLE_SEC:-2}"

cg="${CGROUP_DIR:-}"   # override for tests
if [[ -z "$cg" && -r /proc/self/cgroup ]]; then
    rel="$(grep '^0::' /proc/self/cgroup | head -1 | cut -c4-)"
    if [[ "$rel" == "/" || -z "$rel" ]]; then cg=/sys/fs/cgroup; else cg="/sys/fs/cgroup${rel}"; fi
fi
[[ -r "$cg/cpu.stat" ]] || { echo "no readable cgroup v2 at '$cg'"; exit 1; }

usage_usec() { awk '/^usage_usec/ {print $2}' "$cg/cpu.stat"; }
host_cpu() { awk '/^cpu / {idle=$5+$6; total=0; for (i=2; i<=NF; i++) total+=$i; print total, idle}' /proc/stat; }

u1="$(usage_usec)"
read -r t1 i1 < <(host_cpu)
sleep "$SAMPLE_SEC"
u2="$(usage_usec)"
read -r t2 i2 < <(host_cpu)

cg_millis=$(( (u2 - u1) / (SAMPLE_SEC * 1000) ))   # usec delta / (sec * 1000) = millicores
host_busy_pct=$(( 100 * ( (t2 - t1) - (i2 - i1) ) / ( (t2 - t1) > 0 ? (t2 - t1) : 1 ) ))

cg_mem_mb=$(( $(cat "$cg/memory.current") / 1024 / 1024 ))
cg_max="$(cat "$cg/memory.max" 2>/dev/null || echo max)"
if [[ "$cg_max" == "max" ]]; then cg_max_txt="no limit"; else cg_max_txt="$(( cg_max / 1024 / 1024 )) MB"; fi
cg_pids="$(cat "$cg/pids.current" 2>/dev/null || echo '?')"

host_total_mb=$(( $(awk '/^MemTotal/ {print $2}' /proc/meminfo) / 1024 ))
host_avail_mb=$(( $(awk '/^MemAvailable/ {print $2}' /proc/meminfo) / 1024 ))
host_used_mb=$(( host_total_mb - host_avail_mb ))
cores="$(nproc)"

printf '\nSampled over %s s on %s\n\n' "$SAMPLE_SEC" "$(hostname)"
printf '%-22s %-26s %s\n' "" "cgroup (this worker)" "host (whole machine)"
printf '%-22s %-26s %s\n' "CPU used" "${cg_millis} m" "${host_busy_pct} % of ${cores} cores"
printf '%-22s %-26s %s\n' "Memory used" "${cg_mem_mb} MB (limit ${cg_max_txt})" "${host_used_mb} MB of ${host_total_mb} MB"
printf '%-22s %-26s %s\n' "Processes / load" "${cg_pids} in the cgroup" "loadavg $(cut -d' ' -f1-3 /proc/loadavg)"
printf '\ncgroup path: %s\n' "$cg"
