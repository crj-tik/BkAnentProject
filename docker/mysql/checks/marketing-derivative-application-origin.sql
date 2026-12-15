SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='marketing_derivative_application_origin' AND is_nullable='NO'
        AND column_name IN ('application_id','requester_id','company_id','org_store_id'))=4
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
        AND table_name='marketing_derivative_application_origin' AND index_name='idx_derivative_origin_scope'
        AND CONCAT(seq_in_index,':',column_name) IN ('1:requester_id','2:company_id','3:org_store_id','4:application_id'))=4
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_derivative_application_origin' AND constraint_type='FOREIGN KEY'
        AND constraint_name='fk_derivative_origin_application')=1,
    1,0);
