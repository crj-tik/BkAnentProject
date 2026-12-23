SELECT
  (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='marketing_hr_v2_publication_handler' AND ENGINE='InnoDB')=1
  AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='marketing_hr_v2_publication_handler' AND IS_NULLABLE='NO')=16
  AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE()
    AND TABLE_NAME='marketing_hr_v2_publication_handler' AND CONSTRAINT_NAME IN
       ('PRIMARY','uq_mhvp_case','uq_mhvp_prepare','uq_mhvp_effect','fk_mhvp_source','fk_mhvp_case','ck_mhvp_binding'))=7
  AND (SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE()
    AND CONSTRAINT_NAME='ck_mhb_member_kind' AND CHECK_CLAUSE LIKE '%V2_PUBLICATION%'
    AND CHECK_CLAUSE LIKE '%SITE_LOSS%' AND CHECK_CLAUSE LIKE '%TRADE_DRAFT%')=1;
