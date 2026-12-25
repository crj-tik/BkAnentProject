-- 部分安装或类型错误必须停止，不能给历史行赋默认模型版本。
SELECT COUNT(*) = 2 FROM information_schema.columns
WHERE table_schema='bk_rag' AND table_name='rag_document_state'
    AND column_name IN ('listing_binding_sha256','listing_vector_sha256')
    AND data_type='char' AND character_maximum_length=64 AND collation_name='ascii_bin'
    AND is_nullable='YES' AND column_default IS NULL AND extra='';
