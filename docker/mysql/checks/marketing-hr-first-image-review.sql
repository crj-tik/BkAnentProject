SELECT IF(
  (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='marketing_hr_workflow_review_origin' AND CONSTRAINT_NAME='ck_hr_workflow_review_identity_edition'
     AND CONSTRAINT_TYPE='CHECK')=1
  AND (SELECT COUNT(*) FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE()
     AND TABLE_NAME='marketing_hr_workflow_review_origin')=4,
  1,0);
