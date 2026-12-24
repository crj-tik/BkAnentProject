SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_auth' AND table_name='auth_broker_mobile')=2
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_auth' AND table_name='auth_broker_mobile'
         AND column_name='mobile_e164' AND column_type='varchar(16)' AND is_nullable='NO'
         AND character_set_name='ascii' AND collation_name='ascii_bin')=1
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_auth' AND table_name='auth_broker_mobile'
          AND index_name='uk_auth_broker_mobile' AND non_unique=0 AND column_name='mobile_e164')=1
    AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_auth' AND table_name='auth_broker_mobile_history')=7
    AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_auth' AND table_name='auth_broker_mobile_history'
          AND index_name='PRIMARY' AND non_unique=0 AND column_name='event_id')=1
    AND NOT EXISTS(SELECT 1 FROM bk_auth.auth_broker_mobile m LEFT JOIN bk_auth.auth_user_business_identity b
          ON b.user_id=m.user_id AND b.identity_type='BROKER' WHERE b.user_id IS NULL),1,0);
