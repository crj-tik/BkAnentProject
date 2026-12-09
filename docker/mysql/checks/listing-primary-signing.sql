SELECT IF(
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
      AND table_name IN ('listing_signing_draft','listing_signing_registration','listing_signing_primary_hold') AND engine='InnoDB')=3
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
      AND table_name='listing_signing_primary_hold' AND index_name='PRIMARY')=1
    AND EXISTS (SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
      AND table_name='listing_signing_primary_hold' AND index_name='PRIMARY' AND column_name='listing_id' AND non_unique=0),1,0);
