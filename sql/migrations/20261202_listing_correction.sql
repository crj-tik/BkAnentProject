USE bk_listing;

-- Preserve ten integer digits in the legacy Wan projection, with exact Yuan-cent precision.
-- Existing amounts retain their values; the authoritative asking_price_yuan is not backfilled.
SET @correction_price_column_sql = IF((SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema='bk_listing' AND table_name='listing_info' AND column_name='total_price'
      AND data_type='decimal' AND numeric_precision=16 AND numeric_scale=6 AND is_nullable='NO')=0,
    'ALTER TABLE listing_info MODIFY COLUMN total_price DECIMAL(16,6) NOT NULL', 'SELECT 1');
PREPARE correction_price_column_statement FROM @correction_price_column_sql;
EXECUTE correction_price_column_statement;
DEALLOCATE PREPARE correction_price_column_statement;

SET @correction_description_column_sql = IF((SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema='bk_listing' AND table_name='listing_info' AND column_name='description')=0,
    'ALTER TABLE listing_info ADD COLUMN description VARCHAR(4000) NULL', 'SELECT 1');
PREPARE correction_description_column_statement FROM @correction_description_column_sql;
EXECUTE correction_description_column_statement;
DEALLOCATE PREPARE correction_description_column_statement;

CREATE TABLE IF NOT EXISTS listing_correction_record (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    listing_id BIGINT NOT NULL,
    operator_user_id BIGINT NOT NULL,
    previous_version BIGINT NOT NULL,
    resulting_version BIGINT NOT NULL,
    changed_fields JSON NOT NULL,
    occurred_at TIMESTAMP(6) NOT NULL,
    index_event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_listing_correction_version (listing_id,resulting_version),
    CONSTRAINT fk_listing_correction_listing FOREIGN KEY (listing_id) REFERENCES listing_info(id),
    CONSTRAINT ck_listing_correction_version CHECK (
        previous_version>=0 AND resulting_version>=0 AND resulting_version-1=previous_version
    ),
    CONSTRAINT ck_listing_correction_fields CHECK (
        JSON_TYPE(changed_fields)='OBJECT' AND JSON_LENGTH(changed_fields)>0
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
