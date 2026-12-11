package com.bkanent.agent.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.agent.config.DistributedAgentProperties;
import com.bkanent.agent.mapper.AgentAsyncTaskMapper;
import com.bkanent.agent.mapper.AgentAsyncWorkflowMapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SupervisorAsyncStartupReconciliationTest {
    private static final long ACTIVE_LEASE = Long.MAX_VALUE;
    private static final long STALE_LEASE = 1;
    private static final String ORIGINAL_ERROR = "original";
    private static final String RECOVERY_ERROR = "RECOVERED_AFTER_WORKER_RESTART";

    @Test
    void disabledStartupPreservesRowsAndEnabledStartupRequeuesOnlyOrphans() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "");
        try (var databaseLifetime = source.getConnection()) {
            var jdbc = new JdbcTemplate(source);
            setup(jdbc, "agent_async_task");
            setup(jdbc, "agent_async_workflow");

            var configuration = new MybatisConfiguration();
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(source);
            factory.setConfiguration(configuration);
            var session = new SqlSessionTemplate(factory.getObject());
            configuration.addMapper(AgentAsyncTaskMapper.class);
            configuration.addMapper(AgentAsyncWorkflowMapper.class);
            var properties = new DistributedAgentProperties();
            var tasks = new SupervisorAsyncTaskService(null, null, null, null, null, null, null,
                    session.getMapper(AgentAsyncTaskMapper.class), null, properties, null);
            var workflows = new SupervisorAsyncWorkflowService(null, null, null, null, null,
                    session.getMapper(AgentAsyncWorkflowMapper.class), null, properties, null);

            var originalTasks = jdbc.queryForList("SELECT * FROM agent_async_task ORDER BY id");
            var originalWorkflows = jdbc.queryForList("SELECT * FROM agent_async_workflow ORDER BY id");
            properties.getAsyncRuntime().setEnabled(false);
            tasks.reconcilePendingLocalTasks();
            workflows.reconcilePendingWorkflows();
            assertThat(jdbc.queryForList("SELECT * FROM agent_async_task ORDER BY id")).isEqualTo(originalTasks);
            assertThat(jdbc.queryForList("SELECT * FROM agent_async_workflow ORDER BY id")).isEqualTo(originalWorkflows);

            properties.getAsyncRuntime().setEnabled(true);
            long notBefore = System.currentTimeMillis();
            tasks.reconcilePendingLocalTasks();
            workflows.reconcilePendingWorkflows();
            verifyRecovered(jdbc, "agent_async_task", notBefore);
            verifyRecovered(jdbc, "agent_async_workflow", notBefore);
            assertThat(jdbc.queryForMap("SELECT * FROM agent_async_task WHERE id=5")).isEqualTo(originalTasks.get(4));
        }
    }

    private static void setup(JdbcTemplate jdbc, String table) {
        jdbc.execute("""
                CREATE TABLE %s (
                    id BIGINT PRIMARY KEY, mode VARCHAR(32), status VARCHAR(32), error_message VARCHAR(128),
                    lease_owner VARCHAR(64), lease_until_ms BIGINT, next_attempt_at_ms BIGINT,
                    finished_at_ms BIGINT, deleted INT NOT NULL DEFAULT 0
                )
                """.formatted(table));
        seed(jdbc, table, 1, "LOCAL", "RUNNING", STALE_LEASE);
        seed(jdbc, table, 2, "LOCAL", "RUNNING", null);
        seed(jdbc, table, 3, "LOCAL", "RUNNING", ACTIVE_LEASE);
        seed(jdbc, table, 4, "LOCAL", "COMPLETED", STALE_LEASE);
        if ("agent_async_task".equals(table)) {
            seed(jdbc, table, 5, "CHILD_AGENT", "RUNNING", STALE_LEASE);
        }
    }

    private static void seed(JdbcTemplate jdbc, String table, int id, String mode, String status, Long lease) {
        jdbc.update("INSERT INTO " + table + " VALUES (?, ?, ?, ?, 'original-worker', ?, 5, 8, 0)",
                id, mode, status, ORIGINAL_ERROR, lease);
    }

    private static void verifyRecovered(JdbcTemplate jdbc, String table, long notBefore) {
        assertThat(jdbc.queryForList("SELECT id FROM " + table + """
                 WHERE status='ACCEPTED' AND error_message=? AND lease_owner IS NULL AND lease_until_ms IS NULL
                 AND finished_at_ms IS NULL AND next_attempt_at_ms >= ? ORDER BY id
                """, Long.class, RECOVERY_ERROR, notBefore)).containsExactly(1L, 2L);
        assertThat(jdbc.queryForList("SELECT id FROM " + table + """
                 WHERE lease_owner='original-worker' AND error_message=? AND next_attempt_at_ms=5
                  AND ((id=3 AND status='RUNNING' AND lease_until_ms=?) OR
                       (id=4 AND status='COMPLETED' AND lease_until_ms=?)) ORDER BY id
                """, Long.class, ORIGINAL_ERROR, ACTIVE_LEASE, STALE_LEASE)).containsExactly(3L, 4L);
    }
}
