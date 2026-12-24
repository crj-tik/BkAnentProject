package com.bkanent.rag.evaluation;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 只为 T22 装配账本。池内外分别计量借用与物理建连，不计造数和核对统计的连接。 */
final class RagLoadLedger implements AutoCloseable {
    private final AtomicLong opened = new AtomicLong();
    private final HikariDataSource pool;
    final DataSource source;

    RagLoadLedger(DataSource db, boolean pooled) throws SQLException {
        var physical = new DelegatingDataSource(db) {
            @Override public Connection getConnection() throws SQLException {
                var connection = super.getConnection();
                opened.incrementAndGet();
                return connection;
            }
        };
        if (pooled) {
            var config = new HikariConfig();
            config.setDataSource(physical);
            config.setMaximumPoolSize(10);
            config.setConnectionTimeout(5000);
            config.setInitializationFailTimeout(-1);
            pool = new HikariDataSource(config);
            try {
                // 两版先借满同等大小的池，避免把异步启动计入任何一方的请求。
                var held = new ArrayList<Connection>();
                try {
                    for (int i = 0; i < pool.getMaximumPoolSize(); i++) held.add(pool.getConnection());
                } finally {
                    for (var connection : held) connection.close();
                }
                assertEquals(pool.getMaximumPoolSize(), opened.get());
            } catch (SQLException | RuntimeException | Error failure) {
                pool.close();
                throw failure;
            }
        } else {
            pool = null;
        }
        source = pooled ? pool : physical;
    }

    long opened() { return opened.get(); }
    int size() { return pool == null ? 0 : pool.getMaximumPoolSize(); }

    void check(long before, long borrows) {
        if (pool != null) {
            assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections(), "账本连接未归还");
            assertEquals(0, pool.getHikariPoolMXBean().getThreadsAwaitingConnection());
        }
        assertEquals(pool == null ? borrows : 0, opened.get() - before, "物理建连次数异常");
    }

    @Override public void close() {
        if (pool != null) pool.close();
    }
}
