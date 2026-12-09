-- The version follows identity-related profile fields, including writes from older applications.
SET @customer_identity_revision_column = (
    SELECT IF(COUNT(*)=0,
       'ALTER TABLE customer_profile ADD COLUMN identity_revision BIGINT NOT NULL DEFAULT 0',
       'SELECT 1')
    FROM information_schema.columns WHERE table_schema=DATABASE()
      AND table_name='customer_profile' AND column_name='identity_revision'
);
PREPARE identity_revision_column FROM @customer_identity_revision_column;
EXECUTE identity_revision_column;
DEALLOCATE PREPARE identity_revision_column;

CREATE TRIGGER IF NOT EXISTS customer_profile_identity_revision
BEFORE UPDATE ON customer_profile
FOR EACH ROW SET NEW.identity_revision = OLD.identity_revision + IF(
    NOT (CAST(NEW.name AS BINARY) <=> CAST(OLD.name AS BINARY))
    OR NOT (CAST(NEW.profile_type AS BINARY) <=> CAST(OLD.profile_type AS BINARY))
    OR NOT (NEW.deleted <=> OLD.deleted), 1, 0);

CREATE TABLE IF NOT EXISTS customer_identity_attestation_history (
    attestation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    profile_id BIGINT NOT NULL,
    profile_fingerprint BINARY(32) NOT NULL,
    verified_by_user_id BIGINT NOT NULL,
    verified_at_ms BIGINT NOT NULL,
    superseded_at_ms BIGINT NOT NULL,
    CONSTRAINT fk_customer_identity_history_profile FOREIGN KEY (profile_id) REFERENCES customer_profile(id)
) ENGINE=InnoDB;
