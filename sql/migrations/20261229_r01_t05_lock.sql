-- 仅由工作台只读联调执行器单选一行。保留原始 FOR UPDATE，不授予数据写权。
GRANT LOCK TABLES ON `bk\_memory`.* TO 'r01_t05_memory'@'{{HOST}}';
REVOKE LOCK TABLES ON `bk\_memory`.* FROM 'r01_t05_memory'@'{{HOST}}';
