SELECT IF(
   (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
      AND ENGINE='InnoDB' AND TABLE_NAME IN ('marketing_v2_publication_site_origin','marketing_v2_publication_site_display',
      'marketing_v2_publication_site_head','marketing_v2_publication_site_material','marketing_v2_publication_site_loss','marketing_hr_site_loss_handler'))=6
   AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='marketing_v2_publication_site_loss')=7
   AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
     AND TABLE_NAME='marketing_hr_bundle_member' AND CONSTRAINT_NAME='ck_mhb_member_kind' AND CONSTRAINT_TYPE='CHECK')=1,
   1,0);
