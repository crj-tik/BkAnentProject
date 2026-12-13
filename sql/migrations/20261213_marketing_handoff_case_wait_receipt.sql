-- 成交待确认仅按原单图终审 UUID 签收，不改历史回执、投递或随机号账本。
ALTER TABLE marketing_handoff_work_receipt
    DROP CHECK ck_mhwr_receipt_kind_v5,
    ADD CONSTRAINT ck_mhwr_receipt_kind_v6 CHECK (
        (item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ','CASE_MQ'))
        OR (item_kind='QUEUE_LOSS' AND CHAR_LENGTH(work_ref)=38)
        OR (item_kind IN ('LISTING_WAIT','CASE_WAIT') AND CHAR_LENGTH(work_ref)=36)
    );
