package com.bkanent.customer.service;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

final class ViewingLifecycleFixture {
    private ViewingLifecycleFixture() {}

    static void install(DataSource ds) throws Exception {
        Path path=Path.of("sql/migrations/20261228_customer_viewing_lifecycle.sql");
        if(!Files.isRegularFile(path))path=Path.of("..").resolve(path);
        // 使用受管 DDL，只在隔离夹具的当前数据库内执行，绝不切换真实 bk_customer。
        String ddl=Files.readString(path).replace("USE bk_customer;","");
        new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8))).execute(ds);
    }
}
