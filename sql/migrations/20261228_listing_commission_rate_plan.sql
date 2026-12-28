-- 正式签约前按侧保存原提报、审核回执及一次性冻结事实；旧佣金不回填。
CREATE TABLE IF NOT EXISTS listing_commission_rate_proposal (
 proposal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 listing_id BIGINT NOT NULL, source_kind VARCHAR(16) NOT NULL, source_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_version BIGINT NOT NULL, fee_side VARCHAR(8) NOT NULL, requested_version BIGINT NOT NULL, company_id BIGINT NOT NULL,
 handler_actor BIGINT NOT NULL, handler_broker BIGINT NOT NULL, store_membership BIGINT NOT NULL,
 store_org BIGINT NOT NULL, store_business BIGINT NOT NULL, store_mapping BIGINT NOT NULL,
 rate_bps INT NOT NULL, reason VARCHAR(500) NOT NULL, proposal_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 requested_ms BIGINT NOT NULL, request_proof_hash CHAR(64) NOT NULL,
 reviewer_user_id BIGINT NULL, reviewed_ms BIGINT NULL, review_reason VARCHAR(500) NULL, approved BOOLEAN NULL, review_proof_hash CHAR(64) NULL, review_scope VARCHAR(16) NULL, supervisor_relation_id CHAR(36) NULL, supervisor_relation_version BIGINT NULL,
 UNIQUE KEY uk_commission_rate_source_version(source_kind,source_id,fee_side,requested_version),
 KEY ix_commission_rate_queue(company_id,requested_ms,proposal_id),
 CHECK(rate_bps>=0 AND rate_bps<=10000), CHECK(requested_version>=1),
 CHECK(fee_side IN ('BUYER','SELLER')), CHECK(source_kind IN ('DRAFT','COLLABORATION')),
 CHECK(listing_id>0 AND company_id>0 AND handler_actor>0 AND handler_broker>0 AND store_membership>0 AND store_org>0 AND store_business>0 AND store_mapping>0),
 CHECK((approved IS NULL AND reviewer_user_id IS NULL AND reviewed_ms IS NULL AND review_reason IS NULL AND review_proof_hash IS NULL AND review_scope IS NULL AND supervisor_relation_id IS NULL AND supervisor_relation_version IS NULL)
 OR (approved IS NOT NULL AND reviewer_user_id IS NOT NULL AND reviewer_user_id<>handler_actor AND reviewed_ms>=requested_ms AND review_reason IS NOT NULL AND review_proof_hash IS NOT NULL AND ((review_scope='STORE' AND supervisor_relation_id IS NULL AND supervisor_relation_version IS NULL) OR (review_scope='SUPERVISOR' AND supervisor_relation_id IS NOT NULL AND supervisor_relation_version>0))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS listing_commission_rate_action (
 operator_user_id BIGINT NOT NULL, request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 decision_kind VARCHAR(24) NOT NULL, command_hash CHAR(64) NOT NULL,
 proposal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, reviewed_version BIGINT NOT NULL, resulting_version BIGINT NOT NULL,
 proposal_hash CHAR(64) NOT NULL, result_status VARCHAR(16) NOT NULL, decided_ms BIGINT NOT NULL,
 PRIMARY KEY(operator_user_id,request_id), UNIQUE KEY uk_commission_rate_action_version(proposal_id,resulting_version),
 CHECK(resulting_version=reviewed_version+1),
 FOREIGN KEY(proposal_id) REFERENCES listing_commission_rate_proposal(proposal_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS listing_commission_rate_frozen (
 source_kind VARCHAR(16) NOT NULL, source_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL, source_version BIGINT NOT NULL, signing_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 company_id BIGINT NOT NULL, buyer_version BIGINT NOT NULL, seller_version BIGINT NOT NULL,
 buyer_proposal_id CHAR(36) NULL, seller_proposal_id CHAR(36) NULL,
 buyer_rate_bps INT NOT NULL, seller_rate_bps INT NOT NULL, plan_hash CHAR(64) NOT NULL, supplied_plan_hash CHAR(64) NULL, frozen_ms BIGINT NOT NULL,
 PRIMARY KEY(source_kind,source_id), UNIQUE KEY uk_commission_rate_signing(signing_id),
 CHECK(buyer_rate_bps>=0 AND buyer_rate_bps<=10000), CHECK(seller_rate_bps>=0 AND seller_rate_bps<=10000)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
