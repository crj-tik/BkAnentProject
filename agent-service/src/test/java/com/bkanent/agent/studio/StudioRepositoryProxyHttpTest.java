package com.bkanent.agent.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.annotation.PersistenceExceptionTranslationPostProcessor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StudioRepositoryProxyHttpTest {
    private static final String WORKS = "/agent/studio/v1/works";

    @Test
    void studioHttpUsesRealAdvisedRepositoryForCreateReplayReadAndRollback() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:studio-proxy-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        try (var spring = new AnnotationConfigApplicationContext()) {
            jdbc.execute("""
                    CREATE TABLE studio_work(
                        work_id VARCHAR(64) PRIMARY KEY, owner_id VARCHAR(64), session_id VARCHAR(64) UNIQUE,
                        creation_request_id VARCHAR(128), creation_hash CHAR(64), title VARCHAR(200), goal VARCHAR(8000),
                        context_json TEXT, context_revision BIGINT DEFAULT 1, revision BIGINT DEFAULT 1,
                        ui_json TEXT, ui_revision BIGINT DEFAULT 1, created_at_ms BIGINT, updated_at_ms BIGINT,
                        UNIQUE(owner_id, creation_request_id))
                    """);
            jdbc.execute("CREATE TABLE agent_event_audit(id BIGINT PRIMARY KEY, event_id VARCHAR(64), session_id VARCHAR(64))");
            jdbc.execute("CREATE TABLE studio_run(work_id VARCHAR(64), owner_id VARCHAR(64), request_id VARCHAR(128), created_at_ms BIGINT)");
            jdbc.execute("CREATE TABLE studio_artifact_series(series_id VARCHAR(64), work_id VARCHAR(64), owner_id VARCHAR(64), created_at_ms BIGINT)");
            spring.registerBean(JdbcTemplate.class, () -> jdbc);
            spring.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(ds));
            spring.registerBean(PersistenceExceptionTranslationPostProcessor.class, () -> {
                var processor = new PersistenceExceptionTranslationPostProcessor();
                processor.setProxyTargetClass(true);
                return processor;
            });
            spring.register(StudioRepository.class);
            spring.refresh();
            var repository = spring.getBean(StudioRepository.class);
            assertThat(AopUtils.isCglibProxy(repository)).isTrue();
            var mapper = new ObjectMapper();
            var json = new StudioJson(mapper);
            var works = new StudioWorkspaceService(repository, json, null, null, null, null);
            var artifacts = new StudioArtifactsService(repository, json, null, works, null);
            // 此处只替换入站身份；实际签名、跨店、真实 MySQL 由隔离网络回归验证。
            var identity = mock(StudioIdentity.class);
            when(identity.owner()).thenReturn("owner-a");
            var mvc = MockMvcBuilders.standaloneSetup(new StudioController(identity, works, artifacts, null, null))
                    .setControllerAdvice(new StudioExceptionHandler()).build();
            String request = """
                    {"requestId":"explicit-create","goal":"核对门店复盘","context":{"refs":[],"criteria":{}}}
                    """;
            var created = mvc.perform(post(WORKS).contentType("application/json").content(request))
                    .andExpect(status().isOk()).andReturn().getResponse();
            var work = mapper.readTree(created.getContentAsByteArray()).path("data");
            String id = work.path("workId").asText();
            String session = work.path("sessionId").asText();
            assertThat(id).isNotBlank();
            assertThat(session).isNotBlank();
            mvc.perform(post(WORKS).contentType("application/json").content(request)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.workId").value(id)).andExpect(jsonPath("$.data.sessionId").value(session));
            mvc.perform(post(WORKS).contentType("application/json").content(request.replace("核对门店复盘", "另一份工作")))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("COMMAND_CONFLICT"));
            mvc.perform(get(WORKS)).andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].workId").value(id));
            mvc.perform(get(WORKS + "/" + id)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.workId").value(id))
                    .andExpect(jsonPath("$.data.eventWatermark.sessionId").value(session))
                    .andExpect(jsonPath("$.data.artifactSummaries").isEmpty());
            when(identity.owner()).thenReturn("owner-other");
            mvc.perform(get(WORKS + "/" + id)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("WORK_NOT_FOUND"));
            assertThatThrownBy(() -> repository.transaction(() -> {
                repository.update("UPDATE studio_work SET title=? WHERE work_id=?", "不应提交", id);
                throw new IllegalStateException("验证真实事务回滚");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(repository.queryForObject("SELECT COUNT(*) FROM studio_work", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT title FROM studio_work WHERE work_id=?", String.class, id))
                    .isEqualTo("核对门店复盘");
        } finally {
            jdbc.execute("SHUTDOWN");
        }
    }
}
