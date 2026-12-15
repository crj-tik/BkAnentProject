SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
        WHERE table_schema='bk_customer' AND table_name='customer_formal_viewing_registration_origin'
          AND column_name IN ('trip_id','listing_id','inquiry_id','inquiry_listing_version','inquiry_checked_at','company_id',
            'actor_user_id','broker_id','recorded_ms','occurred_claim_ms','request_digest','ingress_body_sha256','signed_scope_sha256'))=13
    AND (SELECT COUNT(*) FROM information_schema.referential_constraints
        WHERE constraint_schema='bk_customer' AND table_name='customer_formal_viewing_registration_origin'
          AND constraint_name='fk_formal_viewing_registration_origin_item' AND referenced_table_name='customer_actual_viewing_item')=1,1,0);
