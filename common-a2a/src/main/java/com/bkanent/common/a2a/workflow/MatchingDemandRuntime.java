package com.bkanent.common.a2a.workflow;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** 共用运行态补丁规则。前一完整快照还须由 Customer 按原会话实际账源校验。 */
public final class MatchingDemandRuntime {
    private MatchingDemandRuntime(){}
    static final List<String> FIELDS=List.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea");
    private static final Pattern REF=Pattern.compile("runtime:([1-9][0-9]{0,18}):([1-9][0-9]{0,18}):([1-9][0-9]{0,18}):([a-f0-9]{64})");
    public record Reference(long baseline,long role,long revision,String value){}
    private static final Pattern REOPEN=Pattern.compile("(closure-reopen|demand-rebase|history-demand):([a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}):([1-9][0-9]{0,18})");
    public record ReopenReference(String closureId,long formalVersion,String value,boolean completedClosure) {}

    /** 专用明确重开信号仍须由 Customer 对实际已完成结束回执和当前正式版本校验。 */
    public static ReopenReference reopenReference(JsonNode request){
        ReopenReference found=null;
        for(var node:request.at("/criteria/provenanceRefs")){
            String text=node.textValue();
            if(text==null||(!text.startsWith("closure-reopen:")&&!text.startsWith("demand-rebase:")&&!text.startsWith("history-demand:")))continue;
            var matcher=REOPEN.matcher(text);
            if(found!=null||!matcher.matches()||!referenceOnly(request))throw invalid();
            try{found=new ReopenReference(matcher.group(2),Long.parseLong(matcher.group(3)),text,"closure-reopen".equals(matcher.group(1)));}
            catch(NumberFormatException invalid){throw invalid();}
        }
        return found;
    }


    public static Reference reference(JsonNode criteria){
        Reference found=null;
        var refs=criteria.path("provenanceRefs");
        for(var node:refs){
            String text=node.textValue();
            if(text==null||!text.startsWith("runtime:"))continue;
            var matcher=REF.matcher(text);
            if(found!=null||!matcher.matches())throw invalid();
            try{
                found=new Reference(Long.parseLong(matcher.group(1)),Long.parseLong(matcher.group(2)),Long.parseLong(matcher.group(3)),text);
                if(!matcher.group(4).equals(fingerprint(criteria)))throw invalid();
            }catch(NumberFormatException invalid){throw invalid();}
        }
        if(found==null)throw invalid();
        return found;
    }

    /** 新一轮只携实际前一运行的业务引用。引用本身不是权限或完整来源证明。 */
    public static boolean referenceOnly(JsonNode request){
        var runtime=request.path("runtime");
        return runtime.has("previousRunId")||runtime.has("previousRuntimeRef");
    }
    public static Reference previousReference(JsonNode request){
        var runtime=request.path("runtime");
        if(!referenceOnly(request)||runtime.has("previousCriteria")||!runtime.path("previousRunId").isTextual()
                ||!runtime.path("previousRuntimeRef").isTextual())throw invalid();
        String value=runtime.path("previousRuntimeRef").textValue();var matcher=REF.matcher(value);
        if(!matcher.matches())throw invalid();
        try{
            var ref=new Reference(Long.parseLong(matcher.group(1)),Long.parseLong(matcher.group(2)),Long.parseLong(matcher.group(3)),value);
            if(ref.revision()!=expected(runtime))throw invalid();return ref;
        }catch(NumberFormatException bad){throw invalid();}
    }
    /** 仅 Customer 实际读取的原完整快照可供本地合并；未核实引用不能当作空条件。 */
    public static ObjectNode resolveReference(ObjectMapper json,JsonNode request,JsonNode actualPrior){
        var ref=previousReference(request);
        if(!reference(actualPrior).equals(ref))throw invalid();
        var resolved=(ObjectNode)request.deepCopy();
        var runtime=(ObjectNode)resolved.path("runtime");runtime.remove(List.of("previousRunId","previousRuntimeRef"));
        runtime.set("previousCriteria",actualPrior.deepCopy());
        return resolved;
    }
    public static ObjectNode merge(ObjectMapper json,JsonNode request){
        if(referenceOnly(request))throw invalid();
        var delta=MatchingHardCriteria.normalizePartial(json,request.get("criteria"));
        if(reopenReference(request)!=null)throw invalid();
        for(var ref:delta.path("provenanceRefs")){
            String value=ref.textValue();
            if(value==null||value.startsWith("runtime:")||value.startsWith("runtime-parent:"))throw invalid();
        }
        if(!request.has("runtime"))return delta;
        var runtime=request.path("runtime");
        long revision=expected(runtime);
        JsonNode previous=runtime.get("previousCriteria");
        var result=json.createObjectNode();
        if(revision==0){
            if(previous!=null)throw invalid();
        }else{
            if(previous==null||reference(previous).revision()!=revision)throw invalid();
            for(String field:FIELDS)if(previous.has(field))result.set(field,previous.get(field).deepCopy());
            // 继承字段均指向上次实际完整运行态，旧源原文不跨域复制；全量前版在原账中可追溯。
            result.putArray("provenanceRefs").add("runtime-parent:"+reference(previous).value().substring("runtime:".length()));
        }
        Set<String> clear=new TreeSet<>();
        for(var item:runtime.path("clearFields")){
            String field=item.textValue();
            if(!FIELDS.contains(field)||!clear.add(field)||delta.has(field))throw invalid();
            boolean select=switch(field){
                case "regionRefs"->request.path("useArchive").path("region").asBoolean();
                case "budgetUpperYuan"->request.path("useArchive").has("budgetUnit");
                case "exactLayout"->request.path("useArchive").path("exactLayout").asBoolean();
                default->false;
            };
            if(select)throw invalid();
        }
        for(var item:runtime.path("unresolvedFields")){
            String field=item.textValue();
            if(!List.of("regionRefs","budgetUpperYuan").contains(field)||!clear.add(field)||delta.has(field))throw invalid();
            if(("regionRefs".equals(field)&&request.path("useArchive").path("region").asBoolean())
                    ||("budgetUpperYuan".equals(field)&&request.path("useArchive").has("budgetUnit")))throw invalid();
        }
        if(request.has("regionMentions")){
            if(delta.has("regionRefs")||request.path("useArchive").path("region").asBoolean())throw invalid();
            clear.add("regionRefs");
        }
        clear.forEach(result::remove);
        // 本轮明确采用原档才让 Customer 重新核真实基线；当前已明确的结构增量始终优先。
        var archive=request.path("useArchive");
        if(!delta.has("regionRefs")&&archive.path("region").asBoolean())result.remove("regionRefs");
        if(!delta.has("budgetUpperYuan")&&archive.has("budgetUnit"))result.remove("budgetUpperYuan");
        if(!delta.has("exactLayout")&&archive.path("exactLayout").asBoolean())result.remove("exactLayout");
        for(String field:FIELDS)if(delta.has(field)){
            if(("exactLayout".equals(field)||"preferredArea".equals(field))&&result.path(field).isObject()){
                var merged=(ObjectNode)result.path(field);
                delta.path(field).fields().forEachRemaining(e->merged.set(e.getKey(),e.getValue().deepCopy()));
            }else result.set(field,delta.get(field).deepCopy());
        }
        for(var ref:delta.path("provenanceRefs")){
            String value=ref.textValue();
            if(value==null||value.startsWith("runtime:")||value.startsWith("runtime-parent:"))throw invalid();
            result.withArray("provenanceRefs").add(value);
        }
        return MatchingHardCriteria.normalizePartial(json,result);
    }

    public static long expected(JsonNode runtime){
        var node=runtime.path("expectedRevision");
        if(!node.isIntegralNumber()||!node.canConvertToLong()||node.longValue()<0||node.longValue()==Long.MAX_VALUE)throw invalid();
        return node.longValue();
    }

    public static void stamp(ObjectNode criteria,long baseline,long role,long revision){
        if(baseline<1||role<1||revision<1)throw invalid();
        String digest=fingerprint(criteria);
        criteria.withArray("provenanceRefs").add("runtime:"+baseline+":"+role+":"+revision+":"+digest);
        reference(criteria);
    }

    public static void requireReturned(JsonNode request,JsonNode criteria){
        if(!request.has("runtime"))return;
        var runtime=request.path("runtime");
        var actual=reference(criteria);
        long expected=expected(runtime);
        if(actual.revision()!=expected+1)throw invalid();
        if(expected>0){
            var prior=referenceOnly(request)?previousReference(request):reference(runtime.path("previousCriteria"));
            var reopen=reopenReference(request);
            // 普通原1.0续轮严格沿用旧正式版本；仅专用原结束引用可声明一个精确新版本。
            if(prior.role()!=actual.role()||(reopen==null?prior.baseline():reopen.formalVersion())!=actual.baseline())throw invalid();
            if(reopen!=null){
                boolean proven=false;
                for(var ref:criteria.path("provenanceRefs"))if(reopen.value().equals(ref.textValue()))proven=true;
                if(!proven)throw invalid();
            }
            if(referenceOnly(request)){
                boolean linked=false;String required="runtime-parent:"+prior.value().substring("runtime:".length());
                for(var ref:criteria.path("provenanceRefs"))if(required.equals(ref.textValue()))linked=true;
                if(!linked)throw invalid();
            }
        }
    }

    /** 稳定摘要只包含实际条件及来源引用，排除本修订自引用，字段顺序不构成不同需求。 */
    private static String fingerprint(JsonNode criteria){
        ObjectMapper json=new ObjectMapper();
        if(!(criteria instanceof ObjectNode source))throw invalid();
        var copy=source.deepCopy();
        var refs=copy.path("provenanceRefs");
        if(refs.isArray()){
            copy.remove("provenanceRefs");
            for(var ref:refs)if(ref.isTextual()&&!ref.textValue().startsWith("runtime:"))copy.withArray("provenanceRefs").add(ref);
        }
        return AuthzCanonicalHash.bodyHash(sorted(json,copy).toString().getBytes(StandardCharsets.UTF_8));
    }
    private static JsonNode sorted(ObjectMapper json,JsonNode value){
        if(value.isObject()){
            var result=json.createObjectNode();var fields=new TreeSet<String>();
            value.fieldNames().forEachRemaining(fields::add);
            fields.forEach(f->result.set(f,sorted(json,value.get(f))));return result;
        }
        if(value.isArray()){
            var result=json.createArrayNode();value.forEach(e->result.add(sorted(json,e)));return result;
        }
        return value;
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("INVALID_MATCH_RUNTIME");}
}
