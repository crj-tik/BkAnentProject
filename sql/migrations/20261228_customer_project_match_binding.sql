USE bk_customer;

CREATE TABLE IF NOT EXISTS customer_project_match_binding (
    record_id VARCHAR(64) NOT NULL PRIMARY KEY,
    relation_id BIGINT NOT NULL,
    relation_version BIGINT NOT NULL,
    project_key CHAR(64) NOT NULL,
    binding_ref CHAR(64) NOT NULL,
    CONSTRAINT fk_project_match_record FOREIGN KEY (record_id) REFERENCES customer_match_record(record_id),
    KEY ix_project_match_relation (relation_id,record_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
