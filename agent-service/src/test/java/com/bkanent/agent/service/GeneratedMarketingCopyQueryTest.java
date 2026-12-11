package com.bkanent.agent.service;

import com.bkanent.agent.memory.MemoryStoreClient;
import com.bkanent.agent.workflow.InMemoryGraphCheckpointStore;
import com.bkanent.agent.workflow.SupervisorWorkflowState;
import com.bkanent.common.agent.ArtifactMeta;
import com.bkanent.common.agent.ArtifactQueryResponse;
import com.bkanent.common.agent.WorkflowStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class GeneratedMarketingCopyQueryTest {
    private final InMemoryGraphCheckpointStore checkpoints = new InMemoryGraphCheckpointStore();
    private final MemoryStoreClient memory = mock(MemoryStoreClient.class);
    private final SupervisorWorkflowQueryService queries =
            new SupervisorWorkflowQueryService(checkpoints, memory, null, new ObjectMapper());

    @Test
    void rejectsUntilTheOwnersTaskCompletesWithThatArtifact() {
        var state = new SupervisorWorkflowState("session", "task", "trace", "42", "生成草稿",
                WorkflowStatus.RUNNING, "marketing-agent", Map.of(), List.of(), List.of("artifact"), null, null, null, null);
        checkpoints.save(state);
        assertThat(read()).isEmpty();
        checkpoints.save(state.withWorkflowStatus(WorkflowStatus.COMPLETED));
        assertThat(queries.savedMarketingCopy("43", "session", "task", "artifact", 1)).isEmpty();
        assertThat(queries.savedMarketingCopy("42", "other", "task", "artifact", 1)).isEmpty();
        assertThat(queries.savedMarketingCopy("42", "session", "task", "guessed", 1)).isEmpty();
        verifyNoInteractions(memory);
    }

    @Test
    void onlyExactMarketingTextIsReadAndOtherArtifactMetadataCannotGrantAuthority() {
        checkpoints.save(new SupervisorWorkflowState("session", "task", "trace", "42", "生成草稿",
                WorkflowStatus.COMPLETED, "marketing-agent", Map.of(), List.of(), List.of("artifact"), null, null, null, null));
        answer("another-task", "marketing-agent", "copy_draft", 1, Map.of("draftText", "甲"));
        assertThat(read()).isEmpty();
        answer("task", "another-agent", "copy_draft", 1, Map.of("draftText", "甲"));
        assertThat(read()).isEmpty();
        answer("task", "marketing-agent", "copy_draft", 2, Map.of("draftText", "甲"));
        assertThat(read()).isEmpty();
        answer("task", "marketing-agent", "publish_payload", 1, Map.of("draftText", "甲"));
        assertThat(read()).isEmpty();
        answer("task", "marketing-agent", "marketing_result", 1, Map.of("intent", "publish_prepare", "draftText", "甲"));
        assertThat(read()).isEmpty();
        answer("task", "marketing-agent", "copy_draft", 1, Map.of("draftText", "甲".repeat(10_001)));
        assertThat(read()).isEmpty();
        answer("task", "marketing-agent", "marketing_result", 1,
                Map.of("intent", "generate_copy", "draftText", "甲", "publishStatus", "PUBLISHED"));
        assertThat(read()).contains("甲");
    }

    private Optional<String> read() {
        return queries.savedMarketingCopy("42", "session", "task", "artifact", 1);
    }

    private void answer(String task, String agent, String type, int version, Map<String, Object> content) {
        when(memory.findTaskArtifact("task", "session", "artifact")).thenReturn(Optional.of(new ArtifactQueryResponse(
                new ArtifactMeta("artifact", task, "session", agent, type, version, Map.of(), "trace", null), content)));
    }
}
