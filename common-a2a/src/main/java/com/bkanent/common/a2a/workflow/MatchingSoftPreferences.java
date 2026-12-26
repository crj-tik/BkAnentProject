package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 硬条件通过后的确定性软偏好分层，未知事实不得冒称完全满足。 */
public final class MatchingSoftPreferences {
    private MatchingSoftPreferences(){}
    public static final String EXACT="EXACT_PREFERENCES",RELAXED="RELAXED_PREFERENCES";
    public record Difference(String field,String preferred,String actual,String description){
        ObjectNode toJson(ObjectMapper json){
            var item=json.createObjectNode().put("field",field).put("preferred",preferred).put("description",description);
            if(actual==null)item.putNull("actual");else item.put("actual",actual);
            return item;
        }
    }
    public record Evaluation(int requested,int satisfied,List<Difference> differences){
        public Evaluation {differences=List.copyOf(differences);}
        public boolean exact(){return differences.isEmpty();}
        public String tier(){return exact()?EXACT:RELAXED;}
        public String reasonSuffix(){
            if(requested==0)return "；未指定软偏好";
            if(exact())return "；全部明确软偏好满足";
            return "；放宽软偏好："+String.join("；",differences.stream().map(Difference::description).toList());
        }
        public ArrayNode jsonDifferences(ObjectMapper json){
            var array=json.createArrayNode();for(var diff:differences)array.add(diff.toJson(json));return array;
        }
    }
    /** 比较原实际房厅/户型与面积，不将自由文字同义、缺字段或面积推测为满足。 */
    public static Evaluation evaluate(JsonNode criteria,String actualLayout,String actualArea){
        List<Difference> differences=new ArrayList<>();int requested=0,satisfied=0;
        String layout=criteria.path("preferredLayout").textValue();
        if(layout!=null&&!layout.isBlank()){
            requested++;
            String original=MatchingHardCriteria.normalize(actualLayout);
            if(original.isBlank())differences.add(new Difference("layout",layout,null,"户型事实未知，未确认满足偏好"));
            else if(layoutMatches(layout,original))satisfied++;
            else {
                var expected=MatchingHardCriteria.parseLayout(layout);var present=MatchingHardCriteria.parseLayout(original);
                boolean uncertain=expected.present()&&(!present.present()
                        ||expected.bedrooms()!=null&&present.bedrooms()==null
                        ||expected.livingRooms()!=null&&present.livingRooms()==null);
                differences.add(new Difference("layout",layout,actualLayout,uncertain?"户型事实不完整，未确认满足偏好":"当前户型与偏好不一致"));
            }
        }
        var area=criteria.path("preferredArea");
        if(area.isObject()){
            requested++;
            BigDecimal min=area.has("minimumSquareMetres")?new BigDecimal(area.path("minimumSquareMetres").textValue()):null;
            BigDecimal max=area.has("maximumSquareMetres")?new BigDecimal(area.path("maximumSquareMetres").textValue()):null;
            if(min==null&&max==null||min!=null&&max!=null&&min.compareTo(max)>0)throw invalid();
            String wanted=min==null?"≤"+decimal(max):max==null?"≥"+decimal(min):decimal(min)+"–"+decimal(max);
            if(actualArea==null||actualArea.isBlank())differences.add(new Difference("areaSquareMetres",wanted,null,"面积事实未知，未确认满足偏好"));
            else{
                BigDecimal actual;
                try{actual=new BigDecimal(actualArea);}catch(NumberFormatException rejected){actual=null;}
                if(actual==null||actual.signum()<0)differences.add(new Difference("areaSquareMetres",wanted,null,"面积事实无法核实，未确认满足偏好"));
                else if(min!=null&&actual.compareTo(min)<0)
                    differences.add(new Difference("areaSquareMetres",wanted,decimal(actual),"实际面积 "+decimal(actual)+"㎡低于偏好下限 "+decimal(min)+"㎡"));
                else if(max!=null&&actual.compareTo(max)>0)
                    differences.add(new Difference("areaSquareMetres",wanted,decimal(actual),"实际面积 "+decimal(actual)+"㎡高于偏好上限 "+decimal(max)+"㎡"));
                else satisfied++;
            }
        }
        return new Evaluation(requested,satisfied,differences);
    }
    private static boolean layoutMatches(String preferred,String actual){
        String p=MatchingHardCriteria.normalize(preferred);
        if(p.equalsIgnoreCase(actual))return true;
        var wanted=MatchingHardCriteria.parseLayout(p);var fact=MatchingHardCriteria.parseLayout(actual);
        if(!wanted.present()||!fact.present())return false;
        return (wanted.bedrooms()==null||Objects.equals(wanted.bedrooms(),fact.bedrooms()))
                &&(wanted.livingRooms()==null||Objects.equals(wanted.livingRooms(),fact.livingRooms()));
    }
    private static String decimal(BigDecimal n){return n.stripTrailingZeros().toPlainString();}
    /** 可选可信评分只用于同一层；没有评分时按已满足偏好数及稳定引用确定顺序。 */
    public record RankKey<T>(T value,Evaluation evaluation,Integer score,String sourceSystem,String sourceId) {
        public RankKey {
            if(evaluation==null||sourceSystem==null||sourceId==null||score!=null&&(score<0||score>100))throw invalid();
        }
    }
    public static <T> List<RankKey<T>> ordered(List<RankKey<T>> keys){
        Comparator<RankKey<T>> order=Comparator.comparingInt(k->k.evaluation().exact()?0:1);
        order=order.thenComparing(RankKey::score,Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Comparator.comparingInt((RankKey<T> k)->k.evaluation().satisfied()).reversed())
                .thenComparing(RankKey::sourceSystem).thenComparing(RankKey::sourceId);
        return keys.stream().sorted(order).toList();
    }
    /** 共用返回边界按实际事实重新算软偏好与层级；评分不能弥补硬条件或错误分类。 */
    public static void requireResult(JsonNode criteria,JsonNode payload){
        var mapper=new ObjectMapper();var keys=new ArrayList<RankKey<JsonNode>>();
        for(var item:payload.path("matches")){
            var summary=item.path("summary");
            var evaluation=evaluate(criteria,summary.path("layout").textValue(),summary.path("areaSquareMetres").textValue());
            String reason=item.path("matchReason").textValue();
            if(!evaluation.tier().equals(item.path("matchTier").textValue())
                    ||!evaluation.jsonDifferences(mapper).equals(item.path("preferenceDifferences"))
                    ||reason==null||!reason.endsWith(evaluation.reasonSuffix()))throw invalid();
            Integer score=item.has("matchScore")?item.path("matchScore").intValue():null;
            keys.add(new RankKey<>(item,evaluation,score,item.at("/listingRef/sourceSystem").textValue(),item.at("/listingRef/sourceId").textValue()));
        }
        if(!keys.equals(ordered(keys)))throw invalid();
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("INVALID_MATCH_PREFERENCE_RESULT");}
}
