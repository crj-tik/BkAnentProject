-- Lease background sends without holding a DB lock over RPC. Receipt is the confirmed inbox row ID.
CREATE TABLE IF NOT EXISTS marketing_derivative_notice_delivery (
    publication_id CHAR(36) NOT NULL PRIMARY KEY,
    attempt_id CHAR(36) NOT NULL,
    lease_until TIMESTAMP(6) NOT NULL,
    notification_id BIGINT NULL,
    acknowledged_at TIMESTAMP(6) NULL,
    CONSTRAINT fk_deriv_notice_delivery_pending FOREIGN KEY (publication_id)
        REFERENCES marketing_derivative_notice_pending(publication_id),
    CONSTRAINT ck_deriv_notice_delivery_ack CHECK (
        (notification_id IS NULL AND acknowledged_at IS NULL)
        OR (notification_id IS NOT NULL AND notification_id>0 AND acknowledged_at IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
