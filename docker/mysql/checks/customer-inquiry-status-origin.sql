SELECT IF((SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema='bk_customer' AND table_name='customer_inquiry_status_origin'
      AND column_name IN ('inquiry_id','status_after','status_before','action_code','company_id','actor_user_id',
         'responsible_broker_id','listing_id','checked_listing_version','checked_at','occurred_ms','ingress_body_sha256','signed_scope_sha256'))=13
    AND (SELECT COUNT(*) FROM information_schema.referential_constraints
      WHERE constraint_schema='bk_customer' AND table_name='customer_inquiry_status_origin'
      AND constraint_name='fk_customer_inquiry_status_origin' AND referenced_table_name='customer_listing_inquiry')=1,1,0);
