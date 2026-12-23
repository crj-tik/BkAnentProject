-- 受管首启补登记原 20260929 契约。存在的来源列与行保持不变。
-- 缺列且已有历史时不以默认值推断历史来源；不执行 DDL，交由受管后置检查阻止继续。
SET @marketing_source_ddl = IF(
    NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
        AND TABLE_NAME='marketing_content' AND COLUMN_NAME='source')
    AND NOT EXISTS (SELECT 1 FROM marketing_content LIMIT 1),
    'ALTER TABLE marketing_content ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT ''manual'' COMMENT ''内容来源: manual/llm'' AFTER copywriting',
    'SELECT 1'
);
PREPARE marketing_source_stmt FROM @marketing_source_ddl;
EXECUTE marketing_source_stmt;
DEALLOCATE PREPARE marketing_source_stmt;
