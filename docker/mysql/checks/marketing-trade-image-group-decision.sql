SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='marketing_trade_image_group_decision')=7
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
         WHERE constraint_schema=DATABASE() AND table_name='marketing_trade_image_group_decision'
           AND constraint_name IN ('PRIMARY','uq_trade_image_group_decision_id','uq_trade_image_group_decision_request',
                                   'fk_trade_image_group_decision_submission','ck_trade_image_group_decision_reason'))=5
    AND NOT EXISTS (SELECT 1 FROM marketing_trade_image_group_confirmation c
                    LEFT JOIN marketing_trade_image_group_decision d ON d.submission_id=c.submission_id
                    WHERE d.decision_id IS NULL OR d.decision_id<>c.confirmation_id OR d.decision_kind<>'CONFIRM'),
    1,0);
