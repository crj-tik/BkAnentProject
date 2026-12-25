SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
   AND table_name='customer_owner_source_confirmation'
   AND column_name IN ('profile_id','identity_revision','canonical_attestation_id','person_id','source_fingerprint','verified_by_user_id','verified_at_ms')
   AND is_nullable='NO')=7
 AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
      WHERE table_schema=DATABASE() AND table_name='customer_owner_source_confirmation' AND index_name='PRIMARY')
     ='profile_id,identity_revision,canonical_attestation_id',1,0);
