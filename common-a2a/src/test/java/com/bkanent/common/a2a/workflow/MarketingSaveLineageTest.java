package com.bkanent.common.a2a.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class MarketingSaveLineageTest {
    @Test
    void onlyExactOriginalAndContinuationProveTheSameCurrentSave() {
        var original = new MarketingSaveLineage.Origin("41", 11, 8, "run-1", "original-command", "root-1");
        var saved = new MarketingSaveLineage.Saved("resume-1", "receipt-1", "mwd-" + new UUID(0, 9), 1, "a".repeat(64));
        var pending = new MarketingSaveLineage.AgentCommand(original, saved.continuation(), null);
        var agentAccepted = new MarketingSaveLineage.AgentCommand(original, saved.continuation(), saved);
        var market = new MarketingSaveLineage.MarketingSave(original, saved, true);
        assertEquals(MarketingSaveLineage.Result.SAVED_AGENT_OUTCOME_UNKNOWN, MarketingSaveLineage.compare(pending, market));
        assertEquals(MarketingSaveLineage.Result.MATCHED_CURRENT, MarketingSaveLineage.compare(agentAccepted, market));
        assertEquals(MarketingSaveLineage.Result.NO_TRUSTED_MARKETING_RESULT,
                MarketingSaveLineage.compare(pending, new MarketingSaveLineage.MarketingSave(original, null, false)));
        assertEquals(MarketingSaveLineage.Result.HISTORICAL_ONLY,
                MarketingSaveLineage.compare(agentAccepted, new MarketingSaveLineage.MarketingSave(original, saved, false)));
        assertEquals(MarketingSaveLineage.Result.UNPROVEN,
                MarketingSaveLineage.compare(new MarketingSaveLineage.AgentCommand(original, "wrong-resume", null), market));
        var moved = new MarketingSaveLineage.Origin("41", 11, 9, "run-1", "original-command", "root-1");
        assertEquals(MarketingSaveLineage.Result.UNPROVEN,
                MarketingSaveLineage.compare(new MarketingSaveLineage.AgentCommand(moved, saved.continuation(), null), market));
        var differentRequest = new MarketingSaveLineage.Origin("41", 11, 8, "run-1", "new-command", "root-1");
        assertEquals(MarketingSaveLineage.Result.UNPROVEN, MarketingSaveLineage.compare(
                new MarketingSaveLineage.AgentCommand(differentRequest, saved.continuation(), null), market));
        var changedDraft = new MarketingSaveLineage.Saved(saved.continuation(), saved.receipt(), saved.content(), 2, "b".repeat(64));
        assertEquals(MarketingSaveLineage.Result.UNPROVEN, MarketingSaveLineage.compare(
                new MarketingSaveLineage.AgentCommand(original, saved.continuation(), changedDraft), market));
    }
}
