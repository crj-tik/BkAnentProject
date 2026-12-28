SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_viewing_lifecycle_event')=22
 AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
  AND table_name='customer_viewing_lifecycle_event' AND constraint_name IN
      ('uq_view_lifecycle_sequence','uq_view_lifecycle_request','ck_view_lifecycle_kind','ck_view_lifecycle_values','ck_view_lifecycle_class'))=5
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
  AND table_name='customer_viewing_lifecycle_event' AND index_name='ix_view_lifecycle_effective')=5
 AND (SELECT COUNT(*) FROM information_schema.views WHERE table_schema=DATABASE() AND table_name='customer_viewing_effective_time')=1,1,0);
