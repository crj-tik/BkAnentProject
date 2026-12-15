-- 独立的复查请求代次；不改咨询的业务状态、负责人或既有核验事实。
SET @inquiry_verification_generation_ddl = IF(
    (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_customer'
      AND table_name='customer_listing_inquiry' AND column_name='verification_generation')=0,
    'ALTER TABLE customer_listing_inquiry ADD COLUMN verification_generation BIGINT NOT NULL DEFAULT 0',
    'SELECT 1');
PREPARE inquiry_verification_generation_stmt FROM @inquiry_verification_generation_ddl;
EXECUTE inquiry_verification_generation_stmt;
DEALLOCATE PREPARE inquiry_verification_generation_stmt;
