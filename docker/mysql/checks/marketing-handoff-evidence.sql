SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_handoff_evidence'
       AND is_nullable='NO' AND column_name IN
       ('evidence_kind','evidence_ref','evidence_version','company_id','outgoing_user_id',
        'receiver_user_id','receiver_broker_id','administrator_id','evidence_code','valid_from','expires_at','recorded_at','revoked'))=13
    AND
    (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
     WHERE table_schema=DATABASE() AND table_name='marketing_handoff_evidence' AND index_name='PRIMARY')
       ='evidence_kind,evidence_ref,evidence_version'
    AND
    (SELECT COUNT(*) FROM information_schema.table_constraints
     WHERE table_schema=DATABASE() AND table_name='marketing_handoff_evidence'
       AND constraint_type='CHECK' AND constraint_name IN ('ck_mhe_subject','ck_mhe_window'))=2
    ,1,0);
