-- Phase 5: OCR fills language and legibility on the pages it reads.
-- document.language and document.subject already exist; the extract job sets them from the OCR result.
-- A poor page is also a `warning` job event, so the SSE stream can say so before the job succeeds.

ALTER TABLE document_page
    ADD COLUMN language text;

ALTER TABLE document_page
    ADD CONSTRAINT document_page_language_chk
        CHECK (language IS NULL OR language IN ('en', 'cs', 'other'));

ALTER TABLE document_page
    ADD CONSTRAINT document_page_legibility_chk
        CHECK (legibility IS NULL OR legibility IN ('good', 'partial', 'poor'));

-- The Phase 3 check was inlined, so its name is whatever Postgres generated. Drop that one check
-- and put the warning type on a constraint we own.
DO $$
DECLARE
    cname text;
BEGIN
    SELECT con.conname INTO cname
    FROM pg_constraint con
    WHERE con.conrelid = 'job_event'::regclass
      AND con.contype = 'c'
      AND pg_get_constraintdef(con.oid) ILIKE '%queued%';
    IF cname IS NOT NULL THEN
        EXECUTE format('ALTER TABLE job_event DROP CONSTRAINT %I', cname);
    END IF;
END $$;

ALTER TABLE job_event
    ADD CONSTRAINT job_event_type_check
        CHECK (type IN (
            'queued', 'started', 'progress', 'retry', 'warning', 'succeeded', 'failed', 'cancelled'
        ));
