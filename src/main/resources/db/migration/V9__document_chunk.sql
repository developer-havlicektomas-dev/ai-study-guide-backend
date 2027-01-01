-- Phase 9: one row per chunk of a stored page, with a cosine embedding.
--
-- Deleting a document_page (the API soft-delete path) or the document row (hard delete) removes the
-- vectors. user_id is stored on the row so every search can filter it in SQL.
--
-- EMBED has been a legal llm_usage.operation since V2. The price is $0.02 per 1M input tokens
-- (text-embedding-3-small). Re-assert the check so this migration names the operation the embed job books.

DO $$
DECLARE
    constraint_name text;
BEGIN
    SELECT con.conname INTO constraint_name
    FROM pg_constraint con
    JOIN pg_class rel ON rel.oid = con.conrelid
    JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
    JOIN pg_attribute att ON att.attrelid = rel.oid AND att.attnum = ANY (con.conkey)
    WHERE nsp.nspname = 'public'
      AND rel.relname = 'llm_usage'
      AND att.attname = 'operation'
      AND con.contype = 'c';
    IF constraint_name IS NOT NULL THEN
        EXECUTE format('ALTER TABLE llm_usage DROP CONSTRAINT %I', constraint_name);
    END IF;
END $$;

ALTER TABLE llm_usage
    ADD CONSTRAINT llm_usage_operation_check
    CHECK (operation IN ('OCR', 'GENERATE', 'GRADE', 'ASK', 'EMBED', 'EXPLAIN'));

CREATE TABLE document_chunk (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id      uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    document_id  uuid        NOT NULL REFERENCES document (id) ON DELETE CASCADE,
    page_id      uuid        NOT NULL REFERENCES document_page (id) ON DELETE CASCADE,
    page_no      integer     NOT NULL CHECK (page_no >= 1),
    start_offset integer     NOT NULL CHECK (start_offset >= 0),
    end_offset   integer     NOT NULL CHECK (end_offset > start_offset),
    content      text        NOT NULL CHECK (length(content) > 0),
    embedding    vector(1536) NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX document_chunk_user_document_idx ON document_chunk (user_id, document_id);

-- Cosine distance operator <=>. Queries always also filter user_id; the index serves the order by.
CREATE INDEX document_chunk_embedding_hnsw
    ON document_chunk
    USING hnsw (embedding vector_cosine_ops);
