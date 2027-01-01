-- Phase 11: who is on which plan, and how many daily slots they have already taken.
-- No row, an inactive row, or a row whose expires_at is in the past means FREE.
-- RevenueCat (Phase 12) writes source REVENUECAT; local testing writes MANUAL.
CREATE TABLE entitlement (
    user_id        uuid        PRIMARY KEY REFERENCES app_user (id) ON DELETE CASCADE,
    plan           text        NOT NULL CHECK (plan IN ('FREE', 'PRO')),
    source         text        NOT NULL CHECK (source IN ('MANUAL', 'REVENUECAT')),
    status         text        NOT NULL CHECK (status IN ('ACTIVE', 'INACTIVE')),
    store          text        CHECK (store IN ('APP_STORE', 'PLAY_STORE')),
    environment    text        CHECK (environment IN ('PRODUCTION', 'SANDBOX')),
    expires_at     timestamptz,
    rc_customer_id text,
    updated_at     timestamptz NOT NULL DEFAULT now()
);

-- One row per user, UTC day and counter. The take is one statement:
--   INSERT ... SELECT ... WHERE amount <= limit
--   ON CONFLICT DO UPDATE SET used = used + amount WHERE used + amount <= limit
--   RETURNING used
-- No returned row means the slot was not taken, including two transactions racing for the last one.
CREATE TABLE usage_daily (
    user_id   uuid    NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    usage_day date    NOT NULL,
    counter   text    NOT NULL CHECK (counter IN ('GENERATION', 'ASK', 'GRADE', 'PAGES')),
    used      integer NOT NULL CHECK (used >= 0),
    PRIMARY KEY (user_id, usage_day, counter)
);
