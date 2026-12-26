SELECT IF(
 (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
   AND table_name IN ('hr_local_source_capture','hr_local_source_family','hr_local_source_member'))=3
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
   AND table_name='hr_local_source_member' AND column_name IN ('capture_id','family_no','ordinal_no','opaque_ref','version_digest','link_listing','link_pair','local_kind','locators_json'))=9
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
   AND table_name='hr_local_source_member' AND referenced_table_name='hr_local_source_family')=2
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
   AND table_name='hr_local_source_family' AND referenced_table_name='hr_local_source_capture')=1,1,0);
