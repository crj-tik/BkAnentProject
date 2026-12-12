SELECT IF(
    (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index)
       FROM information_schema.statistics
      WHERE table_schema=DATABASE() AND table_name='marketing_publication_delivery_attempt'
        AND index_name='idx_mh_listing_mq_target') = 'platform,account_id,content_id,attempt_id', 1, 0);
