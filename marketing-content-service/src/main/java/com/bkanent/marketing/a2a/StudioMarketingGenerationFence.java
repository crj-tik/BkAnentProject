package com.bkanent.marketing.a2a;

import com.alibaba.cloud.ai.graph.agent.interceptor.*;
import com.bkanent.common.a2a.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.marketing.StudioMarketingGeneration;
import com.bkanent.common.skill.core.SkillRegistry;
import io.a2a.server.agentexecution.RequestContext;
import io.a2a.spec.TextPart;
import java.util.*;
import static com.bkanent.common.marketing.StudioMarketingGeneration.*;

/** 新生成签名用途只接受原明确 skill，真实执行层禁所有工具，旧模型与业务处理器照旧。 */
final class StudioMarketingGenerationFence {
    private StudioMarketingGenerationFence(){}
    static boolean verify(RequestContext request,SkillRegistry registry,boolean enabled){
        var lease=A2aCredentialContext.required();
        Object raw=request.getParams()==null||request.getParams().metadata()==null?null:request.getParams().metadata().get("supervisor");
        var supervisor=raw instanceof Map<?,?> m?m:Map.of();
        Object structured=supervisor.get("structuredContext");
        boolean marked=INTENT.equals(supervisor.get("intent"))||structured instanceof Map<?,?> m&&m.containsKey(KEY);
        boolean generation=lease.versioned()&&OPERATION.equals(lease.requireDelegatedOperation());
        if(!marked&&!generation)return false;
        if(!enabled||!marked||!generation||!"agent-service".equals(lease.verifiedCallerService()))throw denied();
        var signed=lease.authorizationContext();
        if(signed==null||!"agent-service".equals(signed.audience())||signed.businessIdentities().getOrDefault("BROKER",0L)<=0
                ||signed.businessIdentities().getOrDefault("COMPANY",0L)<=0||signed.businessIdentities().getOrDefault("ORG_STORE",0L)<=0
                ||!signed.allowedOperations().contains("listing.read"))throw denied();
        if(!(structured instanceof Map<?,?> ctx)||!Set.of(KEY).equals(ctx.keySet())||!INTENT.equals(supervisor.get("intent"))
                ||!"supervisor-agent".equals(supervisor.get("sourceAgentId"))||!AGENT.equals(supervisor.get("targetAgentId"))
                ||!OWNER.equals(supervisor.get("domain"))||!"json".equals(supervisor.get("expectedOutput"))
                ||supervisor.containsKey("memoryExport")||supervisor.containsKey("artifactIds")||supervisor.containsKey("constraints")
                ||!(supervisor.get("skillSelection") instanceof Map<?,?> selected)
                ||!Map.of("mode","explicit","name",SKILL,"owner",OWNER,"version",VERSION,"contentHash",SKILL_HASH).equals(selected)
                ||request.getMessage()==null||request.getMessage().getParts().size()!=1
                ||!(request.getMessage().getParts().get(0) instanceof TextPart text)||!INSTRUCTION.equals(text.getText()))throw denied();
        var source=StudioMarketingGeneration.parse(ctx.get(KEY));
        if(!source.runId().equals(signed.runId())||!source.sessionId().equals(signed.sessionId())
                ||!source.runId().equals(supervisor.get("parentRunId"))||!source.sessionId().equals(supervisor.get("sessionId"))
                ||!source.sessionId().equals(request.getContextId()))throw denied();
        var skill=registry.getByName(SKILL);
        if(skill==null||!OWNER.equals(skill.owner())||!VERSION.equals(skill.version())||!SKILL_HASH.equals(skill.contentHash())
                ||!List.of("searchContents").equals(skill.tools()))throw denied();
        lease.verify();return true;
    }
    static ModelInterceptor model(){return new ModelInterceptor(){
        @Override public String getName(){return "studio-marketing-generate-no-tools";}
        @Override public ModelResponse interceptModel(ModelRequest request,ModelCallHandler handler){
            Object meta=request.getContext()==null?null:request.getContext().get("supervisor");
            if(meta instanceof Map<?,?> m&&INTENT.equals(m.get("intent")))
                return handler.call(ModelRequest.builder(request).tools(List.of()).build());
            return handler.call(request);
        }
    };}
    static ToolInterceptor tools(){return new ToolInterceptor(){
        @Override public String getName(){return "studio-marketing-generate-no-execution";}
        @Override public ToolCallResponse interceptToolCall(ToolCallRequest request,ToolCallHandler handler){
            var lease=A2aCredentialContext.snapshot();
            if(lease!=null&&lease.versioned()&&OPERATION.equals(lease.requireDelegatedOperation()))
                return ToolCallResponse.error(request.getToolCallId(),request.getToolName(),"PERMISSION_DENIED: 本次纯生成不调用任何业务工具");
            return handler.call(request);
        }
    };}
    private static A2aInputException denied(){return new A2aInputException("PERMISSION_DENIED","原营销草稿生成用途或技能绑定无效");}
}
