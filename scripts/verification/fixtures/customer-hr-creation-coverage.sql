-- 仅隔离前向来源，不进生产迁移，也不从旧资料补填来源。
CREATE TABLE customer_hr_creation_coverage (
    item_kind VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    resource_id BIGINT NOT NULL,
    profile_id BIGINT NOT NULL,
    inquiry_id BIGINT NULL,
    company_id BIGINT NULL,
    operation_actor_id BIGINT NOT NULL,
    asset_owner_at_create BIGINT NULL,
    original_store_id BIGINT NULL,
    ingress_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    source_primary_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    source_secondary_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    recorded_ms BIGINT NOT NULL,
    PRIMARY KEY(item_kind,resource_id),
    KEY idx_chr_creation_actor(operation_actor_id,item_kind,resource_id),
    KEY idx_chr_creation_owner(asset_owner_at_create,item_kind,resource_id),
    CONSTRAINT fk_chr_creation_profile FOREIGN KEY(profile_id) REFERENCES customer_profile(id),
    CONSTRAINT fk_chr_creation_inquiry FOREIGN KEY(inquiry_id) REFERENCES customer_listing_inquiry(id),
    CONSTRAINT chk_chr_creation_kind CHECK (profile_id>0 AND resource_id>0 AND operation_actor_id>0 AND recorded_ms>0 AND
      ((item_kind='PROFILE' AND resource_id=profile_id AND inquiry_id IS NULL) OR
       (item_kind='INQUIRY' AND inquiry_id IS NOT NULL AND resource_id=inquiry_id))),
    CONSTRAINT chk_chr_creation_source CHECK (
      (original_store_id IS NULL AND source_primary_digest IS NULL AND source_secondary_digest IS NULL) OR
      (original_store_id IS NOT NULL AND original_store_id>0 AND company_id IS NOT NULL AND company_id>0
       AND asset_owner_at_create IS NOT NULL AND asset_owner_at_create=operation_actor_id AND ingress_digest IS NOT NULL
       AND source_primary_digest IS NOT NULL AND source_secondary_digest IS NOT NULL))
) ENGINE=InnoDB;
