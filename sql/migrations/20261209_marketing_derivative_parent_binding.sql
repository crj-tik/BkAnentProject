-- Freeze the published parent and its actual authoring grant for a downstream application.
CREATE TABLE IF NOT EXISTS marketing_derivative_parent_binding (
    application_id VARCHAR(36) NOT NULL PRIMARY KEY,
    source_publication_id CHAR(36) NOT NULL,
    parent_grant_id VARCHAR(36) NOT NULL,
    CONSTRAINT fk_deriv_parent_application FOREIGN KEY (application_id)
        REFERENCES marketing_derivative_application(application_id),
    CONSTRAINT fk_deriv_parent_publication FOREIGN KEY (source_publication_id)
        REFERENCES marketing_root_derivative_publication(publication_id),
    CONSTRAINT fk_deriv_parent_grant FOREIGN KEY (parent_grant_id)
        REFERENCES marketing_derivative_root_grant(grant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
