package com.bkanent.agent.studio;

import com.bkanent.agent.model.distributed.SupervisorWorkflowView;
import com.bkanent.agent.model.distributed.TaskArtifactView;
import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StudioMediaHistoryHttpTest {
    private static final String PREFIX = "/agent/studio/v1";
    private static final String OWNER = "owner-a";

    @Test
    void exactOwnerReadsOnlyAllowlistedMediaHistoryThroughListAndOriginalSeriesWithoutRewriting() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:studio-media-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        try {
            var sql = Path.of("../sql/migrations/20261015_studio_workspace.sql");
            if (!Files.isRegularFile(sql)) sql = Path.of("sql/migrations/20261015_studio_workspace.sql");
            for (String statement : Files.readString(sql).split(";")) {
                if (!statement.isBlank() && !statement.stripLeading().startsWith("USE ")) jdbc.execute(statement);
            }
            var mapper = new ObjectMapper();
            var repository = new StudioRepository(jdbc, new DataSourceTransactionManager(ds));
            var json = new StudioJson(mapper);
            var works = new StudioWorkspaceService(repository, json, null, null, null, null);
            var queries = mock(SupervisorWorkflowQueryService.class);
            var service = new StudioArtifactsService(repository, json, queries, works, null);
            // 只替换入站身份和历史产物调入端；真实 Studio HTTP、工作归属及两代表的 DB 行均参与。
            var identity = mock(StudioIdentity.class);
            when(identity.owner()).thenReturn(OWNER);
            var mvc = MockMvcBuilders.standaloneSetup(new StudioController(identity, works, service, null, null))
                    .setControllerAdvice(new StudioExceptionHandler()).build();

            var created = mvc.perform(post(PREFIX + "/works").contentType("application/json").content("""
                    {"requestId":"media-work","goal":"核对原媒体结果","context":{"refs":[],"criteria":{}}}
                    """)).andExpect(status().isOk()).andReturn().getResponse();
            var work = mapper.readTree(created.getContentAsByteArray()).path("data");
            String workId = work.path("workId").asText(), session = work.path("sessionId").asText();
            String run = "ordinary-supervisor-run";
            jdbc.update("""
                    INSERT INTO studio_run(work_id,request_id,owner_id,run_id,async_workflow_id,
                      context_revision,input_json,created_at_ms) VALUES (?,?,?,?,?,1,'{}',1)
                    """, workId, "media-run", OWNER, run, "async-media-run");

            String originalProviderValue = "https://private-media.example.invalid/source.png";
            var oldRaw = Map.<String, Object>of("mediaTaskId", "native-private-media-id", "videoUrl", originalProviderValue,
                    "prompt", "private-provider-prompt", "status", "PARTIAL_SUCCESS", "publishReady", true);
            String historical = (String) service.create(OWNER, workId, run, "media-legacy-detail", "text.result", "原成果",
                    Map.of("body", "private-provider-summary", "data", oldRaw), List.of(), 1, "AGENT").get("seriesId");
            String ordinary = (String) service.create(OWNER, workId, run, "ordinary", "text.result", "普通文本",
                    Map.of("body", "普通文本仍可读取", "data", Map.of("status", "SUCCESS", "ordinary", true)),
                    List.of(), 1, "AGENT").get("seriesId");
            String before = content(jdbc, historical);
            when(queries.findWorkflow(run, OWNER)).thenReturn(Optional.of(new SupervisorWorkflowView(session, run,
                    "trace", "COMPLETED", "media-agent", List.of(), List.of("new-media"), null, null, null, null)));
            when(queries.listArtifacts(run, OWNER)).thenReturn(List.of(new TaskArtifactView("new-media", run, session,
                    "media-agent", "video_task", 1,
                    json.write(Map.of("contentType", "video_task", "status", "raw-private-error",
                            "coverImageUrl", originalProviderValue, "summary", "private-provider-summary")),
                    "{}", LocalDateTime.now())));

            var response = mvc.perform(get(PREFIX + "/works/" + workId + "/artifacts"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(3))
                    .andReturn().getResponse().getContentAsString();
            assertThat(response).doesNotContain(originalProviderValue, "native-private-media-id",
                    "raw-private-error", "private-provider-prompt", "private-provider-summary", "publishReady");
            String newer = jdbc.queryForObject("SELECT series_id FROM studio_artifact_series WHERE source_artifact_id=?",
                    String.class, "new-media");
            assertThat(content(jdbc, newer)).isEqualTo("{\"status\":\"UNKNOWN\"}");

            mvc.perform(get(PREFIX + "/artifact-series/" + historical).param("version", "1"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1))
                    .andExpect(jsonPath("$.data.type").value("media.task"))
                    .andExpect(jsonPath("$.data.content.status").value("PARTIAL_SUCCESS"))
                    .andExpect(jsonPath("$.data.content.data").doesNotExist())
                    .andExpect(jsonPath("$.data.freshness.status").value("UNKNOWN"))
                    .andExpect(jsonPath("$.data.actions").isEmpty());
            mvc.perform(get(PREFIX + "/artifact-series/" + ordinary)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.type").value("text.result"))
                    .andExpect(jsonPath("$.data.content.body").value("普通文本仍可读取"));
            when(identity.owner()).thenReturn("owner-other");
            mvc.perform(get(PREFIX + "/artifact-series/" + historical)).andExpect(status().isNotFound());
            mvc.perform(get(PREFIX + "/works/" + workId + "/artifacts")).andExpect(status().isNotFound());
            mvc.perform(get(PREFIX + "/files/" + historical + "/content")).andExpect(status().isNotFound());
            assertThat(content(jdbc, historical)).isEqualTo(before);
        } finally {
            jdbc.execute("SHUTDOWN");
        }
    }

    private static String content(JdbcTemplate jdbc, String series) {
        return jdbc.queryForObject("SELECT content_json FROM studio_artifact_revision WHERE series_id=? AND version_no=1",
                String.class, series);
    }
}
