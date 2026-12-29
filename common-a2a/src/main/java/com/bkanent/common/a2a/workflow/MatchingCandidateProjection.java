package com.bkanent.common.a2a.workflow;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.listing.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 客户匹配与推荐共用事实投影；不从生成文字补事实或打分。 */
public final class MatchingCandidateProjection {
    private MatchingCandidateProjection() {}

    public static String criteriaHash(JsonNode value) {
        return AuthzCanonicalHash.bodyHash(canonical(value).toString().getBytes(StandardCharsets.UTF_8));
    }
    private static JsonNode canonical(JsonNode value) {
        var json = new ObjectMapper();
        if (value.isObject()) {
            var out=json.createObjectNode();
            var keys=new TreeSet<String>();value.fieldNames().forEachRemaining(keys::add);
            for(var key:keys)out.set(key,canonical(value.get(key)));
            return out;
        }
        if(value.isArray()){
            var out=json.createArrayNode();value.forEach(item->out.add(canonical(item)));return out;
        }
        return value;
    }
    public static String hardReason(ListingSourceSnapshot source,JsonNode criteria) {
        var attrs=source.facts().attributes();
        String reason="区域 "+attrs.get("districtCode")+"；当前挂牌价 "+source.facts().totalPrice().amount()
                +" 元，不超过预算上限 "+criteria.path("budgetUpperYuan").textValue()+" 元";
        var wanted=criteria.path("exactLayout");
        if(wanted.has("bedrooms"))reason+="；"+wanted.path("bedrooms").intValue()+" 房符合明确要求";
        if(wanted.has("livingRooms"))reason+="；"+wanted.path("livingRooms").intValue()+" 厅符合明确要求";
        return reason;
    }
    public static ObjectNode item(ObjectMapper json,ListingSourceSnapshot source,String hardReason){
        var facts=source.facts();var attrs=facts.attributes();
        var out=json.createObjectNode().put("listingVersion",source.revision()).put("observedAt",source.observedAt().toString())
                .put("listingStatus","ON_SALE").put("regionRef",attrs.get("districtCode")).put("matchReason",hardReason);
        out.putObject("listingRef").put("sourceSystem",source.listingRef().sourceSystem()).put("sourceId",source.listingRef().sourceId());
        var summary=out.putObject("summary");
        nullable(summary,"title",facts.title());nullable(summary,"address",attrs.get("address"));
        nullable(summary,"layout",attrs.get("layout"));nullable(summary,"areaSquareMetres",facts.areaSquareMetres());
        summary.put("askingPriceYuan",facts.totalPrice().amount());
        var layout=MatchingHardCriteria.parseLayout(attrs.get("layout"));
        if(layout.present())out.set("layoutFacts",layout.toJson(json));
        return out;
    }
    private static void nullable(ObjectNode out,String key,String value){if(value==null)out.putNull(key);else out.put(key,value);}
    public static void requireHard(ListingSourceSnapshot source,String region,JsonNode criteria) {
        if(source==null||!"legacy-local".equals(source.listingRef().sourceSystem())
                ||!"ON_SALE".equals(source.facts().attributes().get("status"))
                ||!source.revision().matches("listing-v[0-9]{1,19}")||!region.equals(source.facts().attributes().get("districtCode")))
            throw invalid();
        var price=source.facts().totalPrice();
        if(price==null||price.unit()!=ListingMoney.Unit.YUAN||!"CNY".equals(price.currency())
                ||!MatchingHardCriteria.accepts(criteria,region,new BigDecimal(price.amount()),
                        MatchingHardCriteria.parseLayout(source.facts().attributes().get("layout"))))throw invalid();
    }
    public static ObjectNode rankedItem(ObjectMapper json,ListingSourceSnapshot source,JsonNode criteria) {
        requireHard(source,source.facts().attributes().get("districtCode"),criteria);
        var evaluation=MatchingSoftPreferences.evaluate(criteria,source.facts().attributes().get("layout"),source.facts().areaSquareMetres());
        var out=item(json,source,hardReason(source,criteria));
        out.put("matchTier",evaluation.tier()).put("matchReason",hardReason(source,criteria)+evaluation.reasonSuffix())
                .set("preferenceDifferences",evaluation.jsonDifferences(json));
        return out;
    }
    public static List<JsonNode> rank(ObjectMapper json,List<ListingSourceSnapshot> snapshots,JsonNode criteria) {
        List<MatchingSoftPreferences.RankKey<JsonNode>> candidates=new ArrayList<>();
        var seen=new HashSet<ListingRef>();
        for(var source:snapshots) {
            if(!seen.add(source.listingRef()))throw invalid();
            var out=rankedItem(json,source,criteria);
            var eval=MatchingSoftPreferences.evaluate(criteria,source.facts().attributes().get("layout"),source.facts().areaSquareMetres());
            candidates.add(new MatchingSoftPreferences.RankKey<>(out,eval,null,source.listingRef().sourceSystem(),source.listingRef().sourceId()));
        }
        return MatchingSoftPreferences.ordered(candidates).stream().limit(10).map(MatchingSoftPreferences.RankKey::value).toList();
    }
    public static void requireRanked(JsonNode criteria,JsonNode candidates) {
        ObjectNode mapping=new ObjectMapper().createObjectNode();mapping.set("effectiveCriteria",criteria);
        mapping.set("matches",candidates);
        MatchingHardCriteria.requireCompletedMatches(criteria,mapping);
        MatchingSoftPreferences.requireResult(criteria,mapping);
        var ids=new HashSet<JsonNode>();
        for(var item:candidates)if(!ids.add(item.path("listingRef")))throw invalid();
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("INVALID_RECOMMENDATION_SOURCE");}
}
