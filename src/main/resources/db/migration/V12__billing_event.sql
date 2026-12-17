-- Phase 12: raw RevenueCat webhook bodies. The event id is the primary key so a redelivery is a no-op.
-- The row is the audit trail. The customer's plan still comes from a REST API v2 re-read, not from this payload.
-- A MANUAL entitlement is left untouched by that re-read (the guard is in the upsert, not a trigger,
-- so the dev route can still overwrite a RevenueCat row on purpose).
CREATE TABLE billing_event (
    id              text        PRIMARY KEY,
    type            text        NOT NULL,
    app_user_id     text,
    environment     text,
    payload         jsonb       NOT NULL,
    received_at     timestamptz NOT NULL DEFAULT now(),
    processed_at    timestamptz,
    status          text        NOT NULL DEFAULT 'PENDING'
                    CHECK (status IN ('PENDING', 'PROCESSING', 'PROCESSED', 'FAILED', 'IGNORED')),
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    detail          text,
    last_error      text,
    next_attempt_at timestamptz,
    locked_at       timestamptz
);

-- Due retries and rows left PENDING after a crash. PROCESSING rows older than the stale lock are claimed again.
CREATE INDEX billing_event_due_idx
    ON billing_event (received_at)
    WHERE status IN ('PENDING', 'FAILED', 'PROCESSING');
