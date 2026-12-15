-- H2 演练只补生产受管迁移 2500 所需列；约束由 MySQL 原生用例核验。
ALTER TABLE agent_supervised_publication_command ADD COLUMN prepare_company_id BIGINT;
ALTER TABLE agent_supervised_publication_command ADD COLUMN prepare_department_id BIGINT;
ALTER TABLE agent_supervised_publication_command ADD COLUMN prepare_actor_id VARCHAR(64);
ALTER TABLE agent_supervised_publication_command ADD COLUMN prepare_operation VARCHAR(96);
ALTER TABLE agent_supervised_publication_command ADD COLUMN prepare_outbound_hash CHAR(64);
