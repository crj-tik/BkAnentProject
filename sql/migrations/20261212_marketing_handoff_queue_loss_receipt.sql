-- 只扩展逐图位失权的收讫类别，保留原投递和各类旧回执。
ALTER TABLE marketing_handoff_work_receipt
    DROP CHECK ck_mhwr_receipt_kind_v3,
    ADD CONSTRAINT ck_mhwr_receipt_kind_v4 CHECK (
        (item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ','CASE_MQ'))
        OR (item_kind='QUEUE_LOSS' AND CHAR_LENGTH(work_ref)=38)
    );
