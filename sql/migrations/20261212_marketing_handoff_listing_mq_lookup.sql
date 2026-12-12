-- 按真正的发布目标限制尝试核对范围，不扫描和锁定其他待发目标。
CREATE INDEX idx_mh_listing_mq_target
    ON marketing_publication_delivery_attempt(platform,account_id,content_id,attempt_id);
