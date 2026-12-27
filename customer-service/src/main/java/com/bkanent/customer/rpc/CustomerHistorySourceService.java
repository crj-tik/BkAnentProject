package com.bkanent.customer.rpc;
import com.bkanent.common.a2a.A2aAuthorizationProperties;
import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.MatchingDemandRuntime;
import com.bkanent.common.authz.*;
import com.bkanent.common.memory.*;
import com.bkanent.customer.service.CustomerDemandRevisionStore;
import com.bkanent.customer.service.CustomerManagementService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;

/** 客户域权威历史真源。签名用户及专有调用方均须核验，不输出业务内容。 */
@DubboService(serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
@org.springframework.stereotype.Service
public class CustomerHistorySourceService implements CustomerHistorySources {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final A2aAuthorizationProperties auth;
    private final CustomerManagementService management;
    private final CustomerDemandRevisionStore demands;
    private final String memoryPublicKey,memoryKeyId;
    public CustomerHistorySourceService(JdbcTemplate jdbc,ObjectMapper json,A2aAuthorizationProperties auth,
            CustomerManagementService management,CustomerDemandRevisionStore demands,
            @Value("${customer.history.memory-public-key:}") String memoryPublicKey,
            @Value("${customer.history.memory-key-id:memory-service-current}") String memoryKeyId){
        this.jdbc=jdbc;this.json=json;this.auth=auth;this.management=management;this.demands=demands;
        this.memoryPublicKey=memoryPublicKey;this.memoryKeyId=memoryKeyId;
    }
    @Override public List<MemorySourceRef> resolve(Query query,CallerProof signed){
        try{CustomerHistorySources.verify(signed,"agent-service",CustomerHistorySources.digest(query),auth.trustedCallerKeys());}
        catch(RuntimeException invalid){throw denied();}
        return resolveVerified(query);
    }
    /** 目标执行端本域查询必须是原已委托租约，不接受普通上下文代替。 */
    public List<MemorySourceRef> local(Query query){
        var lease=A2aCredentialContext.required();lease.verify();
        if(!lease.versioned()||!query.authorization().equals(lease.authorizationContext())||!query.freshness().equals(lease.freshness())
                ||!"agent-service".equals(lease.verifiedCallerService()))throw denied();
        return resolveVerified(query);
    }
    private List<MemorySourceRef> resolveVerified(Query query){
        if(query==null)throw denied();
        var c=authorize(query.authorization(),query.freshness());var row=locate(c,query.previousRunId());
        if(row.customer()!=query.customerId()||!row.record().equals(query.recordId())||!row.runtime().value().equals(query.runtimeRef()))throw denied();
        var formal=demands.published(row.customer());
        if(formal==null||formal.version()!=query.selectedDemandVersion()||formal.version()<=row.runtime().baseline())throw denied();
        var answer=List.of(match(c,row),demand(c,row,formal));
        if(management.requireMemoryMatchRole(row.customer(),c)!=row.role())throw denied();
        authorize(c,query.freshness());return answer;
    }
    @Override public boolean current(Check check,CallerProof signed){
        try{CustomerHistorySources.verify(signed,"memory-service",CustomerHistorySources.digest(check),Map.of(memoryKeyId,
                com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(memoryPublicKey)));}
        catch(RuntimeException invalid){throw denied();}
        if(check==null||!CustomerHistoryExport.customerSource(check.source()))throw denied();
        var c=authorize(check.authorization(),check.freshness());var source=check.source();
        if(!source.contextKey().equals(CustomerHistoryExport.sourceContext(c)))throw denied();
        var row=locate(c,source.sourceEventId());MemorySourceRef actual;
        if(CustomerHistoryExport.MATCH_SCHEMA.equals(source.version().schemaVersion()))actual=match(c,row);
        else{var formal=demands.published(row.customer());if(formal==null)throw denied();actual=demand(c,row,formal);}
        if(!actual.equals(source)||management.requireMemoryMatchRole(row.customer(),c)!=row.role())throw denied();
        authorize(c,check.freshness());return true;
    }
    private record Row(String record,long customer,long role,String run,String result,String refs,MatchingDemandRuntime.Reference runtime){}
    private Row locate(AuthorizationContext c,String run){
        if(run==null||run.equals(c.runId()))throw denied();
        var rows=jdbc.query("""
            SELECT record_id,customer_id,role_version,run_id,result_json,refs_json FROM customer_match_record
            WHERE actor_id=? AND session_id=? AND run_id=? AND company_id=?
            """,(rs,n)->{try{
                String raw=rs.getString(5);JsonNode result=json.readTree(raw);
                if(!List.of("MATCHED","NO_MATCH").contains(result.path("outcome").asText())||
                    !rs.getString(1).equals(result.path("matchRecordId").textValue())||
                    !Long.toString(rs.getLong(2)).equals(result.path("customerId").textValue()))throw denied();
                var ref=MatchingDemandRuntime.reference(result.path("effectiveCriteria"));
                return new Row(rs.getString(1),rs.getLong(2),rs.getLong(3),rs.getString(4),raw,rs.getString(6),ref);
            }catch(Exception invalid){throw denied();}},c.actorId(),c.sessionId(),run,c.companyId());
        if(rows.size()!=1)throw denied();var row=rows.get(0);
        if(row.role()!=row.runtime().role()||management.requireMemoryMatchRole(row.customer(),c)!=row.role())throw denied();
        return row;
    }
    private MemorySourceRef match(AuthorizationContext c,Row row){
        return new MemorySourceRef(MemorySourceRef.Kind.DOMAIN_RECORD,CustomerHistoryExport.sourceContext(c),row.record(),row.run(),null,
                new MemoryRevision(row.runtime().revision(),MemoryCanonicalHash.contentHash(List.of(row.result(),row.refs())),CustomerHistoryExport.MATCH_SCHEMA));
    }
    private MemorySourceRef demand(AuthorizationContext c,Row row,CustomerDemandRevisionStore.Baseline formal){
        return new MemorySourceRef(MemorySourceRef.Kind.DOMAIN_RECORD,CustomerHistoryExport.sourceContext(c),
                "demand:"+row.customer()+":"+formal.version(),row.run(),null,new MemoryRevision(formal.version(),formal.hash(),CustomerHistoryExport.DEMAND_SCHEMA));
    }
    private AuthorizationContext authorize(AuthorizationContext c,AuthzFreshness fresh){
        try{
            if(!auth.isEnabled()||c==null||fresh==null)throw denied();
            var now=Instant.now();AuthzSignature.verifyContext(c,"agent-service",auth.authorityKeys(),now);AuthzSignature.verifyFreshness(fresh,auth.authorityKeys(),now);
            if(!c.actorId().equals(fresh.userId())||c.permissionRevision()!=fresh.permissionRevision()||c.credentialEpoch()!=fresh.credentialEpoch()
                    ||!c.permissionHash().equals(fresh.permissionHash())||fresh.status()!=AuthorizationStatus.ACTIVE||c.companyId()==null||c.companyId()<=0
                    ||c.runId()==null||c.sessionId()==null||!c.allowedOperations().contains("agent.chat.use")
                    ||(!c.allowedOperations().contains("customer.match.own")&&!c.allowedOperations().contains("customer.match.all"))
                    ||(!c.allowedOperations().contains("listing.read")&&!c.allowedOperations().contains("listing.read.all")))throw denied();
            return c;
        }catch(RuntimeException invalid){throw denied();}
    }
    private static MemoryException denied(){return new MemoryException(MemoryErrorCode.FORBIDDEN);}
}
