SELECT IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_customer'
    AND table_name='customer_listing_inquiry' AND column_name='verification_generation'
    AND data_type='bigint' AND is_nullable='NO' AND column_default='0')=1,1,0);
