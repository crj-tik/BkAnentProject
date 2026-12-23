SELECT IF(
  (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME IN ('marketing_hr_successor_head','marketing_hr_successor_transition','marketing_hr_successor_direct_fact') AND ENGINE='InnoDB')=3
  AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='marketing_hr_successor_transition')=20
  AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='marketing_hr_successor_head')=5
  AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='marketing_hr_successor_transition' AND CONSTRAINT_TYPE='FOREIGN KEY')=2
  AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='marketing_hr_successor_head' AND CONSTRAINT_TYPE='FOREIGN KEY')=1
  AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='marketing_hr_successor_direct_fact')=8
  AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='marketing_hr_successor_direct_fact' AND CONSTRAINT_TYPE='FOREIGN KEY')=1,1,0);
