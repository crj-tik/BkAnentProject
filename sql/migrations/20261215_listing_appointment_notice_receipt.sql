-- 老历史无独立站内消息回执，不猜补历史送达号。
ALTER TABLE listing_signing_appointment_cancellation
    ADD COLUMN notice_receipt_id BIGINT NULL,
    ADD CONSTRAINT ck_lsac_notice_receipt CHECK (
        notice_receipt_id IS NULL OR (notice_status='DELIVERED' AND notice_receipt_id>0)
    );
