-- 允许先登记委托；不回填、不修改既有委托或原房源关联。
ALTER TABLE owner_entrust_record MODIFY COLUMN listing_id BIGINT NULL;
