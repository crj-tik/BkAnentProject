SELECT IF(
    (SELECT COUNT(*) FROM information_schema.COLUMNS
       WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='marketing_trade_case_site_display'
         AND COLUMN_NAME IN ('display_id','decision_id','command_id','command_hash','snapshot_hash','publisher_id',
             'department_id','company_id','author_id','listing_id','listing_version','basis_ref','shown_at_ms',
             'void_confirmation_id','notice_id'))=15
    AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
          WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='marketing_trade_case_site_display'
             AND CONSTRAINT_NAME IN ('uq_trade_case_site_decision','uq_trade_case_site_command','fk_trade_case_site_decision',
                                      'ck_trade_case_site_original','ck_trade_case_site_notice'))=5,1,0);
