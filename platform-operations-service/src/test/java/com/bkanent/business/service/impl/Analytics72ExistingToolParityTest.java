package com.bkanent.business.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.business.config.AnalyticsRankingProperties;
import com.bkanent.business.config.AnalyticsRedisProperties;
import com.bkanent.business.config.PlatformOperationsToolConfiguration;
import com.bkanent.business.converter.BusinessConverter;
import com.bkanent.business.mapper.EmployeeDailyWorkloadMapper;
import com.bkanent.business.mapper.EmployeeKpiStatMapper;
import com.bkanent.business.mapper.ListingTurnoverStatMapper;
import com.bkanent.business.mapper.StoreDashboardSnapshotMapper;
import com.bkanent.business.mcp.PlatformOperationsAnalyticsMcpTools;
import com.bkanent.business.tool.AnalyticsTools;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.DelegationBinding;
import com.bkanent.common.mcp.authz.McpAuthorizationContract;
import com.bkanent.common.mcp.authz.McpAuthorizationScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class Analytics72ExistingToolParityTest {
    private static final String KPI = "business.kpi.read.all";
    private static final String DAILY = "business.workload.read.all";
    private static final String ASSESS = "business.assessment.calculate.all";
    private static final String RANK = "business.ranking.read.all";
    private static final String TURN = "business.turnover.read.all";
    private static final String STORE = "business.store-dashboard.read.all";

    @Test
    void currentAnalyticsCallbacksAndMcpBeanReadIdenticalNonEmptyStatistics() throws Exception {
        var root = Path.of(System.getProperty("maven.multiModuleProjectDirectory"));
        var schema = Files.readString(root.resolve("sql/migrations/20261029_platform_operations_schema.sql"));
        var fixture = root.resolve("scripts/verification/store-review72-analytics-fixture.sql");
        var ds = new DriverManagerDataSource("jdbc:h2:mem:analytics72-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        try {
            // 只把四张现有经营表的受管 DDL 转为 H2 方言；不修改生产 SQL。
            for (var table : List.of("employee_kpi_stat", "employee_daily_workload",
                    "listing_turnover_stat", "store_dashboard_snapshot")) {
                var statement = Pattern.compile("(?s)CREATE TABLE IF NOT EXISTS " + table
                        + " \\((.*?)\\) ENGINE=InnoDB").matcher(schema);
                assertThat(statement.find()).isTrue();
                jdbc.execute("CREATE TABLE " + table + " (" + statement.group(1)
                        .replaceAll(",\\s*KEY [^(]+\\([^)]*\\)", "") + ")");
            }
            try (var connection = ds.getConnection()) {
                ScriptUtils.executeSqlScript(connection, new FileSystemResource(fixture));
            }
            var mb = new MybatisConfiguration();
            mb.setMapUnderscoreToCamelCase(true);
            var builder = new MybatisSqlSessionFactoryBean();
            builder.setConfiguration(mb);
            builder.setDataSource(ds);
            var sessions = new SqlSessionTemplate(Objects.requireNonNull(builder.getObject()));
            for (var mapper : List.of(EmployeeKpiStatMapper.class, EmployeeDailyWorkloadMapper.class,
                    ListingTurnoverStatMapper.class, StoreDashboardSnapshotMapper.class)) mb.addMapper(mapper);
            var kpi = new KpiStatServiceImpl();
            var daily = new EmployeeDailyWorkloadServiceImpl();
            var turn = new ListingTurnoverStatServiceImpl();
            var store = new StoreDashboardSnapshotServiceImpl();
            ReflectionTestUtils.setField(kpi, "baseMapper", sessions.getMapper(EmployeeKpiStatMapper.class));
            ReflectionTestUtils.setField(daily, "baseMapper", sessions.getMapper(EmployeeDailyWorkloadMapper.class));
            ReflectionTestUtils.setField(turn, "baseMapper", sessions.getMapper(ListingTurnoverStatMapper.class));
            ReflectionTestUtils.setField(store, "baseMapper", sessions.getMapper(StoreDashboardSnapshotMapper.class));
            var properties = new AnalyticsRankingProperties();
            properties.setUseRedis(false);
            var service = new BusinessAnalyticsServiceImpl(kpi, daily, turn, store, new BusinessConverter(), properties,
                    new AnalyticsRedisProperties(), Optional.empty());
            var tools = Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(new AnalyticsTools(service))
                    .build().getToolCallbacks()).collect(Collectors.toMap(t -> t.getToolDefinition().name(), t -> t));
            assertThat(tools.keySet()).containsExactlyInAnyOrder("queryMonthlyKpis", "queryDailyWorkloads",
                    "calculateKpiAssessments", "queryRankings", "queryListingTurnover", "getStoreDashboard");
            var mcpTools = new PlatformOperationsToolConfiguration().mcpToolCallbackProvider(
                    List.of(new PlatformOperationsAnalyticsMcpTools(service))).getToolCallbacks();
            assertThat(Arrays.stream(mcpTools).map(t -> t.getToolDefinition().name()).toList())
                    .containsExactly("queryMonthlyKpis");
            var json = new ObjectMapper();
            var results = new LinkedHashMap<String,JsonNode>();
            var month = Map.<String,Object>of("month", "2031-07");
            var date = Map.<String,Object>of("statDate", "2031-07-06");
            var ranking = Map.<String,Object>of("month", "2031-07", "scope", "PERSONAL", "topN", 2);
            var storeName = Map.<String,Object>of("storeName", "REVIEW72-A");
            results.put("kpi", call(json, tools.get("queryMonthlyKpis"), KPI, month));
            results.put("daily", call(json, tools.get("queryDailyWorkloads"), DAILY, date));
            results.put("assessments", call(json, tools.get("calculateKpiAssessments"), ASSESS, month));
            results.put("personal", call(json, tools.get("queryRankings"), RANK, ranking));
            results.put("turnover", call(json, tools.get("queryListingTurnover"), TURN, month));
            results.put("store", call(json, tools.get("getStoreDashboard"), STORE, storeName));
            results.put("mcpKpi", call(json, mcpTools[0], KPI, month));
            assertThat(results.get("mcpKpi")).isEqualTo(results.get("kpi"));
            for(var key:List.of("kpi","daily","assessments","personal","turnover","mcpKpi"))
                for(var row:results.get(key))assertThat(row.path("dataMode").asText()).isEqualTo("LEGACY_HISTORY_ONLY");
            assertThat(results.get("store").path("dataMode").asText()).isEqualTo("LEGACY_HISTORY_ONLY");
            for (var key : List.of("kpi", "daily", "assessments", "personal", "turnover"))
                assertThat(results.get(key).size()).as(key).isEqualTo(2);
            assertThat(results.get("kpi").get(0).path("employeeId").asLong()).isEqualTo(87007211L);
            assertThat(results.get("kpi").get(0).path("closedDeals").asInt()).isEqualTo(3);
            assertThat(results.get("daily").get(0).path("followUpCount").asInt()).isEqualTo(9);
            assertThat(results.get("assessments").get(0).path("conversionRate").asDouble()).isEqualTo(0.25);
            assertThat(results.get("personal").get(0).path("scoreValue").asDouble()).isEqualTo(1200);
            assertThat(results.get("turnover").get(1).path("totalTurnoverDays").asInt()).isEqualTo(12);
            assertThat(results.get("store").path("activeListingCount").asInt()).isEqualTo(10);
            assertThat(authCode(catchThrowable(() -> mcpTools[0].call(json.writeValueAsString(month)))))
                    .isEqualTo(AuthzErrorCode.AUTHENTICATION_REQUIRED);
            try (var ignored = McpAuthorizationScope.open(verified(DAILY, mcpTools[0].getToolDefinition().name()))) {
                assertThat(authCode(catchThrowable(() -> mcpTools[0].call(json.writeValueAsString(month)))))
                        .isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
            }
            String output = System.getProperty("review72.contractFile");
            if (output != null && !output.isBlank()) {
                var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(fixture)));
                Files.writeString(Path.of(output), json.writeValueAsString(Map.of("fixtureSha256", digest, "callbacks", results)),
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            }
        } finally {
            jdbc.execute("SHUTDOWN");
        }
    }

    private static JsonNode call(ObjectMapper json, ToolCallback tool, String operation, Map<String,Object> args) throws Exception {
        // 仅给进程内工具指定受控已验上下文，本测试不代表动态 Supervisor/外接 MCP 联机凭证。
        try (var ignored = McpAuthorizationScope.open(verified(operation, tool.getToolDefinition().name()))) {
            return json.readTree(tool.call(json.writeValueAsString(args)));
        }
    }

    private static AuthzErrorCode authCode(Throwable failure) {
        for (var cursor = failure; cursor != null; cursor = cursor.getCause())
            if (cursor instanceof AuthzException authz) return authz.code();
        return null;
    }

    private static McpAuthorizationContract.Verified verified(String operation, String tool) {
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String hash = "0".repeat(64);
        var operations = List.of(operation);
        var context = new AuthorizationContext("87007201", 1, 1, hash, operations,
                "platform-operations-service", "req-1", "run-1", "session-1", hash, hash, nonce,
                now - 1, now + 20, now + 21, Map.of(), "Ed25519", "auth-current", null);
        var freshness = new AuthzFreshness("87007201", 1, 1, AuthorizationStatus.ACTIVE,
                hash, now - 1, now + 10, nonce, "Ed25519", "auth-current", null);
        var binding = new DelegationBinding("agent-service", "platform-operations-service", "87007201",
                operations, "run-1", null, "req-1", hash, hash, nonce, now - 1, now + 10);
        return new McpAuthorizationContract.Verified("87007201", "agent-service", "platform-operations-service",
                operation, "req-1", tool, context, freshness, binding);
    }
}
