SELECT (
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_registration_store_origin'
       AND column_name IN ('listing_id','listing_version','company_id','actor_user_id','broker_id','store_org_id',
           'store_business_id','command_id','command_hash','ingress_body_hash','receipt_digest','verified_at_epoch')
       AND is_nullable='NO')=12
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
     WHERE table_schema=DATABASE() AND table_name='listing_registration_store_origin'
       AND constraint_name IN ('PRIMARY','chk_listing_registration_origin_id','fk_listing_registration_origin_listing'))=3
);
