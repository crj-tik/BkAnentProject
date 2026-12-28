-- 不回填旧文本或星级，保留原行程与所有既有反馈。独立 DDL 可重试。
USE bk_customer;

SET @rating_sql=IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_actual_viewing_item' AND column_name='rating')=0,
 'ALTER TABLE customer_actual_viewing_item ADD COLUMN rating TINYINT NULL, ADD CONSTRAINT ck_viewing_item_rating CHECK (rating BETWEEN 1 AND 5)', 'SELECT 1');
PREPARE rating_ddl FROM @rating_sql;
EXECUTE rating_ddl;
DEALLOCATE PREPARE rating_ddl;

SET @rating_sql=IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_temporary_actual_viewing_item' AND column_name='rating')=0,
 'ALTER TABLE customer_temporary_actual_viewing_item ADD COLUMN rating TINYINT NULL, ADD CONSTRAINT ck_temp_view_item_rating CHECK (rating BETWEEN 1 AND 5)', 'SELECT 1');
PREPARE rating_ddl FROM @rating_sql;
EXECUTE rating_ddl;
DEALLOCATE PREPARE rating_ddl;

SET @rating_sql=IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_actual_viewing_feedback' AND column_name='rating')=0,
 'ALTER TABLE customer_actual_viewing_feedback ADD COLUMN rating TINYINT NULL, ADD CONSTRAINT ck_viewing_feedback_rating CHECK (rating BETWEEN 1 AND 5)', 'SELECT 1');
PREPARE rating_ddl FROM @rating_sql;
EXECUTE rating_ddl;
DEALLOCATE PREPARE rating_ddl;

SET @rating_sql=IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_temporary_actual_viewing_feedback' AND column_name='rating')=0,
 'ALTER TABLE customer_temporary_actual_viewing_feedback ADD COLUMN rating TINYINT NULL, ADD CONSTRAINT ck_temp_view_feedback_rating CHECK (rating BETWEEN 1 AND 5)', 'SELECT 1');
PREPARE rating_ddl FROM @rating_sql;
EXECUTE rating_ddl;
DEALLOCATE PREPARE rating_ddl;

SET @rating_sql=IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_actual_viewing_feedback' AND column_name='patch_mask')=0,
 'ALTER TABLE customer_actual_viewing_feedback ADD COLUMN patch_mask TINYINT NULL, ADD CONSTRAINT ck_view_feedback_patch CHECK (patch_mask BETWEEN 1 AND 7)', 'SELECT 1');
PREPARE rating_ddl FROM @rating_sql;
EXECUTE rating_ddl;
DEALLOCATE PREPARE rating_ddl;

SET @rating_sql=IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_temporary_actual_viewing_feedback' AND column_name='patch_mask')=0,
 'ALTER TABLE customer_temporary_actual_viewing_feedback ADD COLUMN patch_mask TINYINT NULL, ADD CONSTRAINT ck_temp_feedback_patch CHECK (patch_mask BETWEEN 1 AND 7)', 'SELECT 1');
PREPARE rating_ddl FROM @rating_sql;
EXECUTE rating_ddl;
DEALLOCATE PREPARE rating_ddl;
