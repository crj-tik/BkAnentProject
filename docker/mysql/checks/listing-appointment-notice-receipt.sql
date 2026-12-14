SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
        AND table_name='listing_signing_appointment_cancellation' AND column_name='notice_receipt_id'
        AND data_type='bigint' AND is_nullable='YES')=1
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='listing_signing_appointment_cancellation' AND constraint_name='ck_lsac_notice_receipt'
        AND constraint_type='CHECK')=1,
    1,0);
