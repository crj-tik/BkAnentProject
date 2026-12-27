package com.bkanent.customer.a2a;
import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.CustomerHistoryRequest;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.memory.*;
import com.bkanent.common.rpc.AuthenticatedPrincipal;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.rpc.CustomerHistorySourceService;
import com.bkanent.memory.runtime.MemoryRpcClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.nio.file.Path;

/** 目标域主动读取已持久提交的原许可，全程仅使用原已签名的新运行身份和真实客户源。 */
@Component
public class CustomerHistoryGrantConsumer {
    @DubboReference(check=false,group=MemoryV2Contract.DUBBO_GROUP,version=MemoryV2Contract.DUBBO_SERVICE_VERSION,parameters={"serialization=fastjson2ctor"})
    private MemoryV2RpcService memory;
    private final JdbcTemplate jdbc;private final ObjectMapper json;private final CustomerHistorySourceService sources;
    private final String keyId,keyFile;
    public CustomerHistoryGrantConsumer(JdbcTemplate jdbc,ObjectMapper json,CustomerHistorySourceService sources,
            @Value("${customer.history.key-id:customer-service-current}") String keyId,
            @Value("${customer.history.private-key-file:}") String keyFile){
        this.jdbc=jdbc;this.json=json;this.sources=sources;this.keyId=keyId;this.keyFile=keyFile;
    }
    public void verify(JsonNode payload,String task){
        var lease=A2aCredentialContext.required();lease.verify();
        var query=CustomerHistoryRequest.from(payload,lease.authorizationContext(),lease.freshness());
        if(query==null)return;
        try{
            if(memory==null||keyFile.isBlank())throw new MemoryException(MemoryErrorCode.MEMORY_UNAVAILABLE);
            var refs=sources.local(query);var plan=CustomerHistoryExport.plan(query,task,refs);
            var client=new MemoryRpcClient(memory,"customer-service",keyId,ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)),()->{
                var current=A2aCredentialContext.required();current.verify();var ctx=current.authorizationContext();
                return new MemoryRpcClient.Actor(new AuthenticatedPrincipal(Long.parseLong(ctx.actorId())),
                        Math.min(ctx.expiresAtEpochSecond(),current.freshness().notAfterEpochSecond()),ctx,current.freshness());
            });
            var response=client.getGrant(plan.recipient(),plan.ref(),plan.grant().scope(),plan.grant().matterId(),plan.grant().purpose());
            CustomerHistoryExport.requireGrant(plan,response);lease.verify();
        }catch(MemoryException failure){throw new AuthzException(failure.code()==MemoryErrorCode.MEMORY_UNAVAILABLE
                ?AuthzErrorCode.AUTHORIZATION_UNAVAILABLE:AuthzErrorCode.PERMISSION_DENIED);}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }
    /** 补问、候选完成或原回执重读仍核最早真实请求和同一持久许可，不能另建新授权。 */
    public void verifyOriginal(){
        var c=A2aCredentialContext.required().authorizationContext();
        var rows=jdbc.query("SELECT patch_json,task_id FROM customer_demand_runtime_revision WHERE actor_id=? AND session_id=? AND run_id=? ORDER BY runtime_revision LIMIT 1",
            (rs,n)->new String[]{rs.getString(1),rs.getString(2)},c.actorId(),c.sessionId(),c.runId());
        if(rows.isEmpty())return;
        try{verify(json.readTree(rows.get(0)[0]),rows.get(0)[1]);}
        catch(AuthzException failure){throw failure;}catch(Exception invalid){throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    }
}
