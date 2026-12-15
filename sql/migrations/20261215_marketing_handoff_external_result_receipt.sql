-- 只扩站内签收的结果核实类型；原分类、授权、回执不重写。
ALTER TABLE marketing_handoff_work_receipt
    DROP CHECK ck_mhwr_receipt_kind_v8,
    ADD CONSTRAINT ck_mhwr_receipt_kind_v9 CHECK (
        (item_kind IN ('TRADE_DRAFT','SITE_LOSS','LISTING_MQ','CASE_MQ'))
        OR (item_kind='WORKFLOW_DRAFT' AND CHAR_LENGTH(work_ref)=40 AND LEFT(work_ref,4)='mwd-')
        OR (item_kind='QUEUE_LOSS' AND CHAR_LENGTH(work_ref)=38)
        OR (item_kind IN ('LISTING_WAIT','EXTERNAL_RESULT') AND CHAR_LENGTH(work_ref)=36)
        OR (item_kind='CASE_WAIT' AND (CHAR_LENGTH(work_ref)=36
            OR (CHAR_LENGTH(work_ref)=40 AND LEFT(work_ref,4)='mgd-')))
    );
