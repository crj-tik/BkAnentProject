package com.bkanent.agent.orchestration;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

class StudioV3RecommendationToolTest {
    final ObjectMapper json=new ObjectMapper();
    @Test void onlyPublishedPrepareIsExposedAndCallsOriginalHandlerWithOriginalContext()throws Exception{
        var e=mock(ToolCallback.class);var ctx=new ToolContext(Map.of("runId","test-original"));
        var published="""
            {"oneOf":[{"type":"object","required":["task"]},{"type":"object","additionalProperties":false,
               "required":["prepareRecommendation"],"properties":{"prepareRecommendation":{"$ref":"#/$defs/matching.EffectiveCriteria"}}}],
             "$defs":{"matching.EffectiveCriteria":{"type":"object"}}}
            """;
        when(e.getToolDefinition()).thenReturn(ToolDefinition.builder().name("listingTool").description("房源").inputSchema(published).build());
        var full=new SupervisorCapability("a2a:listing-agent","a2a","listing-agent","v1",e);
        var slim=StudioV3RecommendationTool.onlyPrepare(json,full);assertThat(slim).isNotNull();
        var schema=json.readTree(slim.callback().getToolDefinition().inputSchema());
        assertThat(schema.has("oneOf")).isFalse();assertThat(schema.path("required").get(0).asText()).isEqualTo("prepareRecommendation");
        assertThat(schema.path("$defs").has("matching.EffectiveCriteria")).isTrue();
        String ok="{\"prepareRecommendation\":{}}";when(e.call(ok,ctx)).thenReturn("原版本原回执");
        assertThat(slim.callback().call(ok,ctx)).isEqualTo("原版本原回执");
        assertThatThrownBy(()->slim.callback().call("{\"task\":\"其他业务目标\"}",ctx)).isInstanceOf(IllegalArgumentException.class);
        verify(e,times(1)).call(anyString(),same(ctx));
    }
    @Test void missingPublishedPreparationDoesNotSupplyAnyCapability(){
        var e=mock(ToolCallback.class);
        when(e.getToolDefinition()).thenReturn(ToolDefinition.builder().name("listingTool").description("房源").inputSchema("{\"type\":\"object\"}").build());
        assertThat(StudioV3RecommendationTool.onlyPrepare(json,new SupervisorCapability("a2a:listing-agent","a2a","listing-agent","v1",e))).isNull();
    }
}
