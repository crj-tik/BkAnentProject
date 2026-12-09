-- Temporary identity is not a formal customer profile. Global matching and owner references are separate.
CREATE TABLE IF NOT EXISTS customer_temporary_buyer_key_guard (
    guard_id INT NOT NULL,
    key_fingerprint BINARY(32) NOT NULL,
    PRIMARY KEY (guard_id),
    CONSTRAINT ck_temp_buyer_single_guard CHECK (guard_id = 1)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_temporary_buyer_person (
    contact_lookup_key BINARY(32) NOT NULL,
    PRIMARY KEY (contact_lookup_key)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_temporary_buyer_owner (
    buyer_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    contact_lookup_key BINARY(32) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    verified_ms BIGINT NOT NULL,
    PRIMARY KEY (buyer_ref),
    UNIQUE KEY uk_temp_buyer_owner (contact_lookup_key,owner_user_id),
    UNIQUE KEY uk_temp_buyer_owned_ref (buyer_ref,owner_user_id),
    CONSTRAINT fk_temp_buyer_person FOREIGN KEY (contact_lookup_key)
        REFERENCES customer_temporary_buyer_person(contact_lookup_key)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_temporary_buyer_receipt (
    owner_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    buyer_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (owner_user_id,request_id),
    CONSTRAINT fk_temp_buyer_receipt_owner FOREIGN KEY (buyer_ref,owner_user_id)
        REFERENCES customer_temporary_buyer_owner(buyer_ref,owner_user_id)
) ENGINE=InnoDB;
