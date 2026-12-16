-- 老 2590 原证不补；两列只由新的真实正式实看登记写入。
SET @viewing_profile_ddl = (SELECT IF(COUNT(*)=0,
    'ALTER TABLE customer_formal_viewing_registration_origin
      ADD COLUMN profile_id_at_registration BIGINT NULL,
      ADD COLUMN profile_identity_revision_at_registration BIGINT NULL,
      ADD CONSTRAINT chk_viewing_profile_identity_origin CHECK (
          (profile_id_at_registration IS NULL AND profile_identity_revision_at_registration IS NULL)
          OR (profile_id_at_registration IS NOT NULL AND profile_id_at_registration>0
              AND profile_identity_revision_at_registration IS NOT NULL AND profile_identity_revision_at_registration>=0))',
    'SELECT 1') FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='customer_formal_viewing_registration_origin' AND column_name='profile_id_at_registration');
PREPARE viewing_profile_ddl FROM @viewing_profile_ddl;
EXECUTE viewing_profile_ddl;
DEALLOCATE PREPARE viewing_profile_ddl;
