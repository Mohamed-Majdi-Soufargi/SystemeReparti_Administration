-- Distributed Resource Marketplace: schema v0.1 (matches docs/contracts.md section 7)
-- Units: CPU in millicores, memory in MB.

CREATE TABLE departments (
    id             BIGSERIAL PRIMARY KEY,
    name           VARCHAR(64) NOT NULL UNIQUE,
    credit_balance INT NOT NULL DEFAULT 0
);

CREATE TABLE users (
    id            BIGSERIAL PRIMARY KEY,
    username      VARCHAR(64) NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(16) NOT NULL CHECK (role IN ('ADMIN', 'USER')),
    department_id BIGINT NOT NULL REFERENCES departments(id)
);

CREATE TABLE workers (
    id             BIGSERIAL PRIMARY KEY,
    name           VARCHAR(64) NOT NULL UNIQUE,   -- w0, w1, ... (this is the workerId in messages)
    department_id  BIGINT NOT NULL REFERENCES departments(id),
    hostname       VARCHAR(128),
    status         VARCHAR(16) NOT NULL DEFAULT 'OFFLINE'
                   CHECK (status IN ('ONLINE', 'SUSPECT', 'OFFLINE', 'DEGRADED')),
    offer_cpu_m    INT NOT NULL CHECK (offer_cpu_m > 0),
    offer_mem_mb   INT NOT NULL CHECK (offer_mem_mb > 0),
    max_tasks      INT NOT NULL CHECK (max_tasks > 0),
    last_heartbeat TIMESTAMPTZ
);

CREATE TABLE tasks (
    id            BIGSERIAL PRIMARY KEY,
    user_id       BIGINT NOT NULL REFERENCES users(id),
    department_id BIGINT NOT NULL REFERENCES departments(id),
    worker_id     BIGINT REFERENCES workers(id),
    name          VARCHAR(128) NOT NULL,
    type          VARCHAR(32) NOT NULL
                  CHECK (type IN ('CSV_STATS', 'FILE_COMPRESS', 'PRIME_COMPUTE', 'STRESS')),
    status        VARCHAR(16) NOT NULL DEFAULT 'SUBMITTED'
                  CHECK (status IN ('SUBMITTED', 'PENDING', 'SCHEDULED', 'RUNNING', 'COMPLETED',
                                    'FAILED', 'LOST', 'REJECTED', 'CANCELLED')),
    req_cpu_m     INT NOT NULL CHECK (req_cpu_m > 0),
    req_mem_mb    INT NOT NULL CHECK (req_mem_mb > 0),
    priority      INT NOT NULL DEFAULT 2 CHECK (priority BETWEEN 1 AND 3),
    timeout_sec   INT NOT NULL CHECK (timeout_sec > 0),
    attempt       INT NOT NULL DEFAULT 0,
    max_retries   INT NOT NULL DEFAULT 1 CHECK (max_retries >= 0),
    parameters    JSONB,                           -- workload parameters (seconds, memMb, ...)
    input_file    BIGINT,
    result_file   BIGINT,
    submitted_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at    TIMESTAMPTZ,
    finished_at   TIMESTAMPTZ
);
CREATE INDEX idx_tasks_status ON tasks(status);
CREATE INDEX idx_tasks_worker_status ON tasks(worker_id, status);
CREATE INDEX idx_tasks_department ON tasks(department_id);

CREATE TABLE task_events (
    id         BIGSERIAL PRIMARY KEY,
    task_id    BIGINT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    attempt    INT NOT NULL DEFAULT 0,
    term       BIGINT NOT NULL DEFAULT 0,
    event_type VARCHAR(32) NOT NULL,               -- state changes, DECISION, ...
    message    TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_task_events_task ON task_events(task_id, id);

CREATE TABLE metrics (
    id           BIGSERIAL PRIMARY KEY,
    worker_id    BIGINT NOT NULL REFERENCES workers(id) ON DELETE CASCADE,
    cpu_used_m   INT NOT NULL,
    mem_used_mb  INT NOT NULL,
    disk_used_mb INT NOT NULL,
    collected_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_metrics_worker_time ON metrics(worker_id, collected_at);  -- purged after 24 h

CREATE TABLE files (
    id      BIGSERIAL PRIMARY KEY,
    task_id BIGINT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    kind    VARCHAR(8) NOT NULL CHECK (kind IN ('INPUT', 'RESULT')),
    path    TEXT NOT NULL,
    size    BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE credit_ledger (                       -- stretch goal
    id              BIGSERIAL PRIMARY KEY,
    task_id         BIGINT NOT NULL REFERENCES tasks(id),
    from_department BIGINT NOT NULL REFERENCES departments(id),
    to_department   BIGINT NOT NULL REFERENCES departments(id),
    amount          INT NOT NULL
);

CREATE TABLE leader_lease (                        -- single row, name = 'coordinator'
    name       VARCHAR(32) PRIMARY KEY,
    holder     VARCHAR(64),
    term       BIGINT NOT NULL DEFAULT 0,
    expires_at TIMESTAMPTZ NOT NULL DEFAULT to_timestamp(0)
);
INSERT INTO leader_lease(name, holder, term) VALUES ('coordinator', NULL, 0);

-- Seed data for dev. password_hash is a placeholder: the coordinator replaces it with BCrypt at startup (day 3+).
INSERT INTO departments(name) VALUES ('A'), ('B'), ('C');
INSERT INTO users(username, password_hash, role, department_id) VALUES
    ('admin',  'CHANGE_ME', 'ADMIN', (SELECT id FROM departments WHERE name = 'A')),
    ('alice',  'CHANGE_ME', 'USER',  (SELECT id FROM departments WHERE name = 'A')),
    ('bob',    'CHANGE_ME', 'USER',  (SELECT id FROM departments WHERE name = 'B')),
    ('carol',  'CHANGE_ME', 'USER',  (SELECT id FROM departments WHERE name = 'C'));
