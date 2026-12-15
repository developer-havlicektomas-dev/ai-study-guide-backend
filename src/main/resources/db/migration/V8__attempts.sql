-- Phase 8: a student attempt over a ready study set, plus one row per question.
--
-- questions is the quiz the student was shown (ids, stems, options, and the answer key).
-- The key stays in this column until the attempt is GRADED; the API hides it until then.
-- idempotency_key makes a repeated finish return the original result. NULL keys stay distinct.
--
-- Free-text grading is llm_usage.operation GRADE, which V2 added and V7 kept. No new ledger value.

CREATE TABLE quiz_attempt (
    id               uuid PRIMARY KEY,
    user_id          uuid           NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    study_set_id     uuid           NOT NULL REFERENCES study_set (id) ON DELETE CASCADE,
    status           text           NOT NULL CHECK (status IN ('IN_PROGRESS', 'GRADING', 'GRADED', 'FAILED')),
    score            numeric(12, 4) CHECK (score IS NULL OR score >= 0),
    max_score        numeric(12, 4) NOT NULL CHECK (max_score >= 0),
    questions        jsonb          NOT NULL,
    started_at       timestamptz    NOT NULL DEFAULT now(),
    finished_at      timestamptz,
    graded_at        timestamptz,
    job_id           uuid           REFERENCES job (id) ON DELETE SET NULL,
    idempotency_key  text,
    CONSTRAINT quiz_attempt_user_idempotency_uq UNIQUE (user_id, idempotency_key)
);

CREATE INDEX quiz_attempt_user_idx ON quiz_attempt (user_id, started_at DESC);
CREATE INDEX quiz_attempt_study_set_idx ON quiz_attempt (study_set_id);
CREATE INDEX quiz_attempt_job_idx ON quiz_attempt (job_id);

CREATE TABLE attempt_answer (
    id           uuid PRIMARY KEY,
    attempt_id   uuid           NOT NULL REFERENCES quiz_attempt (id) ON DELETE CASCADE,
    question_id  uuid           NOT NULL,
    response     jsonb,
    score        numeric(12, 4) CHECK (score IS NULL OR (score >= 0 AND score <= 1)),
    verdict      text           CHECK (verdict IS NULL OR verdict IN ('CORRECT', 'PARTIALLY_CORRECT', 'INCORRECT')),
    feedback     jsonb,
    graded_by    text           CHECK (graded_by IS NULL OR graded_by IN ('DETERMINISTIC', 'LLM')),
    CONSTRAINT attempt_answer_attempt_question_uq UNIQUE (attempt_id, question_id)
);

CREATE INDEX attempt_answer_attempt_idx ON attempt_answer (attempt_id);
