-- 只插入隔离身份测试的基础档案，不覆盖或预置核验凭据。
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted)
VALUES (70001,'OWNER','隔离合成业主','00000000000',401,103,0);
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted)
VALUES (70002,'CUSTOMER','隔离合成买方','00000000001',403,105,0);
