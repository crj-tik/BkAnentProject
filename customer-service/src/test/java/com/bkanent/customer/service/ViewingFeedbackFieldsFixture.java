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
}
