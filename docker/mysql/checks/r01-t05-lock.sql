-- 库名的下划线必须逐字匹配，避免通配到另一库。
SELECT COUNT(*)={{EXPECTED}} AND COUNT(*)=COUNT(CASE WHEN Db=CONCAT('bk',CHAR(92),'_memory') AND Lock_tables_priv='Y' THEN 1 END)
FROM mysql.db WHERE User='r01_t05_memory' AND Host='{{HOST}}';
