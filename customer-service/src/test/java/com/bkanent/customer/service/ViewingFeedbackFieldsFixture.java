package com.bkanent.customer.service;

import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

final class ViewingFeedbackFieldsFixture {
    private ViewingFeedbackFieldsFixture() {}

    static void install(DataSource db) throws Exception {
        Path migration = Path.of("sql/migrations/20261228_customer_viewing_feedback_fields.sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        ViewingLifecycleFixture.install(db);
        var matcher = Pattern.compile("'(ALTER TABLE ([a-z_]+) ADD COLUMN [^']+)', 'SELECT 1'").matcher(Files.readString(migration));
        var jdbc = new JdbcTemplate(db);
        boolean mysql;
        try (var conn=db.getConnection()) {
            mysql=conn.getMetaData().getDatabaseProductName().contains("MySQL");
        }
        installRelistedGap(db,jdbc,mysql,migration.resolveSibling("20261228_customer_viewing_relisted_gap.sql"));
        while (matcher.find()) {
            if (mysql) {
                // 原生夹具只使用当前独立数据库，不能切换到受管的 bk_customer。
                jdbc.execute(matcher.group(1));
            } else if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME=?)
                    """, Boolean.class, matcher.group(2).toUpperCase(java.util.Locale.ROOT)))) {
                // H2 逐句执行同一受管 ALTER 的字段与 CHECK，而非另行创造简化约束。
                for (var statement : matcher.group(1).split(", ADD CONSTRAINT ")) {
                    jdbc.execute(statement.startsWith("ALTER TABLE") ? statement
                            : "ALTER TABLE " + matcher.group(2) + " ADD CONSTRAINT " + statement);
                }
            }
        }
    }

    private static void installRelistedGap(DataSource db,JdbcTemplate jdbc,boolean mysql,Path migration) throws Exception {
        String ddl=Files.readString(migration).replaceAll("(?m)^--.*$", "");
        for(String block:ddl.split(";")){
            if(block.isBlank())continue;
            var alter=Pattern.compile("(?s)\\s*ALTER TABLE ([a-z_]+)\\s+DROP CHECK ([a-z_]+),\\s+(ADD CONSTRAINT .+)").matcher(block);
            if(!alter.matches())throw new IllegalArgumentException("缺少准确实看分类迁移");
            String table=alter.group(1), name=alter.group(2);
            if(mysql){
                // 历史月原生夹具手建过两张原事实表；缺旧约束时只补同一新约束，不删除不存在的约束。
                boolean exists=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?)",Boolean.class,table));
                if(!exists)continue;
                boolean constraint=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE() AND TABLE_NAME=? AND CONSTRAINT_NAME=?)",
                        Boolean.class,table,name));
                jdbc.execute(constraint?block:"ALTER TABLE "+table+" "+alter.group(3));
                continue;
            }
            boolean exists=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME=?)",
                    Boolean.class,table.toUpperCase(java.util.Locale.ROOT)));
            if(!exists)continue;
            boolean constraint=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS WHERE TABLE_NAME=? AND CONSTRAINT_NAME=?)",
                    Boolean.class,table.toUpperCase(java.util.Locale.ROOT),name.toUpperCase(java.util.Locale.ROOT)));
            if(constraint)jdbc.execute("ALTER TABLE "+table+" DROP CONSTRAINT "+name);
            jdbc.execute("ALTER TABLE "+table+" "+alter.group(3));
        }
    }
}
