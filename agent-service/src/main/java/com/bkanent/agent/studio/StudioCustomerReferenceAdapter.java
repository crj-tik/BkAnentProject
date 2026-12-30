package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import org.springframework.beans.factory.annotation.Value;
import com.bkanent.common.authz.*;
import com.bkanent.common.customer.StudioCustomerRef;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.CustomerStudioReferenceRpcService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import static com.bkanent.common.customer.StudioCustomerRef.*;

/** 客户类型指买卖方源档或原楼盘关系，不用 Person ID 代替，也不凭角色名判定已经实名。 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioCustomerReferenceAdapter implements StudioConversationIngress.RefAdapter {
    private final String keyId, signingSecret;
    private final ObjectProvider<CustomerStudioReferenceRpcService> customer;
    public StudioCustomerReferenceAdapter(
            @Value("${agent.studio.v3.customer-reference-key-id:agent-customer-studio-ref-current}") String keyId,
            @Value("${agent.studio.v3.customer-reference-signing-secret:${CUSTOMER_STUDIO_REF_RPC_SECRET:}}") String signingSecret,
            @Qualifier("customerStudioReferenceBridge") ObjectProvider<CustomerStudioReferenceRpcService> customer){
        this.keyId=keyId;this.signingSecret=signingSecret;this.customer=customer;
    }
    public boolean accepts(String type){return StudioCustomerRef.supported(type);}
    static String workType(String type){ return switch(type){case BUYER -> "customer";case OWNER -> "owner";case BUYER_PROJECT_RELATION->"buyerProjectRelation";default->throw StudioException.invalid("客户引用类型无效");};}
    public Map<String,Object> resolve(String actor,String type,String id,Long version){
        if(!accepts(type)||version!=null && version<1||id==null||!id.matches("[1-9][0-9]{0,18}"))throw StudioException.invalid("请选择有效的买卖方源档或楼盘关系");
        long numeric;try{numeric=Long.parseLong(id);}catch(NumberFormatException e){throw StudioException.invalid("客户引用编号无效");}
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","请重新登录");
        var session=entry.session();
        try{
            entry.requireActor(actor);session.requirePermission(session.context().allowedOperations().contains("customer.read.all")?"customer.read.all":"customer.read");
        }catch(AuthzException rejected){
            if(rejected.code()==AuthzErrorCode.PERMISSION_DENIED)throw new StudioException(HttpStatus.FORBIDDEN,"ACTION_NOT_ALLOWED","当前角色无客户读取权限");
            if(rejected.code().httpStatus()==401)throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","登录授权已失效");
            throw unavailable();
        }
        var rpc=customer.getIfAvailable();var secret=signingSecret;
        if(rpc==null || keyId==null || secret==null || secret.getBytes(StandardCharsets.UTF_8).length<32)throw unavailable();
        var key=secret.getBytes(StandardCharsets.UTF_8);
        var auth=new AuthzResponse(session.snapshot(),session.context(),session.freshness());
        var req=new Request(UUID.randomUUID().toString(),type,numeric,version,AuthzCanonicalHash.signedResponseHash(auth));
        long now=Instant.now().getEpochSecond(),expires=Math.min(now+45,Math.min(session.freshness().notAfterEpochSecond(),
                Math.min(session.context().expiresAtEpochSecond(),session.context().runHardDeadlineEpochSecond())));
        if(expires<=now)throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","授权已过期");
        var caller=RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,PROVIDER,CONSUMER,
                RagOperation.READ,req.requestId(),req.digest(),RagActorMode.USER,actor,now,expires,null,null),key);
        try{
            var response=rpc.readStudioCustomerRef(req,caller,auth);
            if(response==null || response.fact()==null || response.proof()==null)throw unavailable();
            var fact=response.fact();var proof=response.proof();
            if(!type.equals(fact.type()) || fact.id()!=numeric || version!=null && version!=fact.version() || !actor.equals(proof.actorId())
                    || proof.actorMode()!=RagActorMode.USER || proof.expiresAtEpochSecond()>expires)throw unavailable();
            RagRequestSigner.verify(proof,StudioCustomerRef.responseDigest(req,fact),CONSUMER,RagOperation.READ,req.requestId(),null,
                    new RagSigningKey(caller.keyId(),PROVIDER,null,Set.of(RagOperation.READ),key),Instant.now());
            entry.requireActor(actor);
            var ref=new LinkedHashMap<String,Object>();
            ref.put("type",workType(type));ref.put("id",id);ref.put("sourceSystem","customer-role-reference");
            ref.put("customerRefType",type);ref.put("sourceRevision","source:"+fact.version());
            ref.put("readReceipt",StudioCustomerRef.responseDigest(req,fact));
            if(fact.demandVersion()!=null)ref.put("demandVersion",fact.demandVersion());
            // 业务组件不持有 bindingRef；只有当前关系经办人的原匹配可在服务端使用，且不等于获准查旧源档。
            if(fact.sourceProfileId()!=null){ref.put("matchSourceProfileId",Long.toString(fact.sourceProfileId()));ref.put("matchBindingRef",fact.bindingRef());}
            if(fact.bindingRef()!=null)ref.put("currentBinding",fact.bindingRef());
            return ref;
        }catch(RagException rejected){
            switch(rejected.code()){
                case SOURCE_VERSION_CONFLICT: throw StudioException.conflict("SOURCE_VERSION_CONFLICT","客户资料或楼盘关系已变化，请刷新后重选");
                case NOT_FOUND,FORBIDDEN: throw new StudioException(HttpStatus.NOT_FOUND,"SOURCE_NOT_ACCESSIBLE","客户资料不存在或当前账号无权访问");
                default: throw unavailable();
            }
        }catch(AuthzException rejected){
            if(rejected.code()==AuthzErrorCode.PERMISSION_DENIED)throw new StudioException(HttpStatus.NOT_FOUND,"SOURCE_NOT_ACCESSIBLE","客户资料不存在或当前账号无权访问");
            throw unavailable();
        }catch(StudioException e){throw e;}catch(RuntimeException transportFailure){throw unavailable();}
    }
    private static StudioException unavailable(){return StudioException.unavailable("客户权威来源未就绪，不回退旧档或按人推断");}
}
