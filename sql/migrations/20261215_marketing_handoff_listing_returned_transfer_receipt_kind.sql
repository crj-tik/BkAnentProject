-- 只追加过户材料退回的收讫类别；现有三类、原回执和唯一键不变。
ALTER TABLE marketing_handoff_listing_supplement_receipt
    DROP CHECK chk_listing_supplement_kind,
    ADD CONSTRAINT chk_listing_supplement_kind
        CHECK (item_kind IN ('LISTING_PENDING_SIGNING','LISTING_UNSUBMITTED_SIGNING_DRAFT','LISTING_RETURNED_SIGNING','LISTING_RETURNED_TRANSFER'));
