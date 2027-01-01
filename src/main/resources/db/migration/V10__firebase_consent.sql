-- Phase 10: explicit "I am 15 or older" flag. No date of birth is stored.
-- firebase_uid (unique), email, age_confirmed_at, terms_version, privacy_version and consented_at
-- already exist on app_user (V1). This only adds the boolean those columns were waiting for.
ALTER TABLE app_user
    ADD COLUMN age_confirmed_15_plus boolean NOT NULL DEFAULT false;

UPDATE app_user
SET age_confirmed_15_plus = true
WHERE age_confirmed_at IS NOT NULL;

ALTER TABLE app_user
    ADD CONSTRAINT app_user_age_confirmed_ck
        CHECK (age_confirmed_15_plus = false OR age_confirmed_at IS NOT NULL);

COMMENT ON COLUMN app_user.age_confirmed_15_plus IS
    'True after the caller confirms they are 15 or older. The date of birth is not stored.';
