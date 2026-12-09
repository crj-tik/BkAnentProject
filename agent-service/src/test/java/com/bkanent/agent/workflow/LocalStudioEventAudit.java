package com.bkanent.agent.workflow;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.agent.config.DistributedAgentProperties;
import com.bkanent.agent.mapper.AgentEventAuditMapper;
import com.bkanent.agent.stream.InMemorySessionEventBus;
import com.bkanent.agent.stream.InMemorySessionStreamService;
import com.bkanent.agent.stream.LocalSessionEventBus;
import com.bkanent.agent.stream.SessionEventAuditService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.reflection.MetaObject;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.regex.Pattern;

/** Real audit schema, mapper and SSE replay; new gateways share the same durable event rows. */
public final class LocalStudioEventAudit {
    private final AgentEventAuditMapper mapper;
    private final ObjectMapper json;

    LocalStudioEventAudit(JdbcTemplate jdbc, ObjectMapper json, Path bootstrap) throws Exception {
        this.json = json;
        var ddl = Pattern.compile("(?s)CREATE TABLE IF NOT EXISTS agent_event_audit \\(.*?;")
                .matcher(Files.readString(bootstrap));
        if (!ddl.find()) throw new IllegalStateException("Checked-in event audit table was not found");
        jdbc.execute(ddl.group());
        // MySQL replay filters child events by this JSON field. H2's MySQL mode does not supply the two functions.
        jdbc.execute("CREATE ALIAS IF NOT EXISTS JSON_EXTRACT FOR 'com.bkanent.agent.workflow.LocalStudioEventAudit.jsonExtract'");
        jdbc.execute("CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR 'com.bkanent.agent.workflow.LocalStudioEventAudit.jsonUnquote'");
        var bean = new MybatisSqlSessionFactoryBean();
        bean.setDataSource(jdbc.getDataSource());
        bean.setConfiguration(new MybatisConfiguration());
        var global = new GlobalConfig();
        global.setMetaObjectHandler(new MetaObjectHandler() {
            public void insertFill(MetaObject object) {
                strictInsertFill(object, "createdAt", LocalDateTime.class, LocalDateTime.now());
                strictInsertFill(object, "updatedAt", LocalDateTime.class, LocalDateTime.now());
            }
            public void updateFill(MetaObject object) {
                strictUpdateFill(object, "updatedAt", LocalDateTime.class, LocalDateTime.now());
            }
        });
        bean.setGlobalConfig(global);
        var factory = java.util.Objects.requireNonNull(bean.getObject());
        factory.getConfiguration().addMapper(AgentEventAuditMapper.class);
        mapper = new SqlSessionTemplate(factory).getMapper(AgentEventAuditMapper.class);
    }

    private static final ObjectMapper SQL_JSON = new ObjectMapper();

    public static String jsonExtract(String value, String path) throws Exception {
        if (value == null) return null;
        if (!"$.parentTaskId".equals(path)) throw new IllegalArgumentException("Unexpected replay JSON projection");
        var field = SQL_JSON.readTree(value).path("parentTaskId");
        return field.isMissingNode() || field.isNull() ? null : field.toString();
    }

    public static String jsonUnquote(String value) throws Exception {
        if (value == null) return null;
        var node = SQL_JSON.readTree(value);
        return node.isTextual() ? node.textValue() : value;
    }

    InMemorySessionStreamService stream() {
        var registry = new InMemorySessionEventBus();
        var audit = new SessionEventAuditService(new DistributedAgentProperties(), mapper, json);
        return new InMemorySessionStreamService(new LocalSessionEventBus(registry), registry, audit);
    }
}
