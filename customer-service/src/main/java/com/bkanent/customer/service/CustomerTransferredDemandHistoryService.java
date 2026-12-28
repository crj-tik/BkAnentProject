package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 已确认交易业务原档的需求时间链，只输出正式业务快照与必要审计来源。 */
@Service
public class CustomerTransferredDemandHistoryService {
    private static final Set<String> FIELDS=Set.of("regionRefs","budgetLowerYuan","budgetUpperYuan","exactLayout",
            "preferredLayout","preferredArea","intention");
    private static final Set<String> KINDS=Set.of("OBSERVED_LEGACY","PROFILE_CREATE","PROFILE_EDIT","VERSIONED_PROFILE_EDIT","CONVERSATION_FINALIZE");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CustomerDemandRevisionStore demands;
    private final CustomerTransferredHistoryAccess access;
    public CustomerTransferredDemandHistoryService(JdbcTemplate jdbc,ObjectMapper json,CustomerDemandRevisionStore demands,
            CustomerTransferredHistoryAccess access){this.jdbc=jdbc;this.json=json;this.demands=demands;this.access=access;}
    private record Row(long version,Long previous,String kind,String actor,String snapshot,String hash,String compatible,String compatibleHash,long observed){}
    private record Receipt(String actor,long company,String run,String session,long role,String closure,String result){}
    @Transactional(readOnly=true,isolation=Isolation.READ_COMMITTED)
    public ObjectNode read(long source,String beforeVersion,int limit){
        if(limit<1||limit>50)throw invalid();
        Long before=null;
        if(beforeVersion!=null){
            try{before=Long.parseLong(beforeVersion);if(before<1||!beforeVersion.equals(Long.toString(before)))throw invalid();}
            catch(NumberFormatException e){throw invalid();}
        }
        var scope=access.requireProfile(source,CustomerTransferredHistoryAccess.Action.DEMANDS);
        var head=demands.published(source);
        var out=json.createObjectNode().put("sourceProfileId",Long.toString(source)).put("roleVersion",Long.toString(scope.roleVersion()));
        var items=out.putArray("items");out.putNull("nextCursor");
        if(head==null){
            // 核实真正没有正式历史，不把残缺指针/来源不可用当空清单。
            if(!jdbc.queryForList("SELECT demand_version FROM customer_demand_revision WHERE customer_id=? LIMIT 1",Long.class,source).isEmpty())throw conflict();
            access.requireUnchanged(scope,CustomerTransferredHistoryAccess.Action.DEMANDS);return out;
        }
        long upper=before==null?head.version():Math.min(head.version(),before-1);
        if(upper<0)throw conflict();
        var rows=jdbc.query("""
            SELECT demand_version,previous_version,source_kind,actor_id,snapshot_json,snapshot_hash,
                    compatibility_json,compatibility_hash,observed_at_ms
            FROM customer_demand_revision WHERE customer_id=? AND demand_version<=? ORDER BY demand_version DESC LIMIT ?
            """,(rs,n)->new Row(rs.getLong(1),rs.getObject(2,Long.class),rs.getString(3),rs.getString(4),rs.getString(5),
                rs.getString(6),rs.getString(7),rs.getString(8),rs.getLong(9)),source,upper,limit);
        if(rows.size()!=Math.min(upper,limit))throw conflict();
        long expected=upper;
        for(var row:rows){
            if(row.version()!=expected--||!java.util.Objects.equals(row.previous(),row.version()==1?null:row.version()-1)
                    ||!KINDS.contains(row.kind())||row.observed()<=0)throw conflict();
            var snapshot=verified(row.snapshot(),row.hash());verified(row.compatible(),row.compatibleHash());
            var names=new java.util.HashSet<String>();snapshot.fieldNames().forEachRemaining(names::add);
            if(!names.equals(FIELDS))throw conflict();
            var item=items.addObject().put("demandVersion",Long.toString(row.version())).put("sourceKind",row.kind())
                    .put("observedAt",Instant.ofEpochMilli(row.observed()).toString());
            item.put("originalActor",row.actor()).put("previousVersion",row.previous()==null?null:Long.toString(row.previous()))
                    .putNull("sourceRunId").putNull("sourceSessionId");
            item.set("formalDemand",snapshot);
            if("CONVERSATION_FINALIZE".equals(row.kind())){
                // 源会话来自原真实 UPDATED 结束回执；无变化回执不冒充需求版本的创作来源。
                var provenance=jdbc.query("""
                    SELECT actor_id,company_id,source_run_id,session_id,role_version,closure_id,result_json
                    FROM customer_demand_commit_receipt WHERE customer_id=? AND demand_version=? AND baseline_version=?
                    """,(rs,n)->new Receipt(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getLong(5),
                            rs.getString(6),rs.getString(7)),source,row.version(),row.previous());
                if(provenance.size()!=1)throw conflict();
                var r=provenance.get(0);var result=parse(r.result());
                if(!java.util.Objects.equals(row.actor(),r.actor())||r.company()!=scope.company()||r.role()<1||r.role()>scope.roleVersion()
                        ||!r.closure().equals(result.path("closureId").textValue())||!"UPDATED".equals(result.path("outcome").textValue())
                        ||result.path("demandVersion").longValue()!=row.version()||result.path("previousDemandVersion").longValue()!=row.previous()
                        ||!Long.toString(source).equals(result.path("customerId").textValue())||!validRef(r.run())||!validRef(r.session()))throw conflict();
                item.put("sourceRunId",r.run()).put("sourceSessionId",r.session());
            }
        }
        if(expected>0&&!rows.isEmpty())out.put("nextCursor",Long.toString(rows.get(rows.size()-1).version()));
        access.requireUnchanged(scope,CustomerTransferredHistoryAccess.Action.DEMANDS);
        return out;
    }
    private ObjectNode verified(String raw,String expected){
        var parsed=parse(raw);
        if(!(parsed instanceof ObjectNode object)||!AuthzCanonicalHash.bodyHash(object.toString().getBytes(StandardCharsets.UTF_8)).equals(expected))throw conflict();
        return object;
    }
    private JsonNode parse(String raw){try{return json.readTree(raw);}catch(Exception invalid){throw conflict();}}
    private static boolean validRef(String ref){return ref!=null&&ref.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
