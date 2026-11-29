ALTER TABLE knowledge_document
    DROP CONSTRAINT knowledge_document_status_check,
    DROP CONSTRAINT ck_knowledge_document_error,
    ADD COLUMN processing_version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_knowledge_document_processing_version CHECK (processing_version >= 0),
    ADD CONSTRAINT ck_knowledge_document_status CHECK (status IN ('PROCESSING', 'READY', 'FAILED', 'DISABLED')),
    ADD CONSTRAINT ck_knowledge_document_error CHECK (
        status = 'DISABLED' OR (status = 'FAILED') = (error_message IS NOT NULL)
    );

CREATE INDEX idx_knowledge_document_created ON knowledge_document (created_at DESC, id DESC);
