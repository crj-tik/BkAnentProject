SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='store_review_matter'
   AND column_name IN ('company_id','store_org_id') AND is_nullable='YES')=2
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='store_review_plan_revision'
   AND column_name IN ('owner_actor_id','due_at') AND is_nullable='YES')=2
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='store_review_action'
   AND column_name IN ('owner_actor_id','due_at') AND is_nullable='YES')=2
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='store_review_evidence'
   AND column_name='diagnosis_revision' AND is_nullable='YES')=1
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='store_review_action'
   AND index_name='idx_review_action_owner' AND seq_in_index=1 AND column_name='owner_actor_id')=1,
  1,0);
