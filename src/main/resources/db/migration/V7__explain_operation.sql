-- Phase 7: a streamed explanation is its own ledger operation. Study-set jobs stay GENERATE.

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
