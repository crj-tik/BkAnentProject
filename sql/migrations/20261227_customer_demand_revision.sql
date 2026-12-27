USE bk_customer;

CREATE TABLE IF NOT EXISTS customer_demand_revision (
    customer_id BIGINT NOT NULL,
    demand_version BIGINT NOT NULL,
    previous_version BIGINT NULL,
    source_kind VARCHAR(32) NOT NULL,
    actor_id VARCHAR(64) NULL,
    snapshot_json LONGTEXT NOT NULL,
    snapshot_hash CHAR(64) NOT NULL,
    compatibility_json LONGTEXT NOT NULL,
    compatibility_hash CHAR(64) NOT NULL,
    observed_at_ms BIGINT NOT NULL,
    PRIMARY KEY (customer_id,demand_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS customer_demand_current (
    customer_id BIGINT NOT NULL PRIMARY KEY,
    demand_version BIGINT NOT NULL,
    CONSTRAINT fk_customer_demand_current_revision FOREIGN KEY (customer_id,demand_version)
        REFERENCES customer_demand_revision(customer_id,demand_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
