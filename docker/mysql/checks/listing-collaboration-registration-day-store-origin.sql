SELECT (
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_signing_collab_registration_day_store_origin'
       AND is_nullable='NO' AND column_name IN ('signing_id','draft_id','hold_id','collaboration_id','collaboration_version','listing_id','listing_version','invitation_digest','declaration_digest','party_proof_digest','business_date','company_id',
           'actor_user_id','broker_id','attributed_membership_id','attributed_store_org_id','attributed_store_business_id',
           'attributed_mapping_version','current_membership_id','current_store_org_id','current_store_business_id',
           'current_mapping_version','command_id','operation_digest','ingress_body_hash','receipt_digest','verified_at_epoch'))=27
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
       AND table_name='listing_signing_collab_registration_day_store_origin' AND constraint_name IN
       ('PRIMARY','fk_collab_register_day_reg','fk_collab_register_day_draft','fk_collab_register_day_invite','chk_collab_register_day_origin'))=5
);
