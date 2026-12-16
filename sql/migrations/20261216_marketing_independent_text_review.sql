-- 独立原稿的站内显式送审和人工决定，不是发布许可或隐私证明。
CREATE TABLE IF NOT EXISTS marketing_independent_text_review (
    review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    work_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    original_revision BIGINT NOT NULL,
    original_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    submit_command_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    submit_scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    submitted_ms BIGINT NOT NULL,
    PRIMARY KEY(review_id),
    CONSTRAINT uq_independent_text_review_work UNIQUE(work_id),
    CONSTRAINT uq_independent_text_submit_command UNIQUE(company_id,actor_user_id,submit_command_id),
    CONSTRAINT fk_independent_text_review_work FOREIGN KEY(work_id) REFERENCES marketing_independent_text_draft(work_id),
    CONSTRAINT chk_independent_text_review CHECK (company_id>0 AND actor_user_id>0 AND original_revision=1 AND submitted_ms>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS marketing_independent_text_review_decision (
    review_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    decision_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    company_id BIGINT NOT NULL,
    reviewer_user_id BIGINT NOT NULL,
    decision_command_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    decision_code VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    return_reason VARCHAR(240) NOT NULL,
    command_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    decided_scope_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    decided_ms BIGINT NOT NULL,
    PRIMARY KEY(review_id),
    CONSTRAINT uq_independent_text_review_decision UNIQUE(decision_id),
    CONSTRAINT uq_independent_text_decision_command UNIQUE(company_id,reviewer_user_id,decision_command_id),
    CONSTRAINT fk_independent_text_review_decision FOREIGN KEY(review_id) REFERENCES marketing_independent_text_review(review_id),
    CONSTRAINT chk_independent_text_review_decision CHECK (company_id>0 AND reviewer_user_id>0 AND decided_ms>0 AND (
        (decision_code='APPROVE' AND CHAR_LENGTH(return_reason)=0)
        OR (decision_code='RETURN_FOR_CHANGES' AND CHAR_LENGTH(return_reason)>0)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
