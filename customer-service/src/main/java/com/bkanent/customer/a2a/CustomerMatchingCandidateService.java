package com.bkanent.customer.a2a;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.bkanent.common.listing.*;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/** 同一匹配动作只读准备实际候选，尚不排序、不写业务匹配记录。 */
@Component
public final class CustomerMatchingCandidateService implements CustomerMatchingWorkflowHandler.CandidateProvider {
    // 当前签名窗口内的资源保护；触及技术上限明确失败，不截断为成功/零候选。
    private static final int MAX_PAGES=100;
    private final ListingBuyerMatchClient client;
    private final ObjectMapper json;
    public CustomerMatchingCandidateService(ListingBuyerMatchClient client,ObjectMapper json){this.client=client;this.json=json;}
    @Override public Prepared prepare(long customerId,long roleVersion,JsonNode criteria){
        var lease=A2aCredentialContext.required();
        var layout=criteria.path("exactLayout");
        Integer bedrooms=layout.has("bedrooms")?layout.path("bedrooms").intValue():null;
        Integer living=layout.has("livingRooms")?layout.path("livingRooms").intValue():null;
        String budget=criteria.path("budgetUpperYuan").textValue();
        if(!MatchingHardCriteria.missing(criteria).isEmpty())throw unavailable();
        List<RegionBatch> batches=new ArrayList<>();
        Set<ListingRef> all=new HashSet<>();int pages=0;
        for(var regionNode:criteria.path("regionRefs")){
            String region=regionNode.textValue();
            if(!MatchingHardCriteria.preciseRegion(region))throw unavailable();
            var rows=new ArrayList<ListingSourceSnapshot>();
            String cursor=null;Set<String> seenCursors=new HashSet<>();
            do {
                if(++pages>MAX_PAGES)throw unavailable();
                var reply=client.read(customerId,new ListingBuyerMatchRead.Query(region,budget,cursor,bedrooms,living,List.of()));
                if(reply.items().size()>ListingBuyerMatchRead.MAX_PAGE)throw unavailable();
                for(var item:reply.items()){
                    if(item.status()!=ListingSourceStatus.CURRENT||!all.add(item.listingRef()))throw unavailable();
                    requireHard(item.snapshot(),region,criteria);rows.add(item.snapshot());
                }
                cursor=reply.nextCursor();
                if(cursor!=null&&!seenCursors.add(cursor))throw unavailable();
            }while(cursor!=null);
            batches.add(new RegionBatch(region,List.copyOf(rows)));
        }
        // 全部原搜索后对实际候选按原真实版本+内容摘要逐项再读；不使用搜索缓存作交付。
        var ready=new ArrayList<Candidate>();
        for(var batch:batches){
            for(int i=0;i<batch.rows().size();i+=ListingBuyerMatchRead.MAX_RECHECK){
                var part=batch.rows().subList(i,Math.min(i+ListingBuyerMatchRead.MAX_RECHECK,batch.rows().size()));
                var refs=part.stream().map(s->new ListingBuyerMatchRead.Expected(s.listingRef(),s.revision(),s.contentHash())).toList();
                var reply=client.read(customerId,new ListingBuyerMatchRead.Query(batch.region(),budget,null,bedrooms,living,refs));
                if(reply.nextCursor()!=null||reply.items().size()!=part.size())throw unavailable();
                for(int j=0;j<part.size();j++){
                    var expected=part.get(j);var item=reply.items().get(j);
                    if(!expected.listingRef().equals(item.listingRef()))throw unavailable();
                    if(item.status()==ListingSourceStatus.NOT_ACCESSIBLE||item.status()==ListingSourceStatus.STALE)continue;
                    if(item.status()!=ListingSourceStatus.CURRENT)throw unavailable();
                    var fresh=item.snapshot();
                    if(!expected.revision().equals(fresh.revision())||!expected.contentHash().equals(fresh.contentHash()))throw unavailable();
                    requireHard(fresh,batch.region(),criteria);
                    ready.add(candidate(fresh,criteria));
                }
            }
        }
        lease.verify();
        return new Prepared(List.copyOf(ready));
    }
    private record RegionBatch(String region,List<ListingSourceSnapshot> rows){}
    private static void requireHard(ListingSourceSnapshot snapshot,String region,JsonNode criteria){
        if(snapshot==null||!"legacy-local".equals(snapshot.listingRef().sourceSystem())||!"ON_SALE".equals(snapshot.facts().attributes().get("status"))
                ||!snapshot.revision().matches("listing-v[0-9]{1,19}")||!region.equals(snapshot.facts().attributes().get("districtCode")))
            throw unavailable();
        var money=snapshot.facts().totalPrice();
        if(money==null||money.unit()!=ListingMoney.Unit.YUAN||!"CNY".equals(money.currency())
                ||!MatchingHardCriteria.accepts(criteria,region,new BigDecimal(money.amount()),MatchingHardCriteria.parseLayout(snapshot.facts().attributes().get("layout"))))
            throw unavailable();
    }
    /** 真源快照及仅基于本轮硬条件、实际数值的理由；供下一项软排序/正式记录消费。 */
    public record Candidate(ListingSourceSnapshot snapshot,String hardReason) {
        public ObjectNode item(ObjectMapper json){
            var facts=snapshot.facts();var attrs=facts.attributes();
            var result=json.createObjectNode().put("listingVersion",snapshot.revision()).put("observedAt",snapshot.observedAt().toString())
                    .put("listingStatus","ON_SALE").put("regionRef",attrs.get("districtCode")).put("matchReason",hardReason);
            result.putObject("listingRef").put("sourceSystem",snapshot.listingRef().sourceSystem()).put("sourceId",snapshot.listingRef().sourceId());
            var summary=result.putObject("summary");
            nullable(summary,"title",facts.title());nullable(summary,"address",attrs.get("address"));nullable(summary,"layout",attrs.get("layout"));
            nullable(summary,"areaSquareMetres",facts.areaSquareMetres());summary.put("askingPriceYuan",facts.totalPrice().amount());
            var layout=MatchingHardCriteria.parseLayout(attrs.get("layout"));if(layout.present())result.set("layoutFacts",layout.toJson(json));
            return result;
        }
        private static void nullable(ObjectNode o,String key,String value){if(value==null)o.putNull(key);else o.put(key,value);}
    }
    public static Candidate candidate(ListingSourceSnapshot snap,JsonNode criteria){
        var attrs=snap.facts().attributes();String reason="区域 "+attrs.get("districtCode")+"；当前挂牌价 "+snap.facts().totalPrice().amount()
                +" 元，不超过预算上限 "+criteria.path("budgetUpperYuan").textValue()+" 元";
        var wanted=criteria.path("exactLayout");
        if(wanted.has("bedrooms"))reason+="；"+wanted.path("bedrooms").intValue()+" 房符合明确要求";
        if(wanted.has("livingRooms"))reason+="；"+wanted.path("livingRooms").intValue()+" 厅符合明确要求";
        return new Candidate(snap,reason);
    }
    public record Prepared(List<Candidate> candidates) {
        public Prepared {candidates=List.copyOf(candidates);}
        public void requireCompleted(ObjectMapper json,JsonNode actual){
            var byId=new LinkedHashMap<ListingRef,Candidate>();
            for(var c:candidates)if(byId.put(c.snapshot().listingRef(),c)!=null)throw unavailable();
            if("NO_MATCH".equals(actual.path("outcome").textValue())&&!candidates.isEmpty())throw unavailable();
            Set<ListingRef> used=new HashSet<>();
            for(var item:actual.path("matches")){
                var ref=new ListingRef(item.at("/listingRef/sourceSystem").textValue(),item.at("/listingRef/sourceId").textValue());
                var candidate=byId.get(ref);if(candidate==null||!used.add(ref))throw unavailable();
                var base=candidate.item(json);
                for(String field:List.of("listingRef","listingVersion","observedAt","listingStatus","regionRef","summary","layoutFacts","matchReason"))
                    if(!base.path(field).equals(item.path(field)))throw unavailable();
            }
        }
    }
    private static RagException unavailable(){return new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);}
}
