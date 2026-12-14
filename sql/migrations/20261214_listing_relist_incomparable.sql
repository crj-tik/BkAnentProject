-- 保留旧快照外键；真实下架流水和历史不可比的新送审分别落账，不回填旧申请。
SET @listing_relist_application_columns = (
    SELECT IF(COUNT(*)=0,
        'ALTER TABLE listing_application
          ADD COLUMN history_incomparable BOOLEAN NOT NULL DEFAULT FALSE,
          ADD COLUMN incomparable_delist_record_id BIGINT NULL,
          ADD COLUMN owner_identity_revision BIGINT NULL,
          ADD CONSTRAINT fk_listing_application_observed_delist
            FOREIGN KEY (incomparable_delist_record_id) REFERENCES listing_status_record(id),
          DROP CHECK ck_listing_application_baseline,
          ADD CONSTRAINT ck_listing_application_baseline CHECK (
            (type=''FIRST'' AND NOT history_incomparable AND delist_record_id IS NULL
                AND snapshot_version IS NULL AND incomparable_delist_record_id IS NULL)
            OR (type=''RELIST'' AND NOT history_incomparable AND delist_record_id IS NOT NULL
                AND snapshot_version IS NOT NULL AND incomparable_delist_record_id IS NULL)
            OR (type=''RELIST'' AND history_incomparable AND delist_record_id IS NULL
                AND snapshot_version IS NULL AND owner_identity_revision IS NOT NULL)),
          ADD CONSTRAINT ck_listing_application_owner_identity CHECK (owner_identity_revision IS NULL OR owner_identity_revision>=0)',
        'SELECT 1')
    FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='listing_application' AND column_name='history_incomparable');
PREPARE listing_relist_application_columns FROM @listing_relist_application_columns;
EXECUTE listing_relist_application_columns;
DEALLOCATE PREPARE listing_relist_application_columns;

SET @listing_relist_binding_columns = (
    SELECT IF(COUNT(*)=0,
        'ALTER TABLE listing_owner_binding_change
          ADD COLUMN incomparable_delist_record_id BIGINT NULL,
          ADD CONSTRAINT fk_listing_owner_change_observed_delist
            FOREIGN KEY (incomparable_delist_record_id) REFERENCES listing_status_record(id),
          ADD CONSTRAINT ck_listing_owner_change_observed_delist CHECK (
            incomparable_delist_record_id IS NULL OR (delist_record_id IS NULL AND listing_status=''OFFLINE''))',
        'SELECT 1')
    FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='listing_owner_binding_change' AND column_name='incomparable_delist_record_id');
PREPARE listing_relist_binding_columns FROM @listing_relist_binding_columns;
EXECUTE listing_relist_binding_columns;
DEALLOCATE PREPARE listing_relist_binding_columns;
