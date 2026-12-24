-- 人员可以有两种业务角色；角色集合从可核已保留源关联派生，不重复持久化经办或建造全局负责人。
CREATE OR REPLACE SQL SECURITY INVOKER VIEW customer_person_role AS
SELECT DISTINCT s.person_id,s.role_code
FROM customer_person_source s
JOIN customer_person person ON person.person_id=s.person_id
JOIN customer_profile p ON p.id=s.profile_id AND p.deleted=0
JOIN customer_profile_role r ON r.profile_id=p.id AND r.role_code=s.role_code
WHERE s.role_code IN ('CUSTOMER','OWNER')
 AND s.role_code=UPPER(p.profile_type)
 AND r.owner_user_id <=> p.owner_user_id AND r.broker_id <=> p.broker_id AND r.role_version>=1
 AND (SELECT COUNT(*) FROM customer_profile_role rr WHERE rr.profile_id=p.id)=1;
