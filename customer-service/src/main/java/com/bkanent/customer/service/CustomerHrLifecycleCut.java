package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.Set;
import com.bkanent.common.authz.HrHandoffJdbcPages;
import org.springframework.jdbc.core.JdbcTemplate;

/** 同一 Customer 快照的原属和寿命依据；未签全域、接手或写操作。 */
final class CustomerHrLifecycleCut {
    private static final int PER_ITEM=64; // 原单项历史链安全界限，不是本案项目数量。
    private final JdbcTemplate jdbc;
    CustomerHrLifecycleCut(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    static final Observation UNKNOWN=new Observation(false,null,null,0,0,0);
    // 切片中最后一个能匹配的当前资产并不是全集。先按原经办及任何存续归属相关性枚举。
    Observation read(CaseSource scope,String caseDigest,java.util.function.Supplier<String> exactActiveCut) {
        return read(scope,caseDigest,exactActiveCut,null);
    }
    record LiveItems(java.util.Set<Long> profiles,java.util.Set<Long> inquiries) { }
    Observation read(CaseSource scope,String caseDigest,java.util.function.Supplier<String> exactActiveCut,Long requestedOldStore) {
        return readCurrent(scope,caseDigest,ignored->exactActiveCut.get(),requestedOldStore,CustomerHrCompletedLineage.PRISTINE);
    }
    Observation readCurrent(CaseSource scope,String caseDigest,java.util.function.Function<LiveItems,String> exactActiveCut,
            Long requestedOldStore,CustomerHrCompletedLineage.Reader settled) {
        return readCurrent(scope,caseDigest,exactActiveCut,requestedOldStore,settled,null);
    }
    Observation readCurrent(CaseSource scope,String caseDigest,java.util.function.Function<LiveItems,String> exactActiveCut,
            Long requestedOldStore,CustomerHrCompletedLineage.Reader settled,Long provenProjectStore) {
        return readCurrent(scope,caseDigest,exactActiveCut,requestedOldStore,settled,provenProjectStore,null);
    }
    // 本库已封同案页的局部重核，沿原生命周期逐项判定；只返回本页证据，不能当作完整来源。
    Observation readCurrentPage(CaseSource scope,String caseDigest,java.util.Set<Long> profileIds,java.util.Set<Long> inquiryIds,
            java.util.function.Function<LiveItems,String> exactActiveCut,Long requestedOldStore,CustomerHrCompletedLineage.Reader settled){
        if(profileIds==null||inquiryIds==null||profileIds.isEmpty()||profileIds.size()>HrHandoffJdbcPages.PAGE_SIZE
                ||inquiryIds.size()>HrHandoffJdbcPages.PAGE_SIZE||profileIds.stream().anyMatch(n->n==null||n<1)
                ||inquiryIds.stream().anyMatch(n->n==null||n<1))return UNKNOWN;
        var ids=new ArrayList<Id>();
        inquiryIds.stream().sorted().forEach(n->ids.add(new Id("INQUIRY",n)));
        profileIds.stream().sorted().forEach(n->ids.add(new Id("PROFILE",n)));
        return readCurrent(scope,caseDigest,live->live.profiles().equals(profileIds)&&live.inquiries().equals(inquiryIds)
                ?exactActiveCut.apply(live):null,requestedOldStore,settled,null,List.copyOf(ids));
    }
    private Observation readCurrent(CaseSource scope,String caseDigest,java.util.function.Function<LiveItems,String> exactActiveCut,
            Long requestedOldStore,CustomerHrCompletedLineage.Reader settled,Long provenProjectStore,List<Id> exactPage) {
        if(requestedOldStore!=null&&requestedOldStore<1)return UNKNOWN;
        long who=scope.outgoing();
        var dangling=jdbc.queryForObject("""
                SELECT CASE WHEN EXISTS(SELECT 1 FROM customer_profile WHERE owner_user_id IS NULL OR owner_user_id<=0)
                     OR EXISTS(SELECT 1 FROM customer_listing_inquiry WHERE owner_user_id IS NULL OR owner_user_id<=0)
                     OR EXISTS(SELECT 1 FROM customer_hr_lifecycle_event WHERE edge='REMOVED' AND (before_owner IS NULL OR before_owner<=0))
                     THEN 1 ELSE 0 END
                """,Integer.class);
        // 不可归属的遗留资料不可用现经纪编号/门店猜一个人，也不可伪造与本案无关。
        if (!Integer.valueOf(0).equals(dangling)) return UNKNOWN;
        var relevant=exactPage!=null?exactPage:com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
                SELECT item_kind,resource_id FROM (
                  SELECT 'PROFILE' AS item_kind,p.id AS resource_id FROM customer_profile p
                   LEFT JOIN customer_profile_original_store o ON o.profile_id=p.id
                   WHERE p.owner_user_id=? OR o.initial_owner_user_id=?
                  UNION SELECT 'INQUIRY',i.id FROM customer_listing_inquiry i LEFT JOIN customer_inquiry_day_store_origin q ON q.inquiry_id=i.id
                   LEFT JOIN customer_profile p ON p.id=i.customer_id LEFT JOIN customer_profile_original_store o ON o.profile_id=p.id
                   WHERE i.owner_user_id=? OR q.actor_user_id=? OR p.owner_user_id=? OR o.initial_owner_user_id=?
                  UNION SELECT item_kind,resource_id FROM customer_hr_creation_coverage WHERE operation_actor_id=? OR asset_owner_at_create=?
                  UNION SELECT item_kind,resource_id FROM customer_hr_lifecycle_event WHERE before_owner=? OR after_owner=?
                ) candidates ORDER BY item_kind,resource_id /* HR_PAGE */
                """,(r,n)->new Id(r.getString(1),r.getLong(2)),who,who,who,who,who,who,who,who,who,who);
        if (relevant.isEmpty()&&provenProjectStore==null) return UNKNOWN; // 无可信原属时，不签整个 Customer 为空。
        Long store=provenProjectStore; int closed=0;
        var profiles=new java.util.LinkedHashSet<Long>();
        var inquiries=new java.util.LinkedHashSet<Long>();
        var seal=new StringBuilder("customer-hr-forward-lifecycle-v1\n").append(caseDigest);
        // 按原确定顺序和类型在同一事务有界批读，逐项证明仍使用原判定（缺项绝不等价为空）。
        for(int offset=0;offset<relevant.size();){
            String kind=relevant.get(offset).kind();
            boolean profile="PROFILE".equals(kind);
            if(!profile&&!"INQUIRY".equals(kind))return UNKNOWN;
            int end=offset;
            while(end<relevant.size()&&end-offset<HrHandoffJdbcPages.PAGE_SIZE&&kind.equals(relevant.get(end).kind()))end++;
            var part=relevant.subList(offset,end);
            offset=end;
            var ids=part.stream().map(Id::value).toList();
            if(ids.stream().anyMatch(n->n<1)||Set.copyOf(ids).size()!=ids.size())return UNKNOWN;
            var anchors=sources(kind,ids,scope);
            var physicals=physicals(kind,ids);
            var histories=histories(kind,ids);
            var completed=settled.completedBatch(kind,ids);
            if(anchors.size()!=ids.size()||physicals.size()!=ids.size()||histories.size()!=ids.size()
                    ||!completed.keySet().equals(Set.copyOf(ids)))return UNKNOWN;
            for(var id:part){
            var anchor=anchors.get(id.value());
            if(anchor==null)return UNKNOWN;
            var current=physicals.get(id.value());
            if(current==null||!Long.valueOf(anchor.profile()).equals(current.profile()))return UNKNOWN;
            var events=histories.get(id.value());
            if(events==null||events.isEmpty()||events.size()>PER_ITEM)return UNKNOWN;
            var hops=completed.get(id.value());
            if(hops==null)return UNKNOWN;
            var original=new CustomerHrCompletedLineage.Party(anchor.owner(),anchor.broker());
            var active=original;
            Snap state=null; Long terminal=null; String closingBefore=null;
            boolean touched=original.user()==who;
            int used=0;
            var historical=new StringBuilder();
            var cases=new java.util.HashSet<java.util.UUID>();
            for(var event:events) {
                var next=event.after();
                if(!Long.valueOf(anchor.profile()).equals(next.profile())||next.owner()==null||next.broker()==null||next.deleted()==null)return UNKNOWN;
                var after=new CustomerHrCompletedLineage.Party(next.owner(),next.broker());
                if(!after.valid())return UNKNOWN;
                if (state==null) {
                    if (!"CREATED".equals(event.edge()) || !event.before().equals(Snap.EMPTY) || next.deleted()!=0
                            || (profile ? next.status()!=null : !"OPEN".equals(next.status())) || !active.equals(after)) return UNKNOWN;
                } else {
                    if (!"CHANGED".equals(event.edge()) || !state.equals(event.before())) return UNKNOWN;
                    if(!active.equals(after)){
                        // 变更责任不能用现字段反推：一条有效旧案逐项对应一条不改正文状态的物理变更。
                        if(used>=hops.size()||state.deleted()!=0||next.deleted()!=0||"CLOSED".equals(state.status())
                                ||!Objects.equals(state.status(),next.status()))return UNKNOWN;
                        var hop=hops.get(used++);
                        if(!hop.before().equals(active)||!hop.after().equals(after)||active.user()==after.user()
                                || !cases.add(hop.ref()))return UNKNOWN;
                        active=after;touched|=active.user()==who;
                        historical.append(':').append(event.number()).append(':').append(hop.digest());
                    }else if (profile) {
                        if (next.status()!=null || (next.deleted()!=0 && next.deleted()!=1) || next.deleted()<state.deleted()) return UNKNOWN;
                        if (state.deleted()==0 && next.deleted()==1) terminal=event.number();
                    } else {
                        if (next.deleted()!=0 || next.status()==null) return UNKNOWN;
                        if (!next.status().equals(state.status())) {
                            if (!(("OPEN".equals(state.status()) && ("FOLLOWING".equals(next.status()) || "CLOSED".equals(next.status())))
                                    || ("FOLLOWING".equals(state.status()) && "CLOSED".equals(next.status())))) return UNKNOWN;
                            if ("CLOSED".equals(next.status())) { terminal=event.number(); closingBefore=state.status(); }
                        }
                    }
                }
                state=next;
            }
            if(used!=hops.size() || !current.equals(state)) return UNKNOWN;
            if(!touched) {
                // 继承档案也会枚举旧人的已结问询。仅在原店终态和原操作均可核时，不将其算作本次经办。
                if(profile || !"CLOSED".equals(current.status()) || terminal==null
                        ||terminal(id,anchor,scope,active,terminal,closingBefore)==null) return UNKNOWN;
                continue;
            }
            // 本人只有经确证的当前责任；转出过的合法记载不再作为当前范围，外店也不移动。
            if(active.user()!=who||requestedOldStore!=null&&!requestedOldStore.equals(anchor.store()))continue;
            if(store!=null&&!store.equals(anchor.store()))return UNKNOWN;
            store=anchor.store();
            seal.append('\n').append(id.kind()).append(':').append(id.value()).append(':').append(events.get(events.size()-1).number())
                .append(':').append(anchor.originA()).append(':').append(anchor.originB()).append(historical);
            boolean isClosed=profile?current.deleted()==1:"CLOSED".equals(current.status());
            if (isClosed) {
                if (terminal==null) return UNKNOWN;
                var proof=terminal(id,anchor,scope,active,terminal,closingBefore);
                if (proof==null) return UNKNOWN;
                seal.append(':').append(terminal).append(':').append(proof); closed++;
            } else if (profile) profiles.add(id.value()); else inquiries.add(id.value());
            }
        }
        // 真实来源的内容版本按本次现属清单再核；权威范围不能由原演员字段替代。
        if (!profiles.isEmpty()||!inquiries.isEmpty()) {
            var exact=exactActiveCut.apply(new LiveItems(java.util.Set.copyOf(profiles),java.util.Set.copyOf(inquiries)));
            if(exact==null) return UNKNOWN;
            seal.append('\n').append(exact);
        }
        return store==null?UNKNOWN:new Observation(true,store,sha(seal.toString()),profiles.size(),inquiries.size(),closed);
    }

    private Map<Long,Anchor> sources(String kind,List<Long> ids,CaseSource scope) {
        var rows=jdbc.query("""
                SELECT j.resource_id,j.profile_id,j.company_id,j.original_store_id,j.operation_actor_id,j.asset_owner_at_create,
                    j.ingress_digest,j.source_primary_digest,j.source_secondary_digest,
                    p.profile_type,o.profile_type AS origin_type,p.deleted AS profile_deleted,
                    o.company_id AS pc,o.store_org_id AS ps,o.initial_owner_user_id AS po,o.initial_broker_id AS pb,
                    o.ingress_binding_sha256,o.signed_scope_sha256,
                    i.customer_id,i.listing_id,q.listing_id AS qlisting,q.actor_user_id AS qa,q.broker_id AS qb,
                    q.company_id AS qc,q.current_store_org_id AS qs,q.ingress_body_hash,q.command_digest,q.receipt_digest
                  FROM customer_hr_creation_coverage j LEFT JOIN customer_profile p ON p.id=j.profile_id
                  LEFT JOIN customer_profile_original_store o ON o.profile_id=j.profile_id
                  LEFT JOIN customer_listing_inquiry i ON i.id=j.inquiry_id
                  LEFT JOIN customer_inquiry_day_store_origin q ON q.inquiry_id=i.id
                 WHERE j.item_kind=? AND j.resource_id IN (
                """+placeholders(ids)+") ORDER BY j.resource_id",(r,n)->{
            var id=new Id(kind,r.getLong("resource_id"));
            boolean profileKind="PROFILE".equals(kind);
            long store=r.getLong("original_store_id"),profile=r.getLong("profile_id");
            long broker=r.getLong(profileKind?"pb":"qb"),originalOwner=r.getLong(profileKind?"po":"qa");
            String primary=r.getString("source_primary_digest"),second=r.getString("source_secondary_digest"),ingress=r.getString("ingress_digest");
            if (profile<=0 || store<=0 || broker<=0 || r.getLong("company_id")!=scope.company() || r.getLong("pc")!=scope.company()
                    || originalOwner<1 || r.getLong("operation_actor_id")!=originalOwner || r.getLong("asset_owner_at_create")!=originalOwner
                    || r.getLong("ps")!=store || !hash(ingress) || !hash(primary) || !hash(second)
                    || !Objects.equals(r.getString("profile_type"),r.getString("origin_type"))) return new SourceRow(id.value(),null);
            if ("PROFILE".equals(id.kind())) {
                if(profile!=id.value() || !("CUSTOMER".equals(r.getString("profile_type")) || "OWNER".equals(r.getString("profile_type")))
                        || !ingress.equals(r.getString("ingress_binding_sha256")) || !primary.equals(ingress)
                        || !second.equals(r.getString("signed_scope_sha256"))) return new SourceRow(id.value(),null);
            } else if (!"CUSTOMER".equals(r.getString("profile_type")) || profile!=r.getLong("customer_id")
                    || r.getLong("listing_id")<1 || r.getLong("listing_id")!=r.getLong("qlisting")
                    || r.getLong("qa")!=originalOwner || r.getLong("qb")!=broker || r.getLong("qc")!=scope.company() || r.getLong("qs")!=store
                    || !primary.equals(r.getString("command_digest")) || !second.equals(r.getString("receipt_digest"))
                    || !ingress.equals(r.getString("ingress_body_hash"))) return new SourceRow(id.value(),null);
            return new SourceRow(id.value(),new Anchor(store,originalOwner,broker,profile,primary,second));
        },kindArgs(kind,ids));
        var byId=new HashMap<Long,Anchor>();
        for(var row:rows){
            if(row.anchor()==null||!ids.contains(row.id())||byId.putIfAbsent(row.id(),row.anchor())!=null)return Map.of();
        }
        return byId;
    }

    private Map<Long,Snap> physicals(String kind,List<Long> ids) {
        String sql="PROFILE".equals(kind) ? "SELECT id,id,owner_user_id,broker_id,deleted,NULL FROM customer_profile WHERE id IN ("
                : "SELECT id,customer_id,owner_user_id,broker_id,deleted,status FROM customer_listing_inquiry WHERE id IN (";
        var rows=jdbc.query(sql+placeholders(ids)+") ORDER BY id",(r,n)->new PhysicalRow(r.getLong(1),
                new Snap(r.getObject(2,Long.class),r.getObject(3,Long.class),r.getObject(4,Long.class),r.getObject(5,Integer.class),r.getString(6))),ids.toArray());
        var byId=new HashMap<Long,Snap>();
        for(var row:rows){
            if(!ids.contains(row.id())||byId.putIfAbsent(row.id(),row.snap())!=null)return Map.of();
        }
        return byId;
    }
    private Map<Long,List<Edge>> histories(String kind,List<Long> ids) {
        // 每项仍只取到原上限加一，用于识别超长历史；不是截掉超限事件后继续放行。
        var rows=jdbc.query("""
                SELECT resource_id,event_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,
                    after_profile_id,after_owner,after_broker,after_deleted,after_status
                FROM (
                    SELECT resource_id,event_id,edge,before_profile_id,before_owner,before_broker,before_deleted,before_status,
                        after_profile_id,after_owner,after_broker,after_deleted,after_status,
                        ROW_NUMBER() OVER (PARTITION BY resource_id ORDER BY event_id) AS item_history_row
                    FROM customer_hr_lifecycle_event WHERE item_kind=? AND resource_id IN (
                """+placeholders(ids)+")) h WHERE item_history_row<="+(PER_ITEM+1)+" ORDER BY resource_id,event_id",
                (r,n)->new HistoryRow(r.getLong(1),new Edge(r.getLong(2),r.getString(3),
                        new Snap(r.getObject(4,Long.class),r.getObject(5,Long.class),r.getObject(6,Long.class),r.getObject(7,Integer.class),r.getString(8)),
                        new Snap(r.getObject(9,Long.class),r.getObject(10,Long.class),r.getObject(11,Long.class),r.getObject(12,Integer.class),r.getString(13)))),kindArgs(kind,ids));
        var byId=new HashMap<Long,List<Edge>>();
        for(var row:rows){
            if(!ids.contains(row.id()))return Map.of();
            byId.computeIfAbsent(row.id(),ignored->new ArrayList<>()).add(row.edge());
        }
        return byId;
    }
    private static String placeholders(List<Long> ids){
        return String.join(",",Collections.nCopies(ids.size(),"?"));
    }
    private static Object[] kindArgs(String kind,List<Long> ids){
        var args=new ArrayList<Object>();args.add(kind);args.addAll(ids);return args.toArray();
    }
    private record SourceRow(long id,Anchor anchor){}
    private record PhysicalRow(long id,Snap snap){}
    private record HistoryRow(long id,Edge edge){}
    private String terminal(Id id,Anchor anchor,CaseSource scope,CustomerHrCompletedLineage.Party current,long event,String statusBefore) {
        var rows=jdbc.query("""
                SELECT ingress_body_digest,signed_scope_digest FROM customer_hr_lifecycle_terminal
                WHERE event_id=? AND item_kind=? AND resource_id=? AND company_id=? AND original_store_id=? AND actor_user_id=? AND broker_id=?
                """,(r,n)->new Proof(r.getString(1),r.getString(2)),event,id.kind(),id.value(),scope.company(),anchor.store(),current.user(),current.broker());
        if (rows.size()!=1 || !hash(rows.get(0).body()) || !hash(rows.get(0).signed())) return null;
        var proof=rows.get(0);
        if (statusBefore!=null) {
            var cross=jdbc.query("""
                    SELECT s.status_before,s.status_after,s.action_code,s.ingress_body_sha256,s.signed_scope_sha256
                    FROM customer_inquiry_status_origin s JOIN customer_listing_inquiry i ON i.id=s.inquiry_id AND i.listing_id=s.listing_id
                    WHERE s.inquiry_id=? AND s.company_id=? AND s.actor_user_id=? AND s.responsible_broker_id=?
                    """,(r,n)->statusBefore.equals(r.getString(1)) && "CLOSED".equals(r.getString(2)) && "OWNER_STATUS_UPDATE".equals(r.getString(3))
                    && proof.body().equals(r.getString(4)) && proof.signed().equals(r.getString(5)),id.value(),scope.company(),current.user(),current.broker());
            if (cross.stream().filter(Boolean::booleanValue).count()!=1) return null;
        }
        return sha(proof.body()+"\n"+proof.signed());
    }
    private static String sha(String x) { return AuthzCanonicalHash.bodyHash(x.getBytes(StandardCharsets.US_ASCII)); }
    private static boolean hash(String x) { return x!=null && x.matches("[0-9a-f]{64}"); }
    record Observation(boolean exactCurrentCustomerScope,Long originalStore,String scopeDigest,int ongoingProfiles,int ongoingInquiries,int provenClosed) { }
    private record Id(String kind,long value) { }
    private record Anchor(long store,long owner,long broker,long profile,String originA,String originB) { }
    private record Snap(Long profile,Long owner,Long broker,Integer deleted,String status) { private static final Snap EMPTY=new Snap(null,null,null,null,null); }
    private record Edge(long number,String edge,Snap before,Snap after) { }
    private record Proof(String body,String signed) { }
}
