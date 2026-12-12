-- 在售 MQ 只收讫现有尝试。保持原私图、在审稿和站内失权回执不变。
ALTER TABLE marketing_handoff_work_receipt
    DROP CHECK ck_mhwr_kind,
    ADD CONSTRAINT ck_mhwr_receipt_kind_v2 CHECK (item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ'));
