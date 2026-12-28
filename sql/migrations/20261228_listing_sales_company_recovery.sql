-- 仅一次登记疑似持有真实旧日店原证的NULL公司签约；运行态逐笔核验原证完整性，不遍历正常业务。
CREATE TABLE IF NOT EXISTS listing_sales_company_recovery (
 signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 listing_id BIGINT NOT NULL,
 state VARCHAR(24) NOT NULL,
 original_company_id BIGINT NULL,
 candidate_source_kind VARCHAR(24) NOT NULL,
 candidate_company_id BIGINT NULL,
 candidate_receipt_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
 candidate_proof_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
 recovered_company_id BIGINT NULL,
 source_kind VARCHAR(24),
 source_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
 created_ms BIGINT NOT NULL,
 recovered_ms BIGINT,
 reason_code VARCHAR(40),
 attempts INT NOT NULL DEFAULT 0,
 next_attempt_ms BIGINT NOT NULL DEFAULT 0,
 KEY idx_listing_company_recovery_pending(state,next_attempt_ms,created_ms,signing_id),
 CONSTRAINT chk_listing_company_recovery_state CHECK (state IN ('PENDING','RECOVERED','BLOCKED_SOURCE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO listing_sales_company_recovery(signing_id,listing_id,state,original_company_id,created_ms,candidate_source_kind,candidate_company_id,candidate_receipt_digest,candidate_proof_hash)
SELECT r.signing_id,d.listing_id,'PENDING',NULL,r.registered_ms,
 CASE WHEN s.signing_id IS NOT NULL AND c.signing_id IS NULL THEN 'SINGLE'
      WHEN c.signing_id IS NOT NULL AND s.signing_id IS NULL THEN 'DUAL' ELSE 'CONFLICT' END,
 CASE WHEN s.signing_id IS NOT NULL AND c.signing_id IS NULL THEN s.company_id
      WHEN c.signing_id IS NOT NULL AND s.signing_id IS NULL THEN c.company_id ELSE NULL END,
 CASE WHEN s.signing_id IS NOT NULL AND c.signing_id IS NULL THEN s.receipt_digest
      WHEN c.signing_id IS NOT NULL AND s.signing_id IS NULL THEN c.receipt_digest ELSE NULL END,
 CASE WHEN s.signing_id IS NOT NULL AND c.signing_id IS NULL THEN SHA2(CONCAT_WS('|',s.signing_id,s.draft_id,s.hold_id,s.listing_id,s.listing_version,s.declaration_digest,s.party_proof_digest,s.business_date,s.company_id,s.actor_user_id,s.broker_id,s.attributed_membership_id,s.attributed_store_org_id,s.attributed_store_business_id,s.attributed_mapping_version,s.current_membership_id,s.current_store_org_id,s.current_store_business_id,s.current_mapping_version,s.command_id,s.operation_digest,s.ingress_body_hash,s.receipt_digest,s.verified_at_epoch,s.draft_digest),256)
      WHEN c.signing_id IS NOT NULL AND s.signing_id IS NULL THEN SHA2(CONCAT_WS('|',c.signing_id,c.draft_id,c.hold_id,c.listing_id,c.listing_version,c.declaration_digest,c.party_proof_digest,c.business_date,c.company_id,c.actor_user_id,c.broker_id,c.attributed_membership_id,c.attributed_store_org_id,c.attributed_store_business_id,c.attributed_mapping_version,c.current_membership_id,c.current_store_org_id,c.current_store_business_id,c.current_mapping_version,c.command_id,c.operation_digest,c.ingress_body_hash,c.receipt_digest,c.verified_at_epoch,c.collaboration_id,c.collaboration_version,c.invitation_digest),256)
      ELSE NULL END
FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
LEFT JOIN listing_signing_single_submission_day_store_origin s ON s.signing_id=r.signing_id
LEFT JOIN listing_signing_collab_registration_day_store_origin c ON c.signing_id=r.signing_id
WHERE r.registered_company_id IS NULL AND (s.signing_id IS NOT NULL OR c.signing_id IS NOT NULL)
ON DUPLICATE KEY UPDATE signing_id=listing_sales_company_recovery.signing_id;
