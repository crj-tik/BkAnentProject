SELECT
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
         AND table_name='listing_application' AND column_name IN
             ('history_incomparable','incomparable_delist_record_id','owner_identity_revision')) = 3
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
         AND table_name IN ('listing_application','listing_owner_binding_change')
         AND column_name='incomparable_delist_record_id' AND referenced_table_name='listing_status_record') = 2
    AND (SELECT COUNT(*) FROM information_schema.check_constraints WHERE constraint_schema=DATABASE()
         AND constraint_name='ck_listing_application_baseline' AND check_clause LIKE '%history_incomparable%'
         AND check_clause LIKE '%owner_identity_revision%') = 1 AS migration_ok;
