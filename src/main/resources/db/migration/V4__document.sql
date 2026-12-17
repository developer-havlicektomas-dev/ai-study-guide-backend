-- Phase 4: a document is the text we keep, never the original file.
--
-- The upload lives in a private temp directory until EXTRACT_DOCUMENT finishes (success, failure or
-- cancel). onFinally deletes that directory and sets original_deleted_at. sha256, size_bytes and mime
-- describe the bytes the client sent. page text lives in document_page; a soft-deleted document drops
-- those rows so the text is gone, and the document row stays so the id does not get reused.

CREATE TABLE document (
    id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    title               text,
    source_kind         text        NOT NULL CHECK (source_kind IN ('IMAGE', 'PDF', 'TEXT')),
    status              text        NOT NULL CHECK (status IN ('RECEIVED', 'PROCESSING', 'READY', 'FAILED')),
    language            text        CHECK (language IS NULL OR language IN ('en', 'cs', 'other')),
    subject             text,
    page_count          integer     CHECK (page_count IS NULL OR page_count >= 0),
    mime                text        NOT NULL,
    size_bytes          bigint      NOT NULL CHECK (size_bytes >= 0),
    sha256              text        NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    original_deleted_at timestamptz,
    error               jsonb,
    created_at          timestamptz NOT NULL DEFAULT now(),
    deleted_at          timestamptz
);

-- Owner's list. Partial so a soft-deleted row does not sit in the index the API reads.
CREATE INDEX document_owner_idx ON document (user_id, created_at DESC) WHERE deleted_at IS NULL;

CREATE TABLE document_page (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    document_id uuid        NOT NULL REFERENCES document (id) ON DELETE CASCADE,
    page_no     integer     NOT NULL CHECK (page_no >= 1),
    text        text        NOT NULL,
    extraction  text        NOT NULL CHECK (extraction IN ('OCR', 'TEXT_LAYER', 'PASTED')),
    legibility  text,
    unreadable  jsonb,
    model       text,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT document_page_doc_no_uq UNIQUE (document_id, page_no)
);
