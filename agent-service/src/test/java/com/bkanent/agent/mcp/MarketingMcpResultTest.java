package com.bkanent.agent.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MarketingMcpResultTest {
    private final ObjectMapper json = new ObjectMapper();
    private static final String SERVER = "marketing-mcp-server";
    private static final String DRAFT = "createMarketingContentDraft";
    private static final String RECEIPT = "getMarketingCampaignReceipt";
    private static final String DRAFT_PAYLOAD = """
            {"contents":[{"contentId":41,"platform":"XIAOHONGSHU","status":"DRAFT"}]}
            """;
    private static final String RECEIPT_PAYLOAD = """
            {"receiptId":"original","planId":"first","requestId":"confirmed","status":"ACCEPTED",
             "dataMode":"SIMULATED","createdAt":"2026-04-01T12:00:00",
             "attempts":[{"attemptId":"test-1","targetIndex":0,"platform":"XIAOHONGSHU","accountId":3,
             "status":"OUTCOME_UNKNOWN","dataMode":"SIMULATED","updatedAt":[2026,4,1,12,0,5]}]}
            """;

    @Test void existingTwoToolsReadOnlyStronglyTypedSdkTextAndKeepOriginalMode() throws Exception {
        var draft = MarketingMcpResult.read(json, SERVER, DRAFT, Map.of(), response(DRAFT_PAYLOAD, false));
        assertThat(json.readTree(draft.text())).isEqualTo(json.readTree(DRAFT_PAYLOAD));
        var receipt = MarketingMcpResult.read(json, SERVER, RECEIPT, Map.of("receiptId", "original"),
                response(RECEIPT_PAYLOAD, false));
        assertThat(receipt.payload()).containsEntry("receiptId", "original").containsEntry("dataMode", "SIMULATED");
        assertThat(MarketingMcpResult.supports("other", DRAFT)).isFalse();
        assertThat(MarketingMcpResult.supports(SERVER, "confirmMarketingCampaign")).isFalse();
    }

    @Test void plainTextAmbiguousAndWrongOriginalCannotBecomeSuccessfulResults() {
        for (String invalid : List.of("success", "{}", DRAFT_PAYLOAD + "{}", DRAFT_PAYLOAD.replace("41", "\"41\""),
                DRAFT_PAYLOAD.replace("\"status\":\"DRAFT\"", "\"status\":\"DRAFT\",\"status\":\"DRAFT\""),
                DRAFT_PAYLOAD.replace("DRAFT", "PUBLISHED"))) {
            assertThrows(IllegalStateException.class,
                    () -> MarketingMcpResult.read(json, SERVER, DRAFT, Map.of(), response(invalid, false)));
        }
        assertThrows(IllegalStateException.class, () -> MarketingMcpResult.read(json, SERVER, DRAFT,
                Map.of(), response(DRAFT_PAYLOAD, true)));
        assertThrows(IllegalStateException.class, () -> MarketingMcpResult.read(json, SERVER, RECEIPT,
                Map.of("receiptId", "different"), response(RECEIPT_PAYLOAD, false)));
    }

    private static McpSchema.CallToolResult response(String raw, boolean error) {
        return new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(raw)), error);
    }
}
