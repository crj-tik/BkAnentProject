-- 在同一事务里核对七项基数，确认没有产生待外发事件。
INSERT INTO t05_guard SELECT
    (SELECT COUNT(*) FROM memory_conversation WHERE context_id=@ctx)=@expected
    AND (SELECT COUNT(*) FROM memory_message WHERE context_id=@ctx)=@expected
    AND (SELECT COUNT(*) FROM memory_preference_block WHERE block_id=@id)=@expected
    AND (SELECT COUNT(*) FROM memory_preference_transition WHERE block_id=@id)=@expected
    AND (SELECT COUNT(*) FROM memory_preference_revision WHERE block_id=@id)=@expected
    AND (SELECT COUNT(*) FROM memory_source_dependency WHERE target_context_id=@ctx OR source_context_id=@ctx)=@expected
    AND (SELECT COUNT(*) FROM memory_rag_projection WHERE space_id=@space AND document_id=@doc)=@expected
    AND NOT EXISTS(SELECT 1 FROM memory_rag_outbox WHERE space_id=@space AND document_id=@doc);
COMMIT;
SELECT 1;
