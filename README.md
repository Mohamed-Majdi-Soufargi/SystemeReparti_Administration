# Distributed Resource Marketplace

Departments offer part of their Linux machines (workers); a coordinator allocates submitted tasks to them.
The coordinator is a Spring Boot pair (leader through a PostgreSQL lease, standby answers 503), the database is a
PostgreSQL streaming-replication pair, the broker is an Artemis live/backup pair, workers are three Docker containers
(`w0`..`w2`) plus one Ubuntu VM (`w3`), and a React dashboard shows the cluster.

Contract for every message, endpoint and table: [docs/contracts.md](docs/contracts.md).
Measured results (failovers, policy experiment) and their raw console output: [docs/evidence/](docs/evidence/).

## What runs

| Container | Role |
|---|---|
| `coordinator1` (`:8080`), `coordinator2` (`:8081`) | coordinators; one leader, the other is standby and answers `503` |
| `pg1`, `pg2` | PostgreSQL pair, asynchronous streaming replication |
| `artemis1` (172.30.0.11), `artemis2` (172.30.0.12) | Artemis live/backup pair with replication |
| `w0`, `w1`, `w2` | Docker workers, departments A/B/C |
| `dashboard` (`:3000`) | React frontend: overview, workers, task list and details, submit form, policy switch |

Networks: `frontend-net` (dashboard, coordinators, workers), `backend-net` (coordinators and PostgreSQL only),
`worker-net` (brokers and everybody that talks JMS). Workers cannot reach PostgreSQL.

## Prerequisites

- Docker Desktop with Compose v2, 6 GB of RAM free, ports 3000, 8080, 8081, 61616, 61617 free.
- PowerShell 5.1+ for the scripts in `scripts/` and `deploy/examples/`.
- Optional: an Ubuntu VM for `w3` (see [deploy/linux/README.md](deploy/linux/README.md)).

## Run

```powershell
git clone <repo> ; cd SystemeReparti_Administration
docker compose -f deploy/docker-compose.yml config -q        # must print nothing
docker compose -f deploy/docker-compose.yml up -d --build
```

Wait about 60 s (the brokers synchronize and the workers re-register), then:

```powershell
$env:MKT_USER = "admin"; $env:MKT_PASS = "admin"
. .\scripts\api-helpers.ps1
Get-MktLeader                                   # {role, term, holder} of the leader
Invoke-MktGet (Get-MktLeader) "/api/workers"    # w0..w2 ONLINE
```

Dashboard: http://localhost:3000, login `admin` / `admin` (also `bob`/`bob`; passwords equal usernames — dev only).
Submit a task with the JSON examples in `deploy/examples/` (e.g. `stress-small.json`).

The standby answers every API call with `503` and `X-Coordinator-Role: STANDBY`; clients hold both URLs and retry.

Note: never run `docker compose down -v` — it deletes the PostgreSQL volumes. Plain `down` is safe.
There is no broker quorum: after a full-cold start the live broker must come up first, which the compose stack and
`scripts/reset-artemis-pair.ps1` handle.

## Failover tests

Each script crashes a component with `docker kill`, sends/finishes a task and prints PASS/FAIL.
Set `$env:MKT_USER`/`$env:MKT_PASS` first.

```powershell
powershell -ExecutionPolicy Bypass -File deploy\examples\test-leader-failover.ps1
powershell -ExecutionPolicy Bypass -File deploy\examples\test-db-failover.ps1
powershell -ExecutionPolicy Bypass -File scripts\reset-artemis-pair.ps1      # rebuild the broker pair first
powershell -ExecutionPolicy Bypass -File deploy\examples\test-broker-failover.ps1
```

After a database failover, rebuild the old primary:
`powershell -ExecutionPolicy Bypass -File scripts\pg-rebuild-replica.ps1 -Node pg1`.
After a broker test the pair is no longer redundant: run `reset-artemis-pair.ps1` (2 to 3 min).

## Experiment (scheduling policies)

```powershell
$env:MKT_USER = "admin"; $env:MKT_PASS = "admin"
powershell -ExecutionPolicy Bypass -File deploy\examples\run-experiment.ps1
```

3 policies × 5 runs × a seeded 30-task workload; writes `docs/evidence/experiment-runs.csv`,
`experiment-summary.csv` (mean/sample sd) and `experiment-charts.html`.

## Layout

- `common/` message envelope, DTOs, enums — shared contract code.
- `coordinator/` API, scheduler, leader lease, failure detector, recovery, JMS consumer.
- `worker/` agent (JMS, heartbeat, sandboxed task processes, cgroup v2 metrics) and the four workloads.
- `frontend/` dashboard (React + Vite).
- `deploy/` compose file, PostgreSQL HA entrypoint, Linux units, example payloads and test scripts.
- `scripts/` install/deploy for the VM, firewall, SSH hardening, failover, evidence helpers.
- `docs/contracts.md`, `docs/evidence/` — contract and measurements.
