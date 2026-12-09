SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
      AND table_name='customer_profile' AND column_name='identity_revision'
      AND data_type='bigint' AND is_nullable='NO')
    AND EXISTS (SELECT 1 FROM information_schema.triggers WHERE trigger_schema=DATABASE()
      AND trigger_name='customer_profile_identity_revision' AND event_object_table='customer_profile'
      AND action_timing='BEFORE' AND event_manipulation='UPDATE')
    AND EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
      AND table_name='customer_identity_attestation_history' AND engine='InnoDB'),1,0);
