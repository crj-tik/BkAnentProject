-- 只追加实际本人归档源的核实版本；历史归档缺版本不猜、不复制唯一证件证明。
CREATE TABLE IF NOT EXISTS customer_owner_source_confirmation (
    profile_id BIGINT NOT NULL,
    identity_revision BIGINT NOT NULL,
    canonical_attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    person_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_fingerprint BINARY(32) NOT NULL,
    verified_by_user_id BIGINT NOT NULL,
    verified_at_ms BIGINT NOT NULL,
    PRIMARY KEY(profile_id,identity_revision,canonical_attestation_id),
    CONSTRAINT fk_owner_source_confirmation_profile FOREIGN KEY(profile_id) REFERENCES customer_profile(id),
    CONSTRAINT fk_owner_source_confirmation_person FOREIGN KEY(person_id) REFERENCES customer_person(person_id)
) ENGINE=InnoDB;
