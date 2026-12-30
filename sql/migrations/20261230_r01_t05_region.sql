-- 仅供一次联调的来源、修订和私有投影。参数来自受管调用端的合成样本，禁止写入发件箱。
USE bk_memory;
SET @run=JSON_UNQUOTE(JSON_EXTRACT(@f,'$.run')), @ctx=JSON_UNQUOTE(JSON_EXTRACT(@f,'$.contextId')),
    @message=JSON_EXTRACT(@f,'$.message'), @dep=JSON_EXTRACT(@f,'$.source'), @block=JSON_EXTRACT(@f,'$.block'),
    @tr=JSON_EXTRACT(@f,'$.transition'), @pr=JSON_EXTRACT(@f,'$.projection');
SET @domain=JSON_UNQUOTE(JSON_EXTRACT(@message,'$.contextKey.domainId'));
SET @agent=CONCAT(@domain,'-agent');
-- 同一合成主体的第二个维度。先确认第一组来源仍存在，再允许写入。两组使用不同事件和会话。
SET @base=JSON_UNQUOTE(JSON_EXTRACT(@f,'$.base'));
SET @owner=CONCAT('t05-',@base), @cid=CONCAT('c-',@run), @msg=CONCAT('m-',@run), @e=CONCAT('e-',@run),
    @mid=JSON_UNQUOTE(JSON_EXTRACT(@message,'$.source.version.contentHash')),
    @id=JSON_UNQUOTE(JSON_EXTRACT(@block,'$.blockId')), @bh=JSON_UNQUOTE(JSON_EXTRACT(@block,'$.version.contentHash')),
    @tid=JSON_UNQUOTE(JSON_EXTRACT(@tr,'$.transitionId')), @ch=JSON_UNQUOTE(JSON_EXTRACT(@f,'$.candidateHash')),
    @th=JSON_UNQUOTE(JSON_EXTRACT(@f,'$.transitionHash')), @space=CONCAT('memory.v2.preference-history.',@domain,'.',@agent),
    @doc=JSON_UNQUOTE(JSON_EXTRACT(@pr,'$.documentId'));
CREATE TEMPORARY TABLE t05_guard (ok TINYINT NOT NULL CHECK(ok=1));
START TRANSACTION;
INSERT INTO t05_guard SELECT BINARY @domain='marketing' AND IS_UUID(@base) AND @base<>@run
    AND JSON_UNQUOTE(JSON_EXTRACT(@block,'$.key.dimensionId'))='region'
    AND JSON_UNQUOTE(JSON_EXTRACT(@pr,'$.document.attributes.dimensionId.scalar'))='region'
    AND JSON_UNQUOTE(JSON_EXTRACT(@message,'$.contextKey.agentId'))=@agent
    AND JSON_UNQUOTE(JSON_EXTRACT(@block,'$.key.scope.domainId'))=@domain
    AND JSON_UNQUOTE(JSON_EXTRACT(@block,'$.key.scope.agentId'))=@agent
    AND IS_UUID(@run) AND @ctx REGEXP '^[a-f0-9]{64}$' AND @id REGEXP '^p-[a-f0-9]{64}$'
    AND @doc REGEXP '^mph-[a-f0-9]{64}-000$' AND @tid REGEXP '^t-[a-f0-9]{64}$'
    AND JSON_UNQUOTE(JSON_EXTRACT(@pr,'$.eventId'))=@run AND JSON_UNQUOTE(JSON_EXTRACT(@pr,'$.spaceId'))=@space
    AND JSON_UNQUOTE(JSON_EXTRACT(@pr,'$.document.sourceId'))=@id
    AND JSON_UNQUOTE(JSON_EXTRACT(@message,'$.contextKey.ownerId'))=@owner
    AND JSON_UNQUOTE(JSON_EXTRACT(@block,'$.key.ownerId'))=@owner
    AND JSON_UNQUOTE(JSON_EXTRACT(@dep,'$.source.sourceEventId'))=@e;
SELECT lock_id FROM memory_rag_lock WHERE lock_id=1 FOR UPDATE;
-- SEED
INSERT INTO t05_guard SELECT NOT EXISTS(SELECT 1 FROM memory_rag_outbox)
    AND (SELECT COUNT(*) FROM memory_rag_projection)=1
    AND (SELECT COUNT(*) FROM memory_preference_block)=1
    AND EXISTS(SELECT 1 FROM memory_preference_block WHERE owner_id=@owner AND domain_id=@domain
        AND agent_id=@agent AND dimension_id='budget' AND state='ACTIVE' AND revision=1)
    AND EXISTS(SELECT 1 FROM memory_rag_projection WHERE space_id=@space
        AND JSON_UNQUOTE(JSON_EXTRACT(event_payload,'$.eventId'))=@base AND revision=1 AND tombstone=FALSE)
    AND NOT EXISTS(SELECT 1 FROM memory_conversation WHERE context_id=@ctx)
    AND NOT EXISTS(SELECT 1 FROM memory_message WHERE context_id=@ctx)
    AND NOT EXISTS(SELECT 1 FROM memory_preference_revision WHERE block_id=@id)
    AND NOT EXISTS(SELECT 1 FROM memory_preference_transition WHERE block_id=@id)
    AND NOT EXISTS(SELECT 1 FROM memory_source_dependency WHERE target_context_id=@ctx OR source_context_id=@ctx);
INSERT INTO memory_conversation(context_id,owner_id,domain_id,agent_id,conversation_id,revision,last_sequence)
VALUES(@ctx,@owner,@domain,@agent,@cid,1,1);
INSERT INTO memory_message(context_id,sequence_no,message_id,source_event_id,content_hash,content_revision,schema_version,source_caller,state,payload_json)
VALUES(@ctx,1,@msg,@e,@mid,1,'message.v2','agent-service','ACTIVE',@message);
INSERT INTO memory_preference_block(block_id,key_hash,owner_id,domain_id,agent_id,subject_ref,dimension_id,revision,authorization_revision,last_ordinal,state)
VALUES(@id,SUBSTRING(@id,3),@owner,@domain,@agent,@owner,'region',1,1,1,'ACTIVE');
INSERT INTO memory_preference_transition(block_id,transition_id,history_ordinal,introduced_revision,source_context_id,source_event_id,candidate_hash,transition_hash,source_json,payload_json)
VALUES(@id,@tid,1,1,@ctx,@e,@ch,@th,@dep,@tr);
INSERT INTO memory_preference_revision(block_id,revision,content_hash,snapshot_json) VALUES(@id,1,@bh,@block);
INSERT INTO memory_source_dependency(target_context_id,target_kind,target_id,target_revision,source_context_id,source_event_id,dependency_json)
VALUES(@ctx,'PREFERENCE',@id,1,@ctx,@e,@dep);
INSERT INTO memory_rag_projection(space_id,document_id,revision,tombstone,event_payload) VALUES(@space,@doc,1,FALSE,@pr);
-- CLEAN
-- 逐项匹配原文和版本，有一行变化就回滚整个清理事务。
DELETE FROM memory_rag_projection WHERE space_id=@space AND document_id=@doc AND revision=1 AND tombstone=FALSE AND BINARY event_payload=BINARY @pr;
INSERT INTO t05_guard VALUES(ROW_COUNT()=1);
DELETE FROM memory_source_dependency WHERE target_context_id=@ctx AND target_kind='PREFERENCE' AND target_id=@id AND target_revision=1
    AND source_context_id=@ctx AND source_event_id=@e AND BINARY dependency_json=BINARY @dep;
INSERT INTO t05_guard VALUES(ROW_COUNT()=1);
DELETE FROM memory_preference_revision WHERE block_id=@id AND revision=1 AND content_hash=@bh AND BINARY snapshot_json=BINARY @block;
INSERT INTO t05_guard VALUES(ROW_COUNT()=1);
DELETE FROM memory_preference_transition WHERE block_id=@id AND transition_id=@tid AND history_ordinal=1 AND introduced_revision=1
    AND source_context_id=@ctx AND source_event_id=@e AND candidate_hash=@ch AND transition_hash=@th AND BINARY source_json=BINARY @dep AND BINARY payload_json=BINARY @tr;
INSERT INTO t05_guard VALUES(ROW_COUNT()=1);
DELETE FROM memory_preference_block WHERE block_id=@id AND key_hash=SUBSTRING(@id,3) AND owner_id=@owner AND domain_id=@domain
    AND agent_id=@agent AND subject_ref=@owner AND dimension_id='region' AND revision=1 AND authorization_revision=1 AND last_ordinal=1 AND state='ACTIVE';
INSERT INTO t05_guard VALUES(ROW_COUNT()=1);
DELETE FROM memory_message WHERE context_id=@ctx AND sequence_no=1 AND message_id=@msg AND source_event_id=@e AND content_hash=@mid
    AND content_revision=1 AND schema_version='message.v2' AND source_caller='agent-service' AND state='ACTIVE' AND BINARY payload_json=BINARY @message;
INSERT INTO t05_guard VALUES(ROW_COUNT()=1);
DELETE FROM memory_conversation WHERE context_id=@ctx AND owner_id=@owner AND domain_id=@domain AND agent_id=@agent
    AND conversation_id=@cid AND revision=1 AND last_sequence=1;
INSERT INTO t05_guard VALUES(ROW_COUNT()=1);
