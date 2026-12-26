SELECT IF(
 (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
  AND table_name IN ('customer_hr_snapshot_capture','customer_hr_snapshot_family','customer_hr_snapshot_member'))=3
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
  AND table_name='customer_hr_snapshot_member'
  AND column_name IN ('capture_id','family_name','ordinal_no','opaque_ref','version_digest','resource_kind','resource_id','profile_id','original_broker','profile_identity_revision'))=10
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
  AND table_name='customer_hr_snapshot_member' AND referenced_table_name='customer_hr_snapshot_family')=2,1,0);
