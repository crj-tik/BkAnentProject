SELECT
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='listing_signing_appointment_cancellation'
        AND column_name IN ('source_type','appointment_id','listing_id','approval_id','appointment_actor_user_id',
            'broker_id','planned_ms','cancelled_ms','cutoff_ms','notice_status')) = 10
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
        AND table_name='listing_signing_appointment_cancellation'
        AND constraint_name IN ('PRIMARY','fk_lsac_listing','fk_lsac_approval','ck_lsac_time','ck_lsac_notice')) = 5 AS migration_ok;
