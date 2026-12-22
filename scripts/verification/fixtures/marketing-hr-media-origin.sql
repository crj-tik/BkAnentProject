-- 只在隔离套件安装。只追加原凭据，不修改图库、授权或旧记录。
CREATE TABLE marketing_hr_image_batch_origin (
 batch_id CHAR(36) PRIMARY KEY,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,author_user BIGINT NOT NULL,author_broker BIGINT NOT NULL,
 ingress_digest CHAR(64) NOT NULL,scope_digest CHAR(64) NOT NULL,
 CHECK(company_id>0 AND original_store>0 AND author_user>0 AND author_broker>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE marketing_hr_image_origin (
 image_uuid CHAR(36) PRIMARY KEY,kind VARCHAR(16) NOT NULL,producer_ref VARCHAR(128) NOT NULL,company_id BIGINT NOT NULL,original_store BIGINT NOT NULL,
 author_user BIGINT NOT NULL,author_broker BIGINT NOT NULL,base_hash CHAR(64) NOT NULL,ingress_digest CHAR(64) NOT NULL,
 scope_digest CHAR(64) NOT NULL,source_digest CHAR(64) NOT NULL,
 CHECK(kind IN ('ORIGINAL','DERIVATIVE') AND company_id>0 AND original_store>0 AND author_user>0 AND author_broker>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
