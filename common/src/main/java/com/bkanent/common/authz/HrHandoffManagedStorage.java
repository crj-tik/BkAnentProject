package com.bkanent.common.authz;

import java.sql.SQLException;
import java.util.List;
import javax.sql.DataSource;

/** 只验证本业务库受管迁移的安装回执，不签发业务权限、不代替范围和原生围栏。 */
public final class HrHandoffManagedStorage {
    private HrHandoffManagedStorage() {}
    private record Migration(String id,String file,String check) { }

    public enum Domain {
        CUSTOMER("bk_customer", new Migration("customer-hr-case-storage-20261222-v1",
                "aa97b07ad55dace146e564113ca171feddb208256a7b32ed4fbd94482976677f",
                "666bebfa5804e8eff7607c78f86d54646191e47a78dabe50e7ff23c00bb71829")),
        LISTING("bk_listing", new Migration("listing-hr-case-storage-20261222-v1",
                "d43952137afbf4bfd4746bebada8cf93fc499b483d384926bf4f50994608d33d",
                "f178623d078c50b9ddccd2608d2ca448d8148a7a59d830e0162babbd5041d049"),
            new Migration("listing-hr-successor-handler-20261223-v1",
                "110c1ce08def75d81f9acb455eb954502789cb4601f76ede6488e0895ccce850",
                "75c8abe1d86f37c24d15825737e1a2e76d970e80f1fc8e2780dae0e081dff8c5")),
        AGENT("bk_agent", new Migration("agent-hr-case-storage-20261222-v1",
                "070f37bd5e2d92ce48e814f9f229216d1af76df6e5b231149b2280b5a943bfe5",
                "475728801509df0ed1c6c68a56e762016457abad12a6c72271e00456c2642399"),
            new Migration("agent-hr-current-member-20261223-v1",
                "de5c3476d135363f14c9a9d3c76508c61c455edb8476c17f2112227a256c27fa",
                "e93aa8ee984fb5d5ff1bc8357c38ef9786aa160469df2292e9c591d432fd32d0")),
        MARKETING("bk_marketing", new Migration("marketing-hr-station-mq-origin-20261222-v1",
                "1f17f83e667dcfb956e1fd3e4170dc536a666cf3bfa4bf2de6bfd9f221a5667d",
                "65e156280fa165d03b5dbbabeb40f3fe92712d39a13f685c7e58b4db61bae2b2"),
            new Migration("marketing-hr-case-storage-20261222-v1",
                "c4f173a690e2b36600b9b158621bc468a7cfdb265cd8e887ef405cb2f4d7692e",
                "fb1509b45029c507aaa6e8692a5b7dfcf49f4d85a49e2507992de63f9128ac07"),
            new Migration("marketing-hr-successor-responsibility-20261223-v1",
                "e07f1c485ced50394d4cc7e5efad3cc4a47dcbfbd5fe0756872ef5f537440030",
                "ab5b663a435dab7851cce29613422bdfc659c4c65be8fd5b856cc71c8fa1e750"));

        private final String schema;
        private final List<Migration> migrations;
        Domain(String schema,Migration... exact) {
            this.schema=schema;
            this.migrations=List.of(exact);
        }
    }

    /** 仅从已满足独立隔离 profile+开关的实际域 provider 调用。默认未启用时不获取 DB 连接。 */
    public static void require(DataSource source,Domain domain) {
        if(source==null||domain==null)throw unavailable();
        // 使用当前 provider 的数据源，不需要跨库权限，也不向部署账本写入、补齐或覆盖任何记录。
        try(var connection=source.getConnection()) {
            if(!domain.schema.equals(connection.getCatalog())
                    ||!"MySQL".equals(connection.getMetaData().getDatabaseProductName()))throw unavailable();
            try(var query=connection.prepareStatement(
                    "SELECT migration_id,file_sha256,check_sha256 FROM bk_schema_migration WHERE migration_id=?")) {
                query.setQueryTimeout(3);
                for(var migration:domain.migrations) {
                    query.setString(1,migration.id());
                    try(var rows=query.executeQuery()) {
                        // 最终再做 Java 完全相等，不依赖本库 collation，不接受漏项或改变过的检查证据。
                        if(!rows.next()||!migration.id().equals(rows.getString(1))||!migration.file().equals(rows.getString(2))
                                ||!migration.check().equals(rows.getString(3))||rows.next())throw unavailable();
                    }
                }
            }
        }catch(SQLException failure) {
            // 不暴露连接信息、SQL 异常消息、签名或客户数据。原生范围证明仍由原 provider 实时复核。
            throw unavailable();
        }
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("交接域受管迁移未就绪");
    }
}
