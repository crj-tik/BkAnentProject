SELECT
 (SELECT COUNT(*) FROM information_schema.VIEWS WHERE TABLE_SCHEMA='bk_customer'
    AND TABLE_NAME='customer_person_role' AND SECURITY_TYPE='INVOKER')=1
 AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_customer' AND TABLE_NAME='customer_person_role')=2
 AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_customer' AND TABLE_NAME='customer_person_role'
    AND COLUMN_NAME IN ('person_id','role_code'))=2
 AND NOT EXISTS(SELECT 1 FROM bk_customer.customer_person_role r
    WHERE r.role_code NOT IN ('CUSTOMER','OWNER')
      OR NOT EXISTS(SELECT 1 FROM bk_customer.customer_person_source s
      JOIN bk_customer.customer_profile p ON p.id=s.profile_id AND p.deleted=0
      JOIN bk_customer.customer_profile_role rr ON rr.profile_id=p.id AND rr.role_code=s.role_code
      WHERE s.person_id=r.person_id AND s.role_code=r.role_code AND UPPER(p.profile_type)=r.role_code
        AND rr.owner_user_id <=> p.owner_user_id AND rr.broker_id <=> p.broker_id AND rr.role_version>=1
        AND (SELECT COUNT(*) FROM bk_customer.customer_profile_role x WHERE x.profile_id=p.id)=1))
 AND NOT EXISTS(SELECT 1 FROM bk_customer.customer_person_source s
    JOIN bk_customer.customer_profile p ON p.id=s.profile_id AND p.deleted=0
    JOIN bk_customer.customer_profile_role rr ON rr.profile_id=p.id AND rr.role_code=s.role_code
    WHERE UPPER(p.profile_type)=s.role_code AND rr.owner_user_id <=> p.owner_user_id AND rr.broker_id <=> p.broker_id AND rr.role_version>=1
      AND (SELECT COUNT(*) FROM bk_customer.customer_profile_role x WHERE x.profile_id=p.id)=1
      AND NOT EXISTS(SELECT 1 FROM bk_customer.customer_person_role r WHERE r.person_id=s.person_id AND r.role_code=s.role_code));
