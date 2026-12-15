-- 只追加当前营销审核事项类型，不变旧许可、回执和审核。
ALTER TABLE marketing_handoff_work_receipt
    DROP CHECK ck_mhwr_receipt_kind_v9,
    ADD CONSTRAINT ck_mhwr_receipt_kind_v10 CHECK (
        (item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ','CASE_MQ'))
        OR (item_kind='WORKFLOW_DRAFT' AND CHAR_LENGTH(work_ref)=40 AND LEFT(work_ref,4)='mwd-')
        OR (item_kind='QUEUE_LOSS' AND CHAR_LENGTH(work_ref)=38)
        OR (item_kind IN ('LISTING_WAIT','EXTERNAL_RESULT','PENDING_REVIEW') AND CHAR_LENGTH(work_ref)=36)
        OR (item_kind='CASE_WAIT' AND (CHAR_LENGTH(work_ref)=36
            OR (CHAR_LENGTH(work_ref)=40 AND LEFT(work_ref,4)='mgd-')))
    );
