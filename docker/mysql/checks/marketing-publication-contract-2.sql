SELECT IF(
    (SELECT COUNT(*) FROM information_schema.COLUMNS
       WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='marketing_v2_publication_application'
         AND COLUMN_NAME='contract_version' AND DATA_TYPE='varchar' AND CHARACTER_MAXIMUM_LENGTH=8
         AND IS_NULLABLE='YES' AND COLUMN_DEFAULT IS NULL AND COLLATION_NAME='ascii_bin')=1
    AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
          WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='marketing_v2_publication_application'
            AND CONSTRAINT_NAME='ck_mvpa_contract_version' AND CONSTRAINT_TYPE='CHECK' AND ENFORCED='YES')=1,1,0);
