ALTER TABLE knowledge_document
    ADD COLUMN customer_published_version BIGINT,
    ADD CONSTRAINT ck_knowledge_document_customer_publication CHECK (
        customer_published_version IS NULL
        OR (status = 'READY' AND customer_published_version = processing_version)
    );

COMMENT ON COLUMN knowledge_document.customer_published_version IS '向客户发布的已审核处理版本；NULL 表示仅内部可见';
