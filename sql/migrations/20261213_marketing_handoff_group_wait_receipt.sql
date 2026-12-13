-- 双图待确认以完整 mgd- 原终审键入账，不改写单图 UUID 或任何历史回执。
ALTER TABLE marketing_handoff_work_receipt
    DROP CHECK ck_mhwr_receipt_kind_v6,
    ADD CONSTRAINT ck_mhwr_receipt_kind_v7 CHECK (
        (item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ','CASE_MQ'))
        OR (item_kind='QUEUE_LOSS' AND CHAR_LENGTH(work_ref)=38)
        OR (item_kind='LISTING_WAIT' AND CHAR_LENGTH(work_ref)=36)
        OR (item_kind='CASE_WAIT' AND (CHAR_LENGTH(work_ref)=36
            OR (CHAR_LENGTH(work_ref)=40 AND LEFT(work_ref,4)='mgd-')))
    );
