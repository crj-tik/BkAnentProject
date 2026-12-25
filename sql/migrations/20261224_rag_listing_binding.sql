-- 仅为独立房源实例留存模型条件及实际向量摘要。禁止根据现有数据推断或回填旧模型。
USE bk_rag;
SET @binding_ddl = IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_rag'
        AND table_name='rag_document_state' AND column_name IN ('listing_binding_sha256','listing_vector_sha256')) = 0,
    'ALTER TABLE rag_document_state ADD COLUMN listing_binding_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL, ADD COLUMN listing_vector_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL',
    'SELECT 1');
PREPARE binding_statement FROM @binding_ddl;
EXECUTE binding_statement;
DEALLOCATE PREPARE binding_statement;
