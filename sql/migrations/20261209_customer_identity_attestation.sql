-- Only keyed identity references are retained; there is no plaintext document field.
CREATE TABLE IF NOT EXISTS customer_identity_key_guard (
    guard_id INT PRIMARY KEY,
    key_fingerprint BINARY(32) NULL
) ENGINE=InnoDB;
INSERT INTO customer_identity_key_guard(guard_id,key_fingerprint) VALUES (1,NULL)
ON DUPLICATE KEY UPDATE guard_id=guard_id;
CREATE TABLE IF NOT EXISTS customer_identity_attestation (
    profile_id BIGINT PRIMARY KEY,
    attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    document_lookup_key BINARY(32) NOT NULL,
    profile_fingerprint BINARY(32) NOT NULL,
    verified_by_user_id BIGINT NOT NULL,
    verified_at_ms BIGINT NOT NULL,
    UNIQUE KEY uk_customer_identity_document (document_lookup_key),
    UNIQUE KEY uk_customer_identity_attestation (attestation_id),
    CONSTRAINT fk_customer_identity_profile FOREIGN KEY (profile_id) REFERENCES customer_profile(id)
) ENGINE=InnoDB;
