package com.bkanent.agent.orchestration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** 沿用当前房源原能力、版本和处理器，但只给本次推荐公开原“准备推荐”动词。 */
final class StudioV3RecommendationTool {
    private StudioV3RecommendationTool(){}
    static SupervisorCapability onlyPrepare(ObjectMapper mapper,SupervisorCapability cap){
        if(cap==null||!"a2a:listing-agent".equals(cap.capabilityId())||!"a2a".equals(cap.protocol())||!"listing-agent".equals(cap.target()))return null;
        try{
            var original=cap.callback();var published=mapper.readTree(original.getToolDefinition().inputSchema());
            var defs=published.path("$defs");if(!defs.has("matching.EffectiveCriteria"))return null;
            ObjectNode variant=null;
            for(var row:published.path("oneOf")){
                if(row.isObject()&&row.path("required").isArray()&&row.path("required").size()==1
                        &&"prepareRecommendation".equals(row.path("required").path(0).asText())
                        &&row.path("properties").size()==1&&row.path("properties").has("prepareRecommendation")
                        &&row.path("additionalProperties").isBoolean()&&!row.path("additionalProperties").booleanValue()){
                    if(variant!=null)return null;variant=(ObjectNode)row.deepCopy();
                }
            }
            if(variant==null)return null;
            variant.set("$defs",defs.deepCopy());
            var definition=ToolDefinition.builder().name(cap.toolName()).description("仅按本次明确条件准备原房源推荐；不执行其他房源操作。").inputSchema(variant.toString()).build();
            ToolCallback narrowed=new ToolCallback(){
                public ToolDefinition getToolDefinition(){return definition;}
                public String call(String in){throw new IllegalStateException("推荐需要原执行上下文");}
                public String call(String in,ToolContext ctx){
                    try{var value=mapper.readTree(in);
                        if(value==null||!value.isObject()||value.size()!=1||!value.has("prepareRecommendation")||ctx==null)throw new IllegalArgumentException("V3_RECOMMENDATION_SCOPE_INVALID");
                    }catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalArgumentException("V3_RECOMMENDATION_SCOPE_INVALID");}
                    return original.call(in,ctx);
                }
            };
            return new SupervisorCapability(cap.capabilityId(),cap.protocol(),cap.target(),cap.version(),narrowed);
        }catch(com.fasterxml.jackson.core.JsonProcessingException invalid){return null;}
    }
}
