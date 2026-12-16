-- Phase 6: a study set is generated text plus the quotes that ground it.
--
-- preferred_language was NOT NULL DEFAULT 'en', and nothing can set it until a later profile
-- endpoint. That made the "default to the note's language" rule unreachable. NULL means unset.

ALTER TABLE app_user ALTER COLUMN preferred_language DROP DEFAULT;
ALTER TABLE app_user ALTER COLUMN preferred_language DROP NOT NULL;
UPDATE app_user SET preferred_language = NULL;

-- The V1 check (en|cs) stays. NULL passes a CHECK constraint, so an unset preference is allowed.

CREATE TABLE study_set (
    id               uuid PRIMARY KEY,
    user_id          uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    job_id           uuid        REFERENCES job (id) ON DELETE SET NULL,
    document_ids     uuid[]      NOT NULL CHECK (cardinality(document_ids) BETWEEN 1 AND 10),
    kinds            text[]      NOT NULL,
    options          jsonb       NOT NULL,
    status           text        NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'READY', 'FAILED')),
    content          jsonb,
    validation       jsonb,
    model            text,
    effort           text,
    language         text        NOT NULL CHECK (language IN ('en', 'cs')),
    language_source  text        NOT NULL CHECK (language_source IN ('request', 'user', 'note')),
    answer_type      text        CHECK (answer_type IS NULL OR answer_type IN ('grounded', 'partial', 'fallback')),
    error            jsonb,
    idempotency_key  text,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    finished_at      timestamptz,
    -- NULL keys stay distinct, so requests without a key never collide.
    CONSTRAINT study_set_user_idempotency_uq UNIQUE (user_id, idempotency_key)
);

CREATE INDEX study_set_user_idx ON study_set (user_id, created_at DESC);
CREATE INDEX study_set_job_idx ON study_set (job_id);
