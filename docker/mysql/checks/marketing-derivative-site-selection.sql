SELECT IF(
    (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
        AND TABLE_NAME='marketing_draft_derivative_selection')=7
    AND (SELECT COUNT(*) FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE()
        AND (TABLE_NAME='marketing_draft_derivative_selection' AND CONSTRAINT_NAME IN
            ('fk_mdds_marketing_draft','fk_mdds_derivative_publication')
        OR TABLE_NAME='marketing_draft_image_selection' AND CONSTRAINT_NAME='fk_draft_image_selection_publication'))=3
    AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE()
        AND TABLE_NAME='marketing_draft_derivative_selection' AND CONSTRAINT_NAME='ck_mdds_exact_edition' AND CONSTRAINT_TYPE='CHECK')=1,
    1,0);
