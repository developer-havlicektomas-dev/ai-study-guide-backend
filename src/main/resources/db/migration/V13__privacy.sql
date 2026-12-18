-- Phase 14: last activity for retention, and a cost ledger that can outlive the account.
--
-- Deleting an account must not drop the dollars already spent: the global daily cap sums every
-- llm_usage row. The user id is cleared instead (no email, no firebase uid). job_id is cleared
-- in the same delete so the row does not point at a job that is about to disappear.
-- A missing user id is the anonymised aggregate. Per-user monthly sums ignore those rows.

ALTER TABLE app_user
    ADD COLUMN last_active_at timestamptz NOT NULL DEFAULT now();

UPDATE app_user SET last_active_at = created_at;

COMMENT ON COLUMN app_user.last_active_at IS
    'Last time the API saw this user. Updated at most once per UTC day. Inactive-account retention reads it. The default of 12 months is not a legal decision; confirm it before launch.';

CREATE INDEX app_user_last_active_idx ON app_user (last_active_at) WHERE deleted_at IS NULL;

ALTER TABLE llm_usage DROP CONSTRAINT llm_usage_user_id_fkey;

ALTER TABLE llm_usage ALTER COLUMN user_id DROP NOT NULL;

ALTER TABLE llm_usage
    ADD CONSTRAINT llm_usage_user_id_fkey
        FOREIGN KEY (user_id) REFERENCES app_user (id) ON DELETE SET NULL;

COMMENT ON COLUMN llm_usage.user_id IS
    'Null after the account is deleted. The cost stays so the global daily cap still counts it.';
