-- An exact old finding may start one new draft revision. Nothing from that finding approves the replacement.
CREATE TABLE IF NOT EXISTS marketing_trade_draft_correction (
    draft_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    source_packet_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_finding_id CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_revision BIGINT NOT NULL,
    PRIMARY KEY (draft_id,revision),
    CONSTRAINT uq_trade_draft_correction_finding UNIQUE (source_finding_id),
    CONSTRAINT fk_trade_draft_correction_edition FOREIGN KEY (draft_id,revision)
        REFERENCES marketing_trade_draft_revision(draft_id,revision),
    CONSTRAINT fk_trade_draft_correction_owner FOREIGN KEY (draft_id,actor_user_id)
        REFERENCES marketing_trade_draft(draft_id,actor_user_id),
    CONSTRAINT fk_trade_draft_correction_packet FOREIGN KEY (source_packet_id)
        REFERENCES marketing_trade_image_review_packet(packet_id),
    CONSTRAINT fk_trade_draft_correction_finding FOREIGN KEY (source_finding_id)
        REFERENCES marketing_trade_image_finding(finding_id),
    CONSTRAINT ck_trade_draft_correction_revision CHECK (revision=source_revision+1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
