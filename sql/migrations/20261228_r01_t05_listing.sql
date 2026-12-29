-- 仅 r01 旧开发组升级。两个输入均来自确定性生成器，不从索引、向量或评分表生成业务字段。
USE bk_listing;
CREATE TEMPORARY TABLE t05_guard (ok INT NOT NULL CHECK (ok=1));
INSERT INTO t05_guard VALUES (
    SHA2(@t05_source,256)='c22fe38f0fcd7a75428cf33854e504fb45d226f454294ec8f9f0561c24677ebc'
    AND SHA2(@t05_history,256)='99a7ffdb81bf9058a9af347bee7ca1b01a97abbd5b5c23ac88a0187b6b1e2c86'
);
CREATE TEMPORARY TABLE t05_history AS
    SELECT * FROM JSON_TABLE(@t05_history,'$[*]' COLUMNS (
        doc VARCHAR(64) PATH '$.documentId', NESTED PATH '$.history[*]' COLUMNS (
            rev BIGINT PATH '$.revision', event_key VARCHAR(64) PATH '$.eventId',
            digest CHAR(64) PATH '$.contentHash', op VARCHAR(16) PATH '$.operation'
        )
    )) h;
-- 删除记录使用最后一个有字段的历史版本，保留软删除和最新墓碑，不能从删除事件补造正文。
CREATE TEMPORARY TABLE t05_rows AS
    SELECT f.*, h.doc,h.rev,h.event_key,h.digest,(h.op='DELETE') gone
    FROM JSON_TABLE(@t05_source,'$[*]' COLUMNS (
        id BIGINT PATH '$.id', source_rev BIGINT PATH '$.revision', action_name VARCHAR(16) PATH '$.operation',
        title VARCHAR(128) PATH '$.fields.title', address VARCHAR(255) PATH '$.fields.address',
        layout VARCHAR(32) PATH '$.fields.layout', area DECIMAL(10,2) PATH '$.fields.area',
        total_price DECIMAL(16,6) PATH '$.fields.totalPrice', status VARCHAR(32) PATH '$.fields.status',
        floor_level VARCHAR(32) PATH '$.fields.floorLevel', decoration VARCHAR(32) PATH '$.fields.decoration',
        school_zone VARCHAR(64) PATH '$.fields.schoolZone', traffic VARCHAR(64) PATH '$.fields.traffic',
        description VARCHAR(4000) PATH '$.fields.description', verification_status VARCHAR(32) PATH '$.fields.verificationStatus'
    )) f
    JOIN (SELECT v.*,MAX(rev) OVER (PARTITION BY doc) AS latest FROM t05_history v) h
        ON h.doc=CONCAT('listing:',f.id) AND h.rev=h.latest AND f.source_rev=h.rev-(h.op='DELETE')
    WHERE f.action_name='UPSERT';

START TRANSACTION;
-- 先核对整个旧批次。已登记事件只作交叉验证，不改动历史模型、投影水位、补偿队列或出站状态。
INSERT INTO t05_guard
    SELECT COUNT(*)=140 FROM t05_history h JOIN bk_rag.rag_index_event e
        ON e.event_id=BINARY h.event_key AND e.document_id=BINARY h.doc AND e.revision=h.rev
        AND e.content_hash=BINARY h.digest AND e.operation=BINARY h.op
        AND e.space_id='listing.knowledge' AND e.schema_version='1';
INSERT INTO t05_guard
    SELECT COUNT(*)=120 AND COUNT(DISTINCT t.id)=120 AND SUM(t.gone)=10 FROM t05_rows t
    JOIN bk_rag.rag_document_state r ON r.space_id='listing.knowledge' AND r.document_id=BINARY t.doc
        AND r.latest_event_id=BINARY t.event_key AND r.latest_hash=BINARY t.digest
        AND r.latest_revision=t.rev AND r.tombstone=t.gone AND r.schema_version='1';
INSERT INTO t05_guard
    SELECT COUNT(*)=0 FROM listing_rag_outbox o JOIN t05_rows t ON o.listing_id=t.id;
-- 首次仅接受整批缺失。若有重号，不覆盖已有开发数据。再次执行只核对，不自动修复改过的业务事实。
INSERT INTO t05_guard
    SELECT COUNT(*)=0 FROM t05_rows t LEFT JOIN listing_info l ON l.id=t.id
    LEFT JOIN listing_rag_revision r ON r.listing_id=t.id
    WHERE @t05_apply=1 AND (l.id IS NOT NULL OR r.listing_id IS NOT NULL);
INSERT INTO listing_info (id,title,address,layout,area,total_price,status,floor_level,decoration,
        school_zone,traffic,description,verification_status,deleted)
    SELECT id,title,address,layout,area,total_price,status,floor_level,decoration,
        school_zone,traffic,description,verification_status,gone FROM t05_rows WHERE @t05_apply=1;
INSERT INTO listing_rag_revision (listing_id,revision,tombstone,content_hash,latest_event_id)
    SELECT id,rev,gone,digest,event_key FROM t05_rows WHERE @t05_apply=1;
-- 执行器在同一连接内核对所有字段并登记迁移，任一失败自动回滚。
