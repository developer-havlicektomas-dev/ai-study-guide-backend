-- Phase 1: users and (dev/CI) API keys. Firebase auth, consent and entitlements are filled in later phases.
-- pgvector is needed from Phase 9 on; enabling it here proves the database has it (needs superuser or a managed
-- Postgres where it is pre-enabled; a no-op if the extension already exists).
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE app_user (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    firebase_uid       text UNIQUE,
    email              text,
    preferred_language text        NOT NULL DEFAULT 'en' CHECK (preferred_language IN ('en', 'cs')),
    age_confirmed_at   timestamptz,
    terms_version      text,
    privacy_version    text,
    consented_at       timestamptz,
    created_at         timestamptz NOT NULL DEFAULT now(),
    deleted_at         timestamptz
);

-- Only the SHA-256 of a key is stored (32 bytes); the key itself is never persisted.
CREATE TABLE api_key (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id    uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    key_hash   bytea       NOT NULL UNIQUE CHECK (octet_length(key_hash) = 32),
    label      text,
    created_at timestamptz NOT NULL DEFAULT now(),
    revoked_at timestamptz
);

CREATE INDEX api_key_user_id_idx ON api_key (user_id);
