-- Phase 2: one row per model call (success or failure). Cost is computed in the app
-- (input - cached) * input price + cached * cached price + output * output price.
-- Reasoning tokens are part of output_tokens and are stored only so the bill can be explained.
-- job_id stays nullable until the jobs table exists (later phase); no FK yet.
CREATE TABLE llm_usage (
    id                uuid           PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id           uuid           NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    job_id            uuid,
    operation         text           NOT NULL CHECK (operation IN ('OCR', 'GENERATE', 'GRADE', 'ASK', 'EMBED')),
    plan              text           NOT NULL CHECK (plan IN ('FREE', 'PRO')),
    model             text           NOT NULL,
    effort            text,
    input_tokens      integer        NOT NULL DEFAULT 0 CHECK (input_tokens >= 0),
    cached_tokens     integer        NOT NULL DEFAULT 0 CHECK (cached_tokens >= 0),
    output_tokens     integer        NOT NULL DEFAULT 0 CHECK (output_tokens >= 0),
    reasoning_tokens  integer        NOT NULL DEFAULT 0 CHECK (reasoning_tokens >= 0),
    cost_usd          numeric(12, 6) NOT NULL DEFAULT 0 CHECK (cost_usd >= 0),
    latency_ms        integer        NOT NULL CHECK (latency_ms >= 0),
    environment       text           NOT NULL CHECK (environment IN ('DEV', 'EVAL', 'PROD')),
    created_at        timestamptz    NOT NULL DEFAULT now()
);

CREATE INDEX llm_usage_user_id_created_at_idx ON llm_usage (user_id, created_at);
CREATE INDEX llm_usage_environment_created_at_idx ON llm_usage (environment, created_at);
