-- 只追加当前独立退回签约的收讫类别；原收讫、唯一键及旧权限保持不变。
ALTER TABLE marketing_handoff_listing_supplement_receipt
    DROP CHECK chk_listing_supplement_kind,
    ADD CONSTRAINT chk_listing_supplement_kind
        CHECK (item_kind IN ('LISTING_PENDING_SIGNING','LISTING_UNSUBMITTED_SIGNING_DRAFT','LISTING_RETURNED_SIGNING'));
