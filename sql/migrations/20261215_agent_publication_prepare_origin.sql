-- 只保存新增 PREPARE 原准入，不回填历史发布命令。
ALTER TABLE agent_supervised_publication_command
    ADD COLUMN prepare_company_id BIGINT NULL,
    ADD COLUMN prepare_department_id BIGINT NULL,
    ADD COLUMN prepare_actor_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN prepare_operation VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN prepare_outbound_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT chk_agent_publication_prepare_origin CHECK (
        (prepare_company_id IS NULL AND prepare_department_id IS NULL AND prepare_actor_id IS NULL
         AND prepare_operation IS NULL AND prepare_outbound_hash IS NULL)
        OR (prepare_company_id IS NOT NULL AND prepare_company_id > 0
            AND prepare_department_id IS NOT NULL AND prepare_department_id > 0
            AND prepare_actor_id IS NOT NULL AND CHAR_LENGTH(prepare_actor_id)>0
            AND prepare_operation IS NOT NULL AND CHAR_LENGTH(prepare_operation)>0
            AND prepare_outbound_hash IS NOT NULL AND CHAR_LENGTH(prepare_outbound_hash)=64)
    );
