-- 入队不等于渠道已发；保留原渠道状态和历史记录。
ALTER TABLE marketing_publication_delivery_attempt DROP CONSTRAINT ck_marketing_delivery_lifecycle;
ALTER TABLE marketing_publication_delivery_attempt ADD CONSTRAINT ck_marketing_delivery_lifecycle CHECK (
    (status = 'PENDING' AND attempt_version = 1 AND lease_token IS NULL AND lease_expires_at IS NULL AND recorded_at IS NULL)
    OR (status = 'CLAIMED' AND attempt_version = 2 AND lease_token IS NOT NULL AND lease_expires_at IS NOT NULL AND recorded_at IS NULL)
    OR ((status IN ('SUCCEEDED','FAILED','OUTCOME_UNKNOWN') OR (status = 'ENQUEUED' AND platform = 'PUBLICATION_MQ'))
        AND attempt_version = 3 AND lease_token IS NULL AND lease_expires_at IS NOT NULL AND recorded_at IS NOT NULL)
);
