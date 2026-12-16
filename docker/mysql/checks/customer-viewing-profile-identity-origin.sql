SELECT ((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
 AND table_name='customer_formal_viewing_registration_origin' AND is_nullable='YES'
 AND column_name IN ('profile_id_at_registration','profile_identity_revision_at_registration'))=2
 AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
 AND table_name='customer_formal_viewing_registration_origin' AND constraint_name='chk_viewing_profile_identity_origin')=1);
