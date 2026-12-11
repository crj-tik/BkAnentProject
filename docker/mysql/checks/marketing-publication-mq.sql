SELECT IF(COUNT(*)=1,1,0)
FROM information_schema.check_constraints
WHERE constraint_schema=DATABASE()
  AND constraint_name='ck_marketing_delivery_lifecycle'
  AND check_clause LIKE '%ENQUEUED%'
  AND check_clause LIKE '%PUBLICATION_MQ%';
