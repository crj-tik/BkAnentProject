SELECT (
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_signing_collab_resubmission_day_store_origin'
       AND is_nullable='NO' AND column_name IN ('signing_id','revision_after','event_id','hold_id','listing_id','listing_version','collaboration_id','proposal_id','proposal_version','proposal_digest','return_id','return_revision','return_digest','prior_revision','prior_listing_version','prior_digest','revision_digest','party_proof_digest','business_date','company_id',
           'actor_user_id','broker_id','attributed_membership_id','attributed_store_org_id','attributed_store_business_id',
           'attributed_mapping_version','current_membership_id','current_store_org_id','current_store_business_id',
           'current_mapping_version','command_id','operation_digest','ingress_body_hash','receipt_digest','verified_at_epoch'))=35
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
       AND table_name='listing_signing_collab_resubmission_day_store_origin' AND constraint_name IN
       ('PRIMARY','fk_collab_sign_resubmit_day_rev','fk_collab_sign_resubmit_day_return','chk_collab_sign_resubmit_day_origin'))=4
);
