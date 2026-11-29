-- 旧文档保持 NULL，不从数据库或磁盘回填原文件哈希。
ALTER TABLE knowledge_document
    ADD COLUMN content_sha256 VARCHAR(64),
    ADD CONSTRAINT ck_knowledge_document_content_sha256 CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT uk_knowledge_document_content_sha256 UNIQUE (content_sha256);
