-- 只持久化新 SAVE 被接受后的原店在岗证。无部门字段，不作为稿件归属、签收或办结。
CREATE TABLE IF NOT EXISTS auth_handoff_store_save_witness (
    receipt_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    draft_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    store_org_id BIGINT NOT NULL,
    membership_id BIGINT NOT NULL,
    store_revision BIGINT NOT NULL,
    permission_revision BIGINT NOT NULL,
    credential_epoch BIGINT NOT NULL,
    authority_key_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    proof_signature VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (receipt_hash),
    CONSTRAINT fk_ahssw_membership FOREIGN KEY (membership_id) REFERENCES auth_org_membership(id),
    CONSTRAINT ck_ahssw_scope CHECK (actor_user_id>0 AND company_id>0 AND store_org_id>0 AND membership_id>0
        AND store_revision>0 AND permission_revision>0 AND credential_epoch>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
