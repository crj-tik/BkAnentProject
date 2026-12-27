package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** 匹配硬条件的确定性共用规则；不访问外部地理、房源或模型。 */
public final class MatchingHardCriteria {
    private MatchingHardCriteria(){}
    private static final Pattern EXACT=Pattern.compile("^([0-9]{1,3}|[零一二两三四五六七八九十])(?:室|房)(?:([0-9]{1,3}|[零一二两三四五六七八九十])厅)?$");
    private static final Pattern LIVING=Pattern.compile("^([0-9]{1,3}|[零一二两三四五六七八九十])厅$");
    private static final Pattern REGION=Pattern.compile("[0-9]{6}");
    // 原正式挂牌价格 asking_price_yuan DECIMAL(16,2) 的精确表示范围。
    private static final BigDecimal MAX_YUAN=new BigDecimal("99999999999999.99");
    public static String normalize(String s){return s==null?"":Normalizer.normalize(s,Normalizer.Form.NFKC).strip();}
    public static boolean preciseRegion(String s){return REGION.matcher(normalize(s)).matches();}
    public static String yuan(BigDecimal value,String unit){
        if(value==null||value.signum()<=0)throw invalid();
        BigDecimal y=switch(unit){case "YUAN"->value;case "WAN_YUAN"->value.multiply(BigDecimal.valueOf(10000));default->throw invalid();};
        y=y.stripTrailingZeros();
        if(y.scale()>2||y.compareTo(MAX_YUAN)>0)throw invalid();
        return y.toPlainString();
    }
    public static String budgetRange(BigDecimal lower,BigDecimal upper,String unit){
        if(lower!=null&&upper!=null&&lower.compareTo(upper)>0)throw invalid();
        // 下限为零代表没有最低预算约束；只有实际预算上限必须为正。
        if(lower!=null){if(lower.signum()<0)throw invalid();if(lower.signum()>0)yuan(lower,unit);}
        return yuan(upper,unit);
    }
    public record Layout(Integer bedrooms,Integer livingRooms) {
        public boolean present(){return bedrooms!=null||livingRooms!=null;}
        public ObjectNode toJson(ObjectMapper json){
            var out=json.createObjectNode();
            if(bedrooms!=null)out.put("bedrooms",bedrooms);
            if(livingRooms!=null)out.put("livingRooms",livingRooms);
            return out;
        }
    }
    public static Layout parseLayout(String text){
        String v=normalize(text).replaceAll("\\s+","");
        var m=EXACT.matcher(v);if(m.matches())return new Layout(number(m.group(1)),m.group(2)==null?null:number(m.group(2)));
        m=LIVING.matcher(v);if(m.matches())return new Layout(null,number(m.group(1)));
        return new Layout(null,null);
    }
    private static int number(String n){
        if(n.matches("[0-9]+"))return Integer.parseInt(n);
        return switch(n){case "零"->0;case "一"->1;case "二","两"->2;case "三"->3;case "四"->4;case "五"->5;case "六"->6;case "七"->7;case "八"->8;case "九"->9;case "十"->10;default->throw invalid();};
    }
    /** 含义未知由 WAITING 分支表达，不制造候选。 */
    public static ObjectNode normalizePartial(ObjectMapper json,JsonNode input){
        if(input==null||input.isMissingNode())return json.createObjectNode();
        if(!input.isObject())throw invalid();
        var out=(ObjectNode)input.deepCopy();
        if(out.has("budgetUpperYuan"))out.put("budgetUpperYuan",yuan(new BigDecimal(out.path("budgetUpperYuan").asText()),"YUAN"));
        if(out.has("regionRefs")){
            Set<String> regions=new LinkedHashSet<>();
            for(var ref:out.path("regionRefs")){
                String r=normalize(ref.textValue());if(r.isBlank()||!regions.add(r))throw invalid();
            }
            var a=out.putArray("regionRefs");regions.forEach(a::add);
        }
        var area=out.path("preferredArea");
        if(area.isObject()){
            BigDecimal min=area.has("minimumSquareMetres")?new BigDecimal(area.path("minimumSquareMetres").textValue()):null;
            BigDecimal max=area.has("maximumSquareMetres")?new BigDecimal(area.path("maximumSquareMetres").textValue()):null;
            if(min!=null&&max!=null&&min.compareTo(max)>0)throw invalid();
        }
        var layout=out.path("exactLayout");
        for(String field:List.of("bedrooms","livingRooms"))
            if(layout.has(field)&&(!layout.path(field).canConvertToInt()||layout.path(field).intValue()<0))throw invalid();
        return out;
    }
    public static List<String> missing(JsonNode c){
        var missing=new ArrayList<String>();
        if(!c.path("regionRefs").isArray()||c.path("regionRefs").isEmpty())missing.add("regionRefs");
        if(!c.path("budgetUpperYuan").isTextual())missing.add("budgetUpperYuan");
        return List.copyOf(missing);
    }
    /** 未知事实不满足硬条件，软偏好与原分数不参与此判定。 */
    public static boolean accepts(JsonNode c,String regionRef,BigDecimal price,Layout actual){
        if(!missing(c).isEmpty()||regionRef==null||price==null||price.signum()<=0||price.stripTrailingZeros().scale()>2||price.compareTo(MAX_YUAN)>0)return false;
        boolean region=false;for(var r:c.path("regionRefs"))if(r.textValue().equals(normalize(regionRef)))region=true;
        if(!region||price.compareTo(new BigDecimal(c.path("budgetUpperYuan").textValue()))>0)return false;
        var layout=c.path("exactLayout");
        if(layout.has("bedrooms")&&(actual==null||!Objects.equals(layout.path("bedrooms").intValue(),actual.bedrooms())))return false;
        return !layout.has("livingRooms")||actual!=null&&Objects.equals(layout.path("livingRooms").intValue(),actual.livingRooms());
    }
    public record CandidateFacts<T>(T source,String regionRef,BigDecimal askingPriceYuan,Layout layout){}
    /** 返回原候选引用，不排序、不填未知事实、不生成业务记录。 */
    public static <T> List<CandidateFacts<T>> filter(JsonNode c,List<CandidateFacts<T>> facts){
        if(!missing(c).isEmpty())throw invalid();
        return facts.stream().filter(f->accepts(c,f.regionRef(),f.askingPriceYuan(),f.layout())).toList();
    }
    /** 原条件不得被返回方静默替换；仅本轮明示采用的原档字段可以补充。 */
    public static void requirePreservedInput(JsonNode request,JsonNode received){
        var mapper=new ObjectMapper();
        var actual=normalizePartial(mapper,received.isMissingNode()?null:received);
        MatchingDemandRuntime.requireReturned(request,actual);
        if(MatchingDemandRuntime.referenceOnly(request))requireReferenceDelta(request,actual);
        else requirePreservedFields(request,MatchingDemandRuntime.merge(mapper,request),actual);
    }

    /** 跨域回执仍必须保持本轮明确改动和实际原引用；未传的前版内容由 Customer 本域精确核实。 */
    private static void requireReferenceDelta(JsonNode request,JsonNode actual){
        var delta=normalizePartial(new ObjectMapper(),request.get("criteria"));
        if(request.has("useArchive")||request.has("regionMentions")||request.path("runtime").has("unresolvedFields"))throw invalid();
        for(String field:List.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea")){
            if(delta.has(field)){
                var wanted=delta.path(field);var found=actual.path(field);
                if(wanted.isObject()){
                    if(!found.isObject())throw invalid();
                    var fields=wanted.fields();while(fields.hasNext()){var item=fields.next();if(!item.getValue().equals(found.path(item.getKey())))throw invalid();}
                }else if(!wanted.equals(found))throw invalid();
            }
        }
        for(var clear:request.path("runtime").path("clearFields"))if(actual.has(clear.textValue())||delta.has(clear.textValue()))throw invalid();
        for(var ref:delta.path("provenanceRefs")){
            boolean found=false;for(var candidate:actual.path("provenanceRefs"))if(ref.equals(candidate))found=true;
            if(!found)throw invalid();
        }
    }

    private static void requirePreservedFields(JsonNode request,JsonNode expected,JsonNode actual){
        var archive=request.path("useArchive");
        for(String field:List.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea")){
            if(expected.has(field)){
                if(!expected.path(field).equals(actual.path(field)))throw invalid();
            }else if(actual.has(field)){
                boolean selected=switch(field){
                    case "regionRefs"->archive.path("region").asBoolean();
                    case "budgetUpperYuan"->archive.has("budgetUnit");
                    case "exactLayout"->archive.path("exactLayout").asBoolean();
                    default->false;
                };
                if(!selected)throw invalid();
            }
        }
        for(var ref:expected.path("provenanceRefs")){
            boolean found=false;for(var got:actual.path("provenanceRefs"))if(ref.equals(got))found=true;
            if(!found)throw invalid();
        }
    }
    public static void requireWait(JsonNode request,JsonNode view){
        var actual=view.path("confirmedCriteria");
        MatchingDemandRuntime.requireReturned(request,actual);
        if(MatchingDemandRuntime.referenceOnly(request)){
            if(view.has("unresolvedRegionRefs")||view.has("regionMentions"))throw invalid();
            requireReferenceDelta(request,actual);
            var needed=missing(actual);var fields=new ArrayList<String>();
            for(var field:view.path("requiredConfirmation"))fields.add(field.textValue());
            if(!needed.equals(fields)||needed.isEmpty())throw invalid();return;
        }
        var expected=MatchingDemandRuntime.merge(new ObjectMapper(),request);
        if(view.has("unresolvedRegionRefs")){
            var supplied=expected.path("regionRefs");
            if(!supplied.equals(view.path("unresolvedRegionRefs"))||actual.has("regionRefs"))throw invalid();
            boolean unknown=false;for(var ref:supplied)if(!preciseRegion(ref.textValue()))unknown=true;
            if(!unknown)throw invalid();
            expected.remove("regionRefs");
            requirePreservedFields(request,expected,actual);
        }else requirePreservedFields(request,expected,actual);
        var needed=missing(actual);var fields=new ArrayList<String>();
        for(var f:view.path("requiredConfirmation"))fields.add(f.textValue());
        if(!needed.equals(fields)||needed.isEmpty())throw invalid();
        if(view.has("regionMentions")&&(!needed.contains("regionRefs")||!view.path("regionMentions").equals(request.path("regionMentions"))))throw invalid();
    }
    /** 最终边界仍逐套核硬条件；不替代2.3最新来源或2.4排序。 */
    public static void requireCompletedMatches(JsonNode c,JsonNode result){
        if(!c.equals(result.path("effectiveCriteria")))throw invalid();
        for(var item:result.path("matches")){
            var facts=item.path("layoutFacts");
            var layout=new Layout(facts.path("bedrooms").isIntegralNumber()&&facts.path("bedrooms").canConvertToInt()?facts.path("bedrooms").intValue():null,
                    facts.path("livingRooms").isIntegralNumber()&&facts.path("livingRooms").canConvertToInt()?facts.path("livingRooms").intValue():null);
            var price=item.at("/summary/askingPriceYuan");
            if(!price.isTextual()||!accepts(c,item.path("regionRef").textValue(),new BigDecimal(price.textValue()),layout))throw invalid();
        }
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("INVALID_MATCH_CRITERIA");}
}
