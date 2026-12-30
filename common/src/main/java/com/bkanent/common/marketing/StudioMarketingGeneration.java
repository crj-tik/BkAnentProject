package com.bkanent.common.marketing;

import com.bkanent.common.agent.AgentTaskInvokeRequest;
import com.bkanent.common.agent.SkillSelection;
import com.bkanent.common.authz.*;
import java.util.*;

/** 仅允许真实原营销草稿生成；与建业务稿、申请、送审和通用 Agent 动作用途隔离。 */
public final class StudioMarketingGeneration {
    private StudioMarketingGeneration(){}
    public static final String OPERATION="marketing.draft.generate.own";
    public static final String INTENT="studio.marketing.draft.generate";
    public static final String KEY="studioMarketingGeneration";
    public static final String AGENT="marketing-agent",OWNER="marketing",SKILL="marketing-draft",VERSION="1";
    public static final String SKILL_HASH="41e1839c2c05f7da16443addb23531d690e2b39379ca270fa5dbfdd01b5ea195";
    public static final SkillSelection SELECTION=new SkillSelection(SKILL,VERSION,SKILL_HASH,OWNER);
    public static final Set<String> PLATFORMS=Set.of("XIAOHONGSHU","DOUYIN","WECHAT");
    public static final String INSTRUCTION="只依据本次签名的确切房源公开事实，生成指定平台的营销文案。使用原 marketing-draft 技能，仅输出 JSON：contentType=copy_draft、listingId、platform、draftText。无需调用任何工具，不创建或保存业务稿、不送审、不发布，不虚构房源事实。";
    public record Source(String workId,String runId,String sessionId,String listingId,long rowVersion,String platform,
                         String sourceRevision,String contentHash,Map<String,String> facts){
        public Source{
            if(!id(workId)||!id(runId)||!id(sessionId)||listingId==null||!listingId.matches("[1-9][0-9]{0,18}")||rowVersion<0
                    ||!PLATFORMS.contains(platform)||sourceRevision==null||sourceRevision.isBlank()||sourceRevision.length()>255
                    ||contentHash==null||!contentHash.matches("[a-f0-9]{64}")||facts==null||!"ON_SALE".equals(facts.get("status"))
                    ||!Set.of("title","areaSquareMetres","askingPriceYuan","layout","status").containsAll(facts.keySet())
                    ||facts.values().stream().anyMatch(v->v==null||v.isBlank()||v.length()>300))throw bad();
            facts=Map.copyOf(facts);
        }
        public Map<String,Object> fields(){return Map.of("workId",workId,"runId",runId,"sessionId",sessionId,
                "listingId",listingId,"rowVersion",rowVersion,"platform",platform,"sourceRevision",sourceRevision,
                "contentHash",contentHash,"facts",facts);}
    }
    private static boolean id(String value){return value!=null&&value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static AuthzException bad(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    public static Source parse(Object object){
        if(!(object instanceof Map<?,?> m)||!m.keySet().equals(Set.of("workId","runId","sessionId","listingId","rowVersion","platform","sourceRevision","contentHash","facts"))
                ||!(m.get("rowVersion") instanceof Number n)||!(m.get("facts") instanceof Map<?,?> raw))throw bad();
        Map<String,String> facts=new LinkedHashMap<>();raw.forEach((k,v)->{if(!(k instanceof String s)||!(v instanceof String t))throw bad();facts.put(s,t);});
        try{return new Source(text(m,"workId"),text(m,"runId"),text(m,"sessionId"),text(m,"listingId"),
                new java.math.BigDecimal(n.toString()).longValueExact(),text(m,"platform"),text(m,"sourceRevision"),text(m,"contentHash"),facts);}
        catch(IllegalArgumentException|ArithmeticException invalid){throw bad();}
    }
    private static String text(Map<?,?> m,String k){if(!(m.get(k) instanceof String s))throw bad();return s;}
    public static boolean marked(AgentTaskInvokeRequest request){return request!=null&&(INTENT.equals(request.intent())
            ||request.structuredContext()!=null&&request.structuredContext().containsKey(KEY));}
    public static Source verify(AgentTaskInvokeRequest request){
        if(request==null||!INTENT.equals(request.intent())||!"supervisor-agent".equals(request.sourceAgentId())||!AGENT.equals(request.targetAgentId())
                ||!OWNER.equals(request.domain())||!INSTRUCTION.equals(request.instruction())||!SELECTION.equals(request.skillSelection())
                ||!"json".equals(request.expectedOutput())||!Boolean.FALSE.equals(request.stream())||request.durableMemoryExport()!=null
                ||!id(request.taskId())||!id(request.idempotencyKey())||request.artifactIds()==null||!request.artifactIds().isEmpty()
                ||request.constraints()==null||!request.constraints().isEmpty()||request.structuredContext()==null||!Set.of(KEY).equals(request.structuredContext().keySet()))throw bad();
        var source=parse(request.structuredContext().get(KEY));
        if(!source.runId().equals(request.parentTaskId())||!source.sessionId().equals(request.sessionId()))throw bad();
        return source;
    }
}
