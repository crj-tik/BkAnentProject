-- 退款独立申请、实际退回与经理确认；原佣金金额、费率、确认及发生月绝不覆盖。
CREATE TABLE IF NOT EXISTS listing_commission_refund_request (
 refund_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 commission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 commission_version BIGINT NOT NULL, commission_data_hash CHAR(64) NOT NULL,
 deal_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 listing_id BIGINT NOT NULL, company_id BIGINT NOT NULL, fee_side VARCHAR(8) NOT NULL,
 requested_amount_yuan DECIMAL(20,2) NOT NULL, reason VARCHAR(500) NOT NULL,
 requested_by BIGINT NOT NULL, requested_broker BIGINT NOT NULL, requested_ms BIGINT NOT NULL,
 request_data_hash CHAR(64) NOT NULL, version_no BIGINT NOT NULL, status VARCHAR(40) NOT NULL,
 approval_id CHAR(36) NULL, approved_by BIGINT NULL, approved_ms BIGINT NULL, decision_reason VARCHAR(500) NULL,
 decision_scope VARCHAR(16) NULL, approval_proof_hash CHAR(64) NULL,
 KEY ix_commission_refund_request_side(commission_id,status,requested_ms,refund_request_id),
 KEY ix_commission_refund_request_company(company_id,requested_ms,refund_request_id),
 UNIQUE KEY uk_commission_refund_approval(approval_id),
 FOREIGN KEY(commission_id) REFERENCES listing_commission_side(commission_id),
 CHECK(requested_amount_yuan>0 AND version_no>=1), CHECK(fee_side IN ('BUYER','SELLER')),
 CHECK(status IN ('PENDING_STORE_MANAGER','APPROVED','REJECTED','CONFIRMED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS listing_commission_refund_actual (
 refund_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 refund_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 commission_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 approval_id CHAR(36) NOT NULL,
 amount_yuan DECIMAL(20,2) NOT NULL, refunded_ms BIGINT NOT NULL, registered_ms BIGINT NOT NULL,
 registered_by BIGINT NOT NULL, registered_broker BIGINT NOT NULL, evidence_ref VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 refund_data_hash CHAR(64) NOT NULL, performance_month CHAR(7) NOT NULL,
 confirmation_id CHAR(36) NOT NULL, confirmed_ms BIGINT NOT NULL,
 verification_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, verification_source_kind VARCHAR(24) NOT NULL,
 verification_source VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, verification_request_hash CHAR(64) NOT NULL,
 verification_receipt_hash CHAR(64) NOT NULL, verification_verified_ms BIGINT NOT NULL, verification_valid_until_ms BIGINT NOT NULL,
 verification_audit_hash CHAR(64) NOT NULL,
 UNIQUE KEY uk_commission_refund_actual_request(refund_request_id), UNIQUE KEY uk_commission_refund_confirmation(confirmation_id),
 UNIQUE KEY uk_commission_refund_evidence(commission_id,evidence_ref),
 UNIQUE KEY uk_commission_refund_verification(verification_source,verification_id),
 FOREIGN KEY(refund_request_id) REFERENCES listing_commission_refund_request(refund_request_id),
 FOREIGN KEY(commission_id) REFERENCES listing_commission_side(commission_id),
 CHECK(amount_yuan>0 AND refunded_ms<=registered_ms AND verification_verified_ms>=registered_ms AND verification_verified_ms<=confirmed_ms AND verification_valid_until_ms>confirmed_ms AND verification_valid_until_ms-verification_verified_ms<=10000)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS listing_commission_refund_action (
 decision_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 operator_user_id BIGINT NOT NULL, request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 command_hash CHAR(64) NOT NULL, kind VARCHAR(40) NOT NULL,
 refund_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 refund_id CHAR(36) NULL, reviewed_version BIGINT NOT NULL, resulting_version BIGINT NOT NULL,
 fact_hash CHAR(64) NOT NULL, result_status VARCHAR(40) NOT NULL, decided_ms BIGINT NOT NULL,
 UNIQUE KEY uk_commission_refund_action_request(operator_user_id,request_id),
 UNIQUE KEY uk_commission_refund_action_version(refund_request_id,resulting_version),
 FOREIGN KEY(refund_request_id) REFERENCES listing_commission_refund_request(refund_request_id),
 CHECK(resulting_version=reviewed_version+1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
