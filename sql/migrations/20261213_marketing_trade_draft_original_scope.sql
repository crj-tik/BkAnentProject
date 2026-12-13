-- 只保存新稿确切写入证据，不为旧修订猜补原组织。
CREATE TABLE IF NOT EXISTS marketing_trade_draft_original_scope (
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    department_id BIGINT NOT NULL,
    content_digest BINARY(32) NOT NULL,
    PRIMARY KEY (draft_id,revision),
    CONSTRAINT fk_mtdos_revision FOREIGN KEY (draft_id,revision) REFERENCES marketing_trade_draft_revision(draft_id,revision),
    CONSTRAINT ck_mtdos_scope CHECK (actor_user_id>0 AND company_id>0 AND department_id>0 AND revision>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
