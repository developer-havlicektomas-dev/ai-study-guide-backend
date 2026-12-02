-- Phase 3: background jobs, plus the ordered event log the SSE stream replays.
--
-- job_event exists so a client can resume with Last-Event-ID. The job row only keeps the latest
-- progress, which would drop earlier messages ("extracting 2/3"). The stream polls this table;
-- Postgres LISTEN/NOTIFY is not required. Events cascade-delete with the job.
--
-- finally_ran_at makes onFinally run once. The transition to SUCCEEDED, FAILED or CANCELLED leaves
-- it null; the first transaction to set it runs the hooks. A crash in between leaves the row for
-- the housekeeping sweep. Hooks must tolerate a retry if the process dies after the timestamp is
-- set and before they return (that window is the row lock, not a second successful run).

CREATE TABLE job (
    id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    type                text        NOT NULL CHECK (type IN (
                            'EXTRACT_DOCUMENT', 'EMBED_DOCUMENT', 'GENERATE_STUDY_SET', 'GRADE_ATTEMPT', 'DEV_DUMMY')),
    status              text        NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    payload             jsonb       NOT NULL DEFAULT '{}'::jsonb,
    result              jsonb,
    progress            integer     NOT NULL DEFAULT 0 CHECK (progress BETWEEN 0 AND 100),
    progress_message    text,
    attempts            integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    max_attempts        integer     NOT NULL DEFAULT 3 CHECK (max_attempts >= 1),
    run_after           timestamptz NOT NULL DEFAULT now(),
    locked_by           text,
    locked_at           timestamptz,
    idempotency_key     text,
    error               jsonb,
    cancel_requested_at timestamptz,
    created_at          timestamptz NOT NULL DEFAULT now(),
    started_at          timestamptz,
    finished_at         timestamptz,
    finally_ran_at      timestamptz,
    -- NULL keys stay distinct (Postgres default), so jobs without a key never collide.
    CONSTRAINT job_user_idempotency_uq UNIQUE (user_id, idempotency_key)
);

-- Claim query: QUEUED rows that are due, oldest first. (status, run_after) is the leading pair.
CREATE INDEX job_claim_idx ON job (status, run_after, created_at);

-- Stuck-lock sweep: RUNNING rows whose lock is older than the timeout.
CREATE INDEX job_running_locked_at_idx ON job (locked_at) WHERE status = 'RUNNING';

-- Housekeeping: terminal rows whose onFinally hook has not run.
CREATE INDEX job_finally_pending_idx ON job (finished_at)
    WHERE finally_ran_at IS NULL AND status IN ('SUCCEEDED', 'FAILED', 'CANCELLED');

CREATE TABLE job_event (
    job_id     uuid        NOT NULL REFERENCES job (id) ON DELETE CASCADE,
    seq        bigint      NOT NULL CHECK (seq > 0),
    type       text        NOT NULL CHECK (type IN (
                   'queued', 'started', 'progress', 'retry', 'succeeded', 'failed', 'cancelled')),
    progress   integer     CHECK (progress IS NULL OR progress BETWEEN 0 AND 100),
    message    text,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (job_id, seq)
);

-- V2 left llm_usage.job_id without a target. Drop values that cannot point at a job (none on a
-- fresh database; a dirty local DB may have them) and keep the ledger row when the job goes away.
UPDATE llm_usage
SET job_id = NULL
WHERE job_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM job WHERE job.id = llm_usage.job_id);

ALTER TABLE llm_usage
    ADD CONSTRAINT llm_usage_job_id_fkey
        FOREIGN KEY (job_id) REFERENCES job (id) ON DELETE SET NULL;
