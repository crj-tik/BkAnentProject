SELECT (
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_transfer_correction_day_store_origin'
       AND is_nullable='NO' AND column_name IN ('submission_id','listing_id','signing_id','approval_id','hold_id','signing_revision','evidence_revision','material_digest','return_id','returned_submission_id','returned_evidence_revision','returned_material_digest','business_date','company_id',
           'actor_user_id','broker_id','attributed_membership_id','attributed_store_org_id','attributed_store_business_id',
           'attributed_mapping_version','current_membership_id','current_store_org_id','current_store_business_id',
           'current_mapping_version','command_id','operation_digest','ingress_body_hash','receipt_digest','verified_at_epoch'))=29
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
       AND table_name='listing_transfer_correction_day_store_origin' AND constraint_name IN
       ('PRIMARY','fk_listing_transfer_correction_day_new','fk_listing_transfer_correction_day_prior','fk_listing_transfer_correction_day_return','chk_listing_transfer_correction_day_origin'))=5
);
