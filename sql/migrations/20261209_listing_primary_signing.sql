-- A draft, an operator's signed-contract declaration and the active primary slot are separate facts.
CREATE TABLE IF NOT EXISTS listing_signing_draft (
    draft_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    listing_id BIGINT NOT NULL,
    listing_version BIGINT NOT NULL,
    buyer_profile_id BIGINT NOT NULL,
    seller_profile_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    broker_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_ms BIGINT NOT NULL,
    UNIQUE KEY uk_signing_draft_request (actor_user_id,request_id),
    CONSTRAINT fk_signing_draft_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS listing_signing_registration (
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    draft_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    initial_hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash BINARY(32) NOT NULL,
    signed_at_ms BIGINT NOT NULL,
    declared_price_yuan DECIMAL(16,2) NOT NULL,
    declared_evidence VARCHAR(600) NOT NULL,
    buyer_attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    buyer_identity_revision BIGINT NOT NULL,
    seller_attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    seller_identity_revision BIGINT NOT NULL,
    registered_ms BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    registration_revision BIGINT NOT NULL,
    UNIQUE KEY uk_signing_registration_draft (draft_id),
    UNIQUE KEY uk_signing_registration_request (actor_user_id,request_id),
    CONSTRAINT fk_signing_registration_draft FOREIGN KEY (draft_id) REFERENCES listing_signing_draft(draft_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS listing_signing_primary_hold (
    listing_id BIGINT PRIMARY KEY,
    hold_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    held_ms BIGINT NOT NULL,
    UNIQUE KEY uk_signing_primary_hold_id (hold_id),
    UNIQUE KEY uk_signing_primary_deal (signing_id),
    CONSTRAINT fk_signing_primary_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CONSTRAINT fk_signing_primary_deal FOREIGN KEY (signing_id) REFERENCES listing_signing_registration(signing_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
