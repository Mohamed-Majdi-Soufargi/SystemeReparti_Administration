# Distributed Resource Marketplace — Project Report

Course project: Distributed Systems + Linux System Administration. 2026-12-07.

The report describes the built system, how it was measured, and what it does *not* do.
Every measurement quoted here has its raw console output in `docs/evidence/` (file names are given in the tables).
The message/REST/DB contract is in `docs/contracts.md`; this report explains and evaluates it.

---

## 1. Problem and concept

Organisations with several departments often have idle machines in one department while another is overloaded. The
project builds a small **resource marketplace**: departments offer part of their Linux machines as *worker capacity*
(CPU millicores, memory MB, task slots); users submit *tasks*; a *coordinator* decides where each task runs, tracks it
to completion, and bills the submitting department in credits.

The design is a **master–worker** system with the master made redundant:

- one leader coordinator (elected through a database lease) accepts API calls and schedules;
- one standby coordinator answers `503` and takes over in seconds;
- workers are autonomous: they run tasks in sandboxed processes, report heartbeats and events, and survive
  coordinator failovers;
- every state change is fenced by an *attempt* number and a leader *term*, so a delayed or duplicate message from an
  old leader or an old attempt can never corrupt the state.

Everything is at-least-once (JMS), so every handler is idempotent and every transition is checked.

## 2. Architecture and networks

| Component | Instances | Role |
|---|---|---|
| Coordinators | `coordinator1` :8080, `coordinator2` :8081 | REST API, scheduler, failure detector, recovery, billing. One leader (lease in PostgreSQL), one standby (503). |
| Database | `pg1`, `pg2` | PostgreSQL 16 pair, asynchronous streaming replication, same image, role decided by the data directory. |
| Broker | `artemis1` 172.30.0.11, `artemis2` 172.30.0.12 | ActiveMQ Artemis live/backup pair with replication, fixed IPs on `worker-net`. |
| Workers | `w0` (A), `w1` (B), `w2` (C) in Docker; `w3` (C) on an Ubuntu VM | Run tasks as child JVM processes, heartbeat every 5 s, collect cgroup v2 metrics. |
| Dashboard | `dashboard` :3000 | React: overview, worker list, task list/details, submit form, policy switch. |

Networks (Docker Compose):
`frontend-net` — dashboard, coordinators, workers; `backend-net` — only coordinators and PostgreSQL;
`worker-net` — brokers and every JMS client (coordinators, workers). Workers can never reach PostgreSQL, and the
dashboard never reaches the brokers. The VM worker reaches the broker and the API through the host's published ports.

Clients speak to the broker through a failover URL that lists both brokers. Inside Docker, `ha=true` lets the client
discover the partner; a client outside (the VM) cannot use it, because the brokers announce their Docker-internal
addresses. The worker therefore lists both host ports and relies on `failover` reconnection:

```
in Docker: (tcp://172.30.0.11:61616,tcp://172.30.0.12:61616)?ha=true&reconnectAttempts=-1&retryInterval=1000
           &confirmationWindowSize=1048576&connectionTTL=8000&clientFailureCheckPeriod=2000
VM worker: (tcp://HOST_IP:61616,tcp://HOST_IP:61617)?reconnectAttempts=-1&retryInterval=1000
```

The last two options of the in-cluster URL are a deliberate tuning: the default connection TTL of 60 s made a broker
failover take about 58 s to be noticed; with an 8 s TTL the measured recovery is 13.4 s ± 4.3 s (section 11).

## 3. Workers and offers

A worker registers with an **offer**: CPU in millicores, memory in MB, and a maximum number of concurrent tasks.
The running configuration:

| Worker | Department | CPU | Memory | Slots | Where |
|---|---|---|---|---|---|
| w0 | A | 500 m | 512 MB | 1 | Docker container |
| w1 | B | 1000 m | 1024 MB | 2 | Docker container |
| w2 | C | 2000 m | 2048 MB | 3 | Docker container |
| w3 | C | 1500 m | 1536 MB | 2 | Ubuntu 24.04 VM, systemd |

Registration is idempotent and carries the worker's `highestTermSeen` and its `runningAttempts`, so a worker that
survives a coordinator failover re-announces what it is running and the new leader reconciles with its database
instead of losing the task.

Measured usage in heartbeats comes from **cgroup v2 of the worker itself** (container cgroup in Docker, the service
cgroup under systemd), not from the host — see the comparison in section 9.

## 4. Tasks and workloads

A task has a name, a type, required CPU/memory, priority 1–3, a timeout, a retry budget, optional `parameters`, and an
optional input file. Four workload types, each a separate JVM in the worker:

| Type | Does | Parameters | Input |
|---|---|---|---|
| `CSV_STATS` | row/column statistics of a CSV | — | CSV file |
| `FILE_COMPRESS` | gzip a file | — | any file |
| `PRIME_COMPUTE` | count primes up to a limit, writes progress | `limit` | none |
| `STRESS` | CPU/memory load for a duration (demo/failure tests) | `seconds`, `memMb` | none |

Lifecycle: submit → validate (impossible requests are `REJECTED` immediately, e.g. 5000 MB when no worker offers
that) → `PENDING` → scheduler reserves capacity and sends a `TASK_ASSIGNMENT` → worker downloads input, runs,
uploads the result, reports `TASK_COMPLETED`/`TASK_FAILED` → completion is billed. A user can cancel any
non-terminal task; the coordinator sends `TASK_CANCEL` fenced by term and attempt. Failures are **not** retried
(the user asked for that run); only `LOST` tasks (worker died) are retried, up to `maxRetries`, each retry a new
attempt number.

## 5. Scheduling

Every 500 ms the leader schedules pending tasks in order of effective priority (priority + 1 level per
`scheduler.aging.sec` of queue wait, so low-priority tasks cannot starve):

1. **Eligibility** uses the *reservation ledger*, never live measurements: free CPU = offer − Σ requirements of
   SCHEDULED/RUNNING tasks; same for memory; plus the slot count. Measurements are for display and monitoring; the
   ledger is what prevents oversubscription.
2. **Locality**: the policy first runs over the submitter's own department; only if no worker there is eligible does
   the task overflow to other departments.
3. **Policy** chooses among eligible workers (table below).
4. **Reservation** commits in one DB transaction that re-checks the leader lease (`guard()` takes a row lock), bumps
   the attempt, and writes two events: `DECISION` (with the explanation) and `SCHEDULED` (with the reservation).
5. The assignment is sent *after* commit; if the broker refuses it, the reservation is released and the task goes
   back to `PENDING`.

Policies:

| Policy | Rule | Intent |
|---|---|---|
| `ROUND_ROBIN` | rotate by worker name among eligible workers | simple spread |
| `LEAST_LOADED` | max of `0.4·freeCPU/offer + 0.4·freeMem/offer + 0.2·freeSlots/slots` | balanced load |
| `BEST_FIT` | min of leftover `(free−need)/offer` for CPU + memory | pack tightly |

Anti-starvation: a task that has waited more than `scheduler.starvation.sec` and *fits some online offer* but finds no
free capacity stops the placement of lower-ranked tasks until it fits.

Every decision is logged with its reasons, which is what makes the scheduling auditable. Real examples recorded
during the experiment:

```
Placed on w2 by LEAST_LOADED (overflow: own department has no eligible worker):
  scores w2 0.457; rejected: w0 (CPU: need 200m, free 100m); w1 (memory: need 768 MB, free 512 MB)
Placed on w2 by LEAST_LOADED (overflow: own department has no eligible worker):
  scores w2 0.668; rejected: w0 (CPU: need 600m, free 100m); w1 (CPU: need 600m, free 200m)
Placed on w0 by LEAST_LOADED (own department): scores w0 1.000; rejected: w1 (CPU: need 400m, free 200m)
```

## 6. Messaging, state machine, idempotency and fencing

All messages share an envelope: `messageId` (UUID, deduplication key), `type`, `workerId`, `taskId`, `attempt`,
`term`, `timestamp`, `payload`. Queues: `coordinator.events` (worker → coordinator; persistent, except heartbeats
which are non-persistent with a 15 s TTL so a backlog of stale heartbeats cannot flood the broker) and
`worker.<id>.tasks` (coordinator → worker; persistent). Failed deliveries go to the `DLQ`.

State machine (enforced in one place, illegal transitions are rejected and logged):

```
SUBMITTED → PENDING (validated) | REJECTED (impossible)
PENDING → SCHEDULED (placed)
SCHEDULED → RUNNING (TASK_STARTED) | PENDING (no start within 10 s)
RUNNING → COMPLETED | FAILED (failure or timeout)
SCHEDULED/RUNNING + worker OFFLINE → LOST → PENDING (attempt+1) | FAILED (no retries left)
any non-terminal + user cancel → CANCELLED
```

Fencing exists because JMS is at-least-once and leaders can be slow:

- **Attempt fence** — the coordinator ignores any event whose `attempt` is not the task's current attempt. A worker
  that finished attempt 1 after the task was already retried as attempt 2 cannot overwrite the newer state.
- **Term fence** — workers ignore `TASK_ASSIGNMENT`/`TASK_CANCEL` with a term lower than the highest term seen. A
  deposed coordinator cannot dispatch anything.
- **Commit-time fence** — every write transaction re-checks the lease (`guard()`), so scheduling by a zombie leader
  fails at the database, not just in memory.

Delivery: assignments use `CLIENT_ACKNOWLEDGE`; the worker acknowledges only after recording `(taskId, attempt)`
locally. Duplicate events are harmless because handlers are idempotent (state transitions check the current state).

Known gap: there is **no persistent outbox** on the worker. If the broker is unreachable when an event is produced,
the send is retried a bounded number of times and the event can be lost; the coordinator then marks the task LOST
after the worker-offline path and retries it. The failover logs show the line `Gave up sending TASK_COMPLETED ...
(no outbox yet)`. This is a deliberate, documented limitation (section 12), not an accident.

## 7. Failure detection and recovery

- Workers heartbeat every 5 s. The leader marks a worker `SUSPECT` after 10 s of silence and `OFFLINE` after 15 s.
- **Takeover grace**: for 15 s after becoming leader, the failure detector does nothing. The heartbeat timestamps in
  the database predate the switch; without the grace period every healthy worker would look dead and its tasks would
  be retried for nothing.
- When a worker goes OFFLINE, its SCHEDULED and RUNNING tasks go `LOST`, then `PENDING` with attempt+1 if retries
  remain, otherwise `FAILED`.
- A task that is SCHEDULED but has not sent `TASK_STARTED` within 10 s is returned to `PENDING` (the assignment was
  probably lost with a broker).
- Re-registration reconciliation: a returning worker reports `runningAttempts`; attempts it no longer runs are
  reconciled (retried or failed), and attempts it runs are adopted by the new leader. A short ghost grace avoids
  racing a worker that is just reconnecting.

## 8. High availability

### 8.1 Coordinators — lease, term, self-fencing

Leader election is one atomic `UPDATE ... RETURNING` on the single row `leader_lease`:

- the update succeeds if the row is free, expired (`expires_at < now()`, database clock), or already ours;
- taking it from somebody else **increments the term**, the fencing token; each process start gets a random instance
  id, so a restarted coordinator always gets a new term;
- lease length 6 s, renewal every 2 s; the leader stops acting 1 s **before** expiry even if the database is
  unreachable or the JVM was paused (local self-fence);
- the standby answers every request with `503` + `X-Coordinator-Role: STANDBY` before any authentication;
- the JMS consumer of `coordinator.events` only runs on the leader (`EventConsumerGate`);
- a leader that loses the lease **exits** (fail-stop); Docker restarts it as a standby with no stale state.

Measured (section 11): 5 runs, 3 crashes (`docker kill`) and 2 clean stops. Mean takeover 4.9 s ± 2.7 s
(kills 6.8 s ± 1.0 s, stops 2.05 s). In every run the in-flight task completed on attempt 1 with two terms in its
events (before/after).

### 8.2 Database — pair with explicit fencing and async replication

`deploy/pg/ha-entrypoint.sh` decides the role from the data directory: an empty directory initializes the first
primary; any other empty node waits for the peer and clones it with `pg_basebackup` (replication slot); a directory
with `standby.signal` starts as standby; a node that was a primary **refuses to start** if the peer is also a primary
on a newer timeline. Two primaries can therefore never both serve.

Failover is explicit (`scripts/pg-failover.ps1`): **fence first** (set `restart=no` and stop/kill the unreachable
node, so it can never come back as a second primary), then wait until the peer reports `pg_is_in_recovery() = f`,
then promote, then check the API answers. Replication is **asynchronous** on purpose (the original plan said
synchronous): a primary that cannot reach the standby must not block task submission, and the coordinator already
tolerates the loss of the last commits by reconciling worker reports.

Measured (section 11): 5 crash runs — promotion 1.7 s ± 0.3 s, API answering 3.7 s ± 0.6 s after the crash, task
completed on attempt 1, no LOST. Automatic path (watch mode, 3 failed checks 2 s apart): promote 3.0 s after the
third check. Fencing path (`docker pause` on a hung primary): fence then promote in 0.3 s.

### 8.3 Broker — live/backup pair

Artemis runs as a replication pair: `artemis1` live, `artemis2` backup, both on `worker-net` with **fixed IPs**
(16.16 lessons: a killed container's hostname stops resolving, so clients must not use names). Both run with
`--no-autotune` (auto-tune can crash a fresh broker: `journal-buffer-timeout ... -1272000`), and the live broker
carries `check-for-active-server` (a backup that still sees a live server waits instead of becoming a second active).
Both these settings are applied by `scripts/reset-artemis-pair.ps1`, which also rebuilds the pair (a killed live
broker does not rejoin by itself; restoring redundancy is a rebuild, 2–3 min).

A failover is detected by the clients through the tuned `connectionTTL=8000` / `clientFailureCheckPeriod=2000`:
the backup activates ~1.5 s after the crash (quorum vote, then `Server is now active`), and messaging works again in
**13.4 s ± 4.3 s** (5 runs). In 4 of 5 runs the interrupted task completed on attempt 1; in run 5 it was LOST once and
completed on attempt 2 — exactly the designed recovery path.

The pair has **no quorum** (Artemis logs `ignoring quorum vote as max cluster size is 1`). A network partition could
therefore produce two active brokers. This is a documented limitation of a two-node pair without a third witness.

## 9. Linux administration deliverables and the metrics comparison

The VM `w3` (Ubuntu 24.04, 2 vCPU / 3 GB) is where the administration work lives; `scripts/install-worker.sh`
installs everything reproducibly and `deploy/linux/README.md` documents the steps.

| Area | What was done |
|---|---|
| Users | system user `agent` runs the worker; `taskrunner` (nologin) runs tasks. The agent may `sudo` as `taskrunner` **only** through `/usr/bin/timeout` and `/usr/bin/prlimit` (sudoers file validated with `visudo -cf`). |
| Task area | `tmpfs` 256 MB on `/var/lib/marketplace/tasks` with `nosuid,nodev,noexec`; owner `agent` mode 0750 plus an ACL so `taskrunner` can write and the agent can always read/delete output. Mounted at boot from `/etc/fstab`; permissions re-applied by `ExecStartPre=+` (`prepare-task-dir.sh`). |
| Resource limits | systemd unit: `MemoryMax` = offer + 256 MB (agent JVM), `CPUQuota` = (offer + 250 m)/10 %; per-task `timeout -k 3` for wall clock and `prlimit` for CPU seconds, processes, open files and file size. |
| Process isolation | tasks run as `taskrunner` as separate JVMs (`-Xmx`, `ExitOnOutOfMemoryError`); observed process chain in `docs/evidence/13-sandbox-process-chain.txt`: `agent → sudo → timeout → prlimit → java`. No task can read another task's directory (0750 + tmpfs). |
| Housekeeping | `marketplace-cleanup.timer` every 10 min removes task directories older than 120 min (safety net for crashed tasks); logrotate for `/var/log/marketplace`; agent unit restarts and healthcheck (`healthcheck.sh`, worker-token authenticated). |
| Firewall | `ufw` default deny in/out; inbound SSH only from the admin CIDR; outbound only broker (61616/61617), API (8080/8081), DNS, DHCP, NTP (and 80/443 with `--allow-web` for apt). `--ha-node` additionally opens the standby service ports. A wrong `--admin-cidr` is refused at start (lockout guard). |
| SSH | `harden-ssh.sh`: password auth off, no root login, pubkey only, `MaxAuthTries 3`; refuses to run unless an authorized key exists; validates with `sshd -t` and rolls back on error. Evidence of password login refused: `docs/evidence/11-ssh-password-refused.txt`. |

**cgroup v2 vs host metrics.** The worker reports its own cgroup, not the host:

| Sample | cgroup (this worker) | host (whole machine) |
|---|---|---|
| Docker `w1`, idle (`docs/evidence/12-metrics-container-w1.txt`) | 54 m CPU, 113 MB / 1280 MB, 27 processes | 2 % of 1 core, 5139 MB of 7612 MB shared with everything |
| VM `w3` under load (`docs/evidence/14-metrics-w3-under-load.txt`) | 285 m CPU, 370 MB / 1792 MB, 44 processes | 4 % of 2 cores, 780 MB of 3915 MB, loadavg 0.06 |

Host metrics would be meaningless for accounting (they include the host's own workload and every other container);
the cgroup numbers are per-worker and are what the dashboard and the offers are compared against.

## 10. Security

- **User authentication**: `POST /api/auth/login` issues an HS256 JWT (8 h lifetime) with the role and department.
  All user endpoints require `Authorization: Bearer <token>`; a `JwtAuthFilter` runs after the standby filter, so a
  standby answers `503` before any token is examined. Roles: `ADMIN` (policy switch), `USER` (tasks, read).
- **Worker channel**: `/api/tasks/{id}/input` and `POST /api/tasks/{id}/result` use the shared worker token
  `X-Worker-Token`, compared in constant time (`MessageDigest.isEqual`). The same token lets a worker node's
  healthcheck read `GET /api/workers` without a user account.
- **Network isolation**: workers cannot reach the database at all; the dashboard cannot reach the broker; only the
  published ports are visible from outside Docker. On the VM, `ufw` denies everything except the explicit list.
- **Input handling**: file sizes limited (100 MB multipart), task parameters parsed defensively, task output streamed
  line by line and capped in the failure message; no shell interpolation of task names or parameters (the sandbox
  command is built from fixed binaries and numeric limits).
- Dev defaults (passwords equal usernames, `dev-only-jwt-secret`, `shared-secret` worker token) are documented as
  dev-only in `application.properties` and `contracts.md`; production would set environment variables.

## 11. Evaluation

### 11.1 Scheduling policy comparison

Method: `deploy/examples/run-experiment.ps1` runs, for each policy, 5 runs of an identical seeded workload (30 mixed
tasks: STRESS, PRIME_COMPUTE, CSV_STATS, FILE_COMPRESS; 200–1500 m CPU, 128–1536 MB; priorities 1–3; 2 tasks of
5000 MB that can never fit and must be `REJECTED`). Between runs it switches the policy, waits for the cluster to be
idle, submits, waits for every task to reach a terminal state, and reads back tasks and events.

Metrics per run: makespan (first submit → last finish), mean queue wait (submit → start), load imbalance (standard
deviation of busy seconds per ONLINE worker), average scheduling latency (from the scheduler `DECISION` events),
and the outcome counts. Raw rows: `docs/evidence/experiment-runs.csv`; summary: `docs/evidence/experiment-summary.csv`;
charts: `docs/evidence/experiment-charts.html`.

Results (mean ± sample standard deviation over 5 runs per policy; same 30-task workload every time):

| Policy | Makespan (s) | Mean queue wait (s) | Load spread (busy-s, sd) | Scheduling latency (s) |
|---|---|---|---|---|
| ROUND_ROBIN | 19.89 ± 2.86 | 5.01 ± 0.26 | 15.80 ± 2.74 | 4.99 ± 0.26 |
| LEAST_LOADED | 19.60 ± 2.55 | 4.93 ± 0.27 | 15.63 ± 2.52 | 4.91 ± 0.27 |
| BEST_FIT | 17.98 ± 2.07 | 5.09 ± 0.04 | 13.93 ± 2.28 | 5.07 ± 0.04 |

Outcome counts were identical in all 15 runs: **28 COMPLETED, 2 REJECTED** (the two 5000 MB tasks), **0 FAILED,
0 LOST, 0 retried** — the policies change *where* tasks run, not *whether* they run.

Reading the numbers:

- **BEST_FIT wins on makespan** (≈ 10 % better than round-robin) and has the lowest load spread: packing tasks onto
  the workers where they leave the least waste keeps capacity from being stranded and shortens the tail. The gain is
  small compared to the spread (sd ≈ 2 s at n = 5, one shared host), so treat it as a consistent trend rather than a
  statistically strong result.
- **LEAST_LOADED ≈ ROUND_ROBIN here** because the workload arrives as a burst: 30 tasks hit 6 slots at once, so the
  first placements saturate the slots and the balancing signal has little room to matter. Its advantage should grow
  with tasks arriving over time, which this experiment does not model.
- **Queue wait is ~5 s for every policy**, dominated by the submission burst, not by the policy. The scheduling
  latency column tracks it because the `DECISION` event is written when the scheduler places the task and the worker
  starts it almost immediately (the two events are ~0.02 s apart in a typical run).
- Makespans are bimodal (~17 s or ~22 s) in every policy, which is what the larger sds reflect: runs containing the
  heaviest CPU task early in the shuffle wait on one long task at the end; the alternative ordering hides it in
  parallel work. The seeded workload is identical across policies, so the comparison is fair.

Full per-run rows: `docs/evidence/experiment-runs.csv` (15 rows); the same numbers grouped by policy:
`experiment-summary.csv`; bar charts with sd whiskers: `experiment-charts.html`.

### 11.2 Failover times

| Scenario | Runs | Measured | Notes |
|---|---|---|---|
| Coordinator takeover, crash (`docker kill`) | 3 | 6.3, 6.1, 7.9 s | 6.8 s ± 1.0 s; term increments; task on attempt 1 |
| Coordinator takeover, clean stop | 2 | 2.1, 2.0 s | container exits at once, lease wait dominates |
| Coordinator, all 5 | 5 | mean 4.9 s, sample sd 2.7 s | `docs/evidence/20-*, 21-*` |
| DB promotion after crash | 5 | 1.9, 2.0, 1.4, 1.4, 1.6 s → 1.7 ± 0.3 s | `22-db-failover-run*.txt`, `run0` 1.7 s |
| DB API answering again | 5 | 3.5, 4.7, 3.3, 3.3, 3.5 s → 3.7 ± 0.6 s | task completed on attempt 1, no LOST |
| DB automatic watch mode | 1 | 3 failed checks at 11:30:37/40/42, promote 3.0 s later | `23-db-failover-auto.txt` |
| DB hung node (paused) | 1 | fence, then promote in 0.3 s | `23-db-failover-fencing.txt` |
| Broker failover, messaging works again | 5 | 18.3, 10.6, 10.4, 9.8, 17.7 s → 13.4 ± 4.3 s | 4/5 task attempt 1; run 5 attempt 2, 1 LOST |

The broker numbers are the payoff of the connection-TTL tuning: with the default 60 s TTL the first measured run
needed 57.8 s to notice the dead broker; with `connectionTTL=8000` the same crash costs about 13 s end to end,
including the ~1.5 s backup activation and reconnection of every client. The two slow runs (18.3 s, 17.7 s) are the
ones where the worker's `connectionTTL` window expired late.

## 12. Limitations (honest list)

1. **One host.** Both coordinators, both databases, both brokers, the Docker workers and the VM's infrastructure all
   depend on this laptop. A host crash stops the whole system. The VM is genuinely separate, but its hypervisor is
   the same machine.
2. **Asynchronous PostgreSQL replication.** The last commits before a crash can be lost; the plan originally said
   synchronous. The coordinator compensates with worker re-registration (`runningAttempts`) and idempotent handlers,
   and the price of the change is paid in potential credit/task-event loss, not in task correctness.
3. **No broker quorum.** Two nodes cannot form a quorum (`max cluster size is 1`); a partition could create two
   active brokers. Mitigations used: `check-for-active-server`, fixed IPs, `ha=true` for in-cluster clients, and the
   documented rule to start the live broker first after a full cold start.
4. **Broker rejoin.** A killed live broker does not come back as a backup automatically; redundancy is restored by
   rebuilding the pair (`reset-artemis-pair.ps1`, 2–3 min). The failover is fast; the repair is not automatic.
5. **No worker outbox.** Events produced while the broker is down can be lost after bounded retries (section 6);
   recovery then relies on OFFLINE detection and LOST retry. The failover logs show this happening.
6. **Shared file volume.** Both coordinators mount the same Docker volume for input/result files. That works because
   both run on one Docker host; a standby on another machine would need the files in PostgreSQL or object storage.
7. **Indicative timings.** The three Docker workers share one host's CPU, so the experiment measures scheduling
   behaviour under contention, not absolute performance. The VM run is the one true separate-node sample.
8. **Dev credentials.** Passwords equal usernames and the JWT secret is a dev default; documented, not deployed.
9. **Not measured:** packet loss, large input files near the 100 MB limit, hundreds of concurrent tasks. The code
   has the mechanisms (backpressure via slots and TTL heartbeats) but no evidence at scale.

## 13. Conclusion

The system delivers what the marketplace concept promises, and survives the failures it was asked to survive:
coordinators fail over in ~5 s through a leased, term-fenced leader with fail-stop semantics; the database pair
fails over in under 4 s with explicit fencing that makes split-brain impossible for PostgreSQL; the broker pair
recovers in ~13 s once client failure detection is tuned, and interrupted tasks are recovered by the LOST/retry path.
Scheduling is policy-driven (round-robin, least-loaded, best-fit) with locality, aging and an auditable decision log;
the policy experiment shows the trade-offs on a seeded identical workload. The Linux administration part is real:
separate users for the agent and the tasks, a restricted sudoers rule, a tmpfs task area with ACLs, systemd resource
limits, kernel per-task limits, a default-deny firewall and key-only SSH — all exercised on a real Ubuntu VM, with
cgroup-based accounting that reports the worker's own usage instead of the host's.

The limitations are structural, not hidden: one host, asynchronous replication, no broker quorum, a manual broker
repair, and no worker outbox. Each one is documented where it shows up, and each has a design reason and a recovery
path. That is the state the project is handed over in.
