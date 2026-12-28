package com.bkanent.agent.client;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** 仅从该原 run 本人已登记用户消息提取明确条件；模型、工具和自由地址不成为用户证据。 */
@Component
public class CustomerMatchDialogueCriteria {
    private static final String MONEY="([0-9]{1,14}(?:\\.[0-9]{1,6})?)";
    private static final String UNIT="(万元|万|元)";
    private static final Pattern UPPER=Pattern.compile("^(?:总价|预算)(?:上限(?:为|是|[:：])?|(?:为|是|[:：])?(?:不超过|不高于|最多|至多))\\s*"+MONEY+"\\s*"+UNIT+"$");
    private static final Pattern RANGE=Pattern.compile("^(?:总价|预算)(?:为|是|[:：])?\\s*"+MONEY+"\\s*"+UNIT+"?\\s*(?:到|至|[-~～—])\\s*"+MONEY+"\\s*"+UNIT+"$");
    private static final Pattern CODE=Pattern.compile("^(?:区域|行政区)(?:代码|编码)(?:为|是|[:：])?\\s*([0-9]{6})$");
    private static final Pattern NAME=Pattern.compile("^(?:区域(?:为|是|[:：])?)?([一-龯]{2,16}区)$");
    private static final Pattern LAYOUT=Pattern.compile("^(?:明确|必须|要求|户型(?:为|是|[:：])?)?([一二两三四五六七八九十零0-9]{1,3}(?:房|室|厅)(?:[一二两三四五六七八九十零0-9]{1,3}厅)?)$");
    private final OrchestrationStore store;private final ObjectMapper json;
    public CustomerMatchDialogueCriteria(OrchestrationStore store,ObjectMapper json){this.store=store;this.json=json;}
    /** 真实当前 run/session/原买方一致，才可打开该已登记消息；没有明确绑定则不推断。 */
    public JsonNode enrich(JsonNode envelope){
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireRunAssociation();
        var context=entry.session().context();
        String run=context.runId(),actor=entry.requireActor(null),session=context.sessionId();
        if(!run.equals(envelope.path("workflowId").textValue()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        String originalSession=store.existingSession(run,actor);
        if(originalSession==null)return envelope;
        if(!session.equals(originalSession))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var original=store.originalRequest(run);
        if(original==null||!actor.equals(original.userId())||!session.equals(original.sessionId()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        Object bound=original.context()==null?null:original.context().get("customerId");
        String requested=envelope.at("/payload/customerId").textValue();
        if(bound==null)return envelope;
        String boundId=bound instanceof String text?text:bound instanceof Integer||bound instanceof Long?bound.toString():"";
        if(!requested.equals(boundId))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        // 选择了具体楼盘时只使用本次显式填写条件，不把会话里提及的其他项目混入交接。
        if(envelope.path("payload").has("projectRelation"))return envelope;
        if(original.userMessage()==null||original.userMessage().isBlank())return envelope;
        var req=(ObjectNode)envelope.deepCopy();var payload=(ObjectNode)req.path("payload");
        // 结构化显式值由 Customer 的当前语义门判定，保留其标准 FAILED 分支。
        var c=payload.has("criteria")?(ObjectNode)payload.path("criteria").deepCopy():json.createObjectNode();
        var selected=payload.path("useArchive");Extracted ex=extract(original.userMessage());boolean used=false;
        if(!c.has("budgetUpperYuan")&&!selected.has("budgetUnit")&&ex.budget()!=null){c.put("budgetUpperYuan",ex.budget());used=true;}
        if(!c.has("regionRefs")&&!selected.path("region").asBoolean()&&ex.region()!=null){c.putArray("regionRefs").add(ex.region());used=true;}
        if(!c.has("exactLayout")&&!selected.path("exactLayout").asBoolean()&&ex.layout()!=null){c.set("exactLayout",ex.layout().toJson(json));used=true;}
        if(!c.has("regionRefs")&&!ex.names().isEmpty()){var hints=payload.putArray("regionMentions");ex.names().forEach(hints::add);used=true;}
        if(used){
            // 只传原消息与本次原买方绑定的摘要引用，不传整段客户对话，不提前落档。
            String digest=AuthzCanonicalHash.bodyHash(original.userMessage().getBytes(StandardCharsets.UTF_8));
            c.withArray("provenanceRefs").add("dialogue:"+run+":"+requested+":"+digest);
        }
        if(!c.isEmpty())payload.set("criteria",c);
        entry.session().requirePermission(context.allowedOperations().contains("customer.match.all")?"customer.match.all":"customer.match.own");
        return req;
    }
    record Extracted(String budget,String region,MatchingHardCriteria.Layout layout,Set<String> names){}
    static Extracted extract(String input){
        // 歧义值/范围错误/非确定性语法交原 Supervisor 补问，不代选。
        if(input.length()>4000)return new Extracted(null,null,null,Set.of());
        Set<String> budgets=new LinkedHashSet<>(),regions=new LinkedHashSet<>(),names=new LinkedHashSet<>();
        Set<MatchingHardCriteria.Layout> layouts=new LinkedHashSet<>();boolean badBudget=false;
        for(String raw:MatchingHardCriteria.normalize(input).split("[，,。；;！!？?\\n]+")){
            String clause=raw.strip();var upper=UPPER.matcher(clause);var range=RANGE.matcher(clause);
            try{
                if(range.matches()){
                    String lowerUnit=range.group(2)==null?range.group(4):range.group(2);
                    BigDecimal rawLower=new BigDecimal(range.group(1));
                    BigDecimal lo=rawLower.signum()==0?BigDecimal.ZERO:new BigDecimal(MatchingHardCriteria.yuan(rawLower,unit(lowerUnit)));
                    BigDecimal hi=new BigDecimal(MatchingHardCriteria.yuan(new BigDecimal(range.group(3)),unit(range.group(4))));
                    budgets.add(MatchingHardCriteria.budgetRange(lo,hi,"YUAN"));
                }else if(upper.matches())budgets.add(MatchingHardCriteria.yuan(new BigDecimal(upper.group(1)),unit(upper.group(2))));
                else if(clause.startsWith("预算")||clause.startsWith("总价"))badBudget=true;
            }catch(IllegalArgumentException invalid){badBudget=true;}
            var code=CODE.matcher(clause);var name=NAME.matcher(clause);var layout=LAYOUT.matcher(clause);
            if(code.matches())regions.add(code.group(1));else if(name.matches())names.add(name.group(1));
            else if(layout.matches()){var parsed=MatchingHardCriteria.parseLayout(layout.group(1));if(parsed.present())layouts.add(parsed);}
        }
        return new Extracted(!badBudget&&budgets.size()==1?budgets.iterator().next():null,
                regions.size()==1&&names.isEmpty()?regions.iterator().next():null,
                layouts.size()==1?layouts.iterator().next():null,
                names.size()<=10?java.util.Collections.unmodifiableSet(names):Set.of());
    }
    private static String unit(String raw){return "元".equals(raw)?"YUAN":"WAN_YUAN";}
}
