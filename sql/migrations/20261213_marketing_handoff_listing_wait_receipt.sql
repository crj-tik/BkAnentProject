-- 待确认的在售计划独立记原计划 UUID；不改变已投递消息和旧回执。
ALTER TABLE marketing_handoff_work_receipt
    DROP CHECK ck_mhwr_receipt_kind_v4,
    ADD CONSTRAINT ck_mhwr_receipt_kind_v5 CHECK (
        (item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ','CASE_MQ'))
        OR (item_kind='QUEUE_LOSS' AND CHAR_LENGTH(work_ref)=38)
        OR (item_kind='LISTING_WAIT' AND CHAR_LENGTH(work_ref)=36)
    );
