-- 只追加未提交签约草稿的收讫类别；原待审签约与台账唯一性不变。
ALTER TABLE marketing_handoff_listing_supplement_receipt
    DROP CHECK chk_listing_supplement_kind,
    ADD CONSTRAINT chk_listing_supplement_kind
        CHECK (item_kind IN ('LISTING_PENDING_SIGNING','LISTING_UNSUBMITTED_SIGNING_DRAFT'));
