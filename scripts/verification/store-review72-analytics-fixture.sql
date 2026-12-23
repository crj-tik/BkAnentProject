-- 仅供隔离 7.2 验收；同一份数据由原生 MySQL 和受控回调 H2 使用。
INSERT INTO employee_kpi_stat(id,employee_id,employee_name,store_name,region_name,stat_month,sale_deals,rental_deals,closed_deals,viewing_count,new_listings,new_customers,performance_amount,completion_rate,satisfaction_score,deleted) VALUES
(87007211,87007211,'REVIEW72-E1','REVIEW72-A','REVIEW72-R1','2031-07',2,1,3,12,5,8,1200.00,0.75,92.00,0),
(87007212,87007212,'REVIEW72-E2','REVIEW72-B','REVIEW72-R2','2031-07',1,0,1,8,3,4,300.00,0.40,80.00,0),
(87007213,87007213,'REVIEW72-OLD','REVIEW72-A','REVIEW72-R1','2031-06',9,0,9,9,9,9,9000.00,0.90,90.00,0),
(87007214,87007214,'REVIEW72-DELETED','REVIEW72-A','REVIEW72-R1','2031-07',9,0,9,9,9,9,9000.00,0.90,90.00,1);
INSERT INTO employee_daily_workload(id,employee_id,employee_name,store_name,region_name,stat_date,viewing_count,new_listings,new_customers,follow_up_count,deleted) VALUES
(87007221,87007211,'REVIEW72-E1','REVIEW72-A','REVIEW72-R1','2031-07-06',12,5,8,9,0),
(87007222,87007212,'REVIEW72-E2','REVIEW72-B','REVIEW72-R2','2031-07-06',8,3,4,6,0),
(87007223,87007211,'REVIEW72-E1','REVIEW72-A','REVIEW72-R1','2031-07-05',4,1,2,3,0);
INSERT INTO listing_turnover_stat(id,listing_id,listing_title,store_name,region_name,stat_month,listing_to_viewing_days,viewing_to_deal_days,total_turnover_days,turnover_status) VALUES
(87007231,87007231,'REVIEW72-L1','REVIEW72-A','REVIEW72-R1','2031-07',2,4,6,'DEAL'),
(87007232,87007232,'REVIEW72-L2','REVIEW72-B','REVIEW72-R2','2031-07',5,7,12,'DEAL'),
(87007233,87007233,'REVIEW72-L0','REVIEW72-A','REVIEW72-R1','2031-06',9,9,18,'DEAL');
INSERT INTO store_dashboard_snapshot(id,store_name,region_name,stat_date,active_listing_count,today_viewing_count,today_new_customer_count,today_deal_count,today_performance_amount,satisfaction_score) VALUES
(87007241,'REVIEW72-A','REVIEW72-R1','2031-07-05',9,4,2,1,400.00,88.00),
(87007242,'REVIEW72-A','REVIEW72-R1','2031-07-06',10,8,6,2,800.00,92.00),
(87007243,'REVIEW72-B','REVIEW72-R2','2031-07-06',7,8,4,1,300.00,80.00),
(87007244,'REVIEW72-A','REVIEW72-R1','2031-06-30',99,99,99,99,999.00,99.00);
