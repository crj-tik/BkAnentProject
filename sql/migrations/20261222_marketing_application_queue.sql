-- 仅保存真实已受理件的原部门投递；不启动 Broker、不迁移历史、不制作站内展示。
CREATE TABLE IF NOT EXISTS marketing_v2_publication_queue_attempt (
    application_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    message_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    receipt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    logical_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sequence_no INT NOT NULL,
    predecessor_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    command_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    command_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    acceptance_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    approval_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    operator_user_id BIGINT NOT NULL,
    applicant_user_id BIGINT NOT NULL,
    target_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    target_version BIGINT NOT NULL,
    claimed_ms BIGINT NOT NULL,
    expires_ms BIGINT NOT NULL,
    state VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    finished_ms BIGINT NULL,
    broker_topic VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NULL,
    broker_name VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    broker_message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    broker_queue_id INT NULL,
    broker_offset BIGINT NULL,
    UNIQUE (message_key),
    UNIQUE (receipt_id),
    UNIQUE (logical_key,sequence_no),
    UNIQUE (predecessor_key),
    FOREIGN KEY (application_id) REFERENCES marketing_v2_publication_application(application_id),
    FOREIGN KEY (predecessor_key) REFERENCES marketing_v2_publication_queue_attempt(message_key),
    FOREIGN KEY (target_id) REFERENCES marketing_independent_text_department_target(target_id),
    CHECK (company_id>0 AND department_id>0 AND target_version>0 AND applicant_user_id>0
        AND operator_user_id>0 AND operator_user_id<>applicant_user_id AND claimed_ms>0 AND expires_ms>claimed_ms),
    CHECK ((sequence_no=1 AND predecessor_key IS NULL) OR (sequence_no>1 AND predecessor_key IS NOT NULL)),
    CHECK ((state='CLAIMED' AND finished_ms IS NULL) OR (state IN ('NOT_SENT','OUTCOME_UNKNOWN','ENQUEUED')
        AND finished_ms IS NOT NULL AND finished_ms>=claimed_ms)),
    CHECK ((state='ENQUEUED' AND broker_topic IS NOT NULL AND broker_name IS NOT NULL AND broker_message_id IS NOT NULL
        AND broker_queue_id IS NOT NULL AND broker_queue_id>=0 AND broker_offset IS NOT NULL AND broker_offset>=0)
        OR (state<>'ENQUEUED' AND broker_topic IS NULL AND broker_name IS NULL AND broker_message_id IS NULL
        AND broker_queue_id IS NULL AND broker_offset IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 持久关联受理冻结的每项确切许可；许可失效单独存在，不改变受理件、原队列键或 Broker 结果。
CREATE TABLE IF NOT EXISTS marketing_v2_publication_queue_grant (
    message_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    material_uuid CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    material_version BIGINT NOT NULL,
    grant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expires_ms BIGINT NULL,
    PRIMARY KEY (message_key,material_uuid),
    KEY ix_mv2pqg_grant(grant_id),
    FOREIGN KEY (message_key) REFERENCES marketing_v2_publication_queue_attempt(message_key),
    FOREIGN KEY (grant_id) REFERENCES marketing_publication_work_grant(grant_id),
    CHECK(material_version>0 AND (expires_ms IS NULL OR expires_ms>0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 真实撤回和到期的持久原事实与原 ACK 无论谁先提交都可关联，不把 MQ 入队当展示或处置结果。
CREATE OR REPLACE SQL SECURITY INVOKER VIEW marketing_v2_publication_queued_grant_loss AS
    SELECT a.application_id,a.message_key,a.receipt_id,i.material_uuid,i.material_version,i.grant_id,
           'REVOKED' AS event_kind,p.revoked_at_ms AS event_ms,a.finished_ms AS acknowledged_ms
      FROM marketing_v2_publication_queue_attempt a
      JOIN marketing_v2_publication_queue_grant i ON i.message_key=a.message_key
      JOIN marketing_publication_work_grant g ON g.grant_id=i.grant_id AND g.company_id=a.company_id
          AND g.grantee_user_id=a.applicant_user_id AND g.work_uuid=i.material_uuid AND g.channel='XIAOHONGSHU'
      JOIN marketing_publication_work_grant_proof p ON p.grant_id=g.grant_id AND p.company_id=g.company_id
          AND p.revoked_at_ms=g.revoked_at_ms AND p.revoked_by_user_id IS NOT NULL
     WHERE a.state='ENQUEUED'
    UNION ALL
    SELECT a.application_id,a.message_key,a.receipt_id,i.material_uuid,i.material_version,i.grant_id,
           'EXPIRED' AS event_kind,i.expires_ms AS event_ms,a.finished_ms AS acknowledged_ms
      FROM marketing_v2_publication_queue_attempt a JOIN marketing_v2_publication_queue_grant i ON i.message_key=a.message_key
     WHERE a.state='ENQUEUED' AND i.expires_ms IS NOT NULL
       AND i.expires_ms<=FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000);
