-- 成交单图和双图共用独立签收类别，不改既有在售或其他回执。
ALTER TABLE marketing_handoff_work_receipt
    DROP CHECK ck_mhwr_receipt_kind_v2,
    ADD CONSTRAINT ck_mhwr_receipt_kind_v3 CHECK (item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ','CASE_MQ'));
