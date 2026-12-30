package com.bkanent.customer.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.customer.StudioCustomerRef;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.CustomerStudioReferenceRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.service.CustomerBuyerProjectRelationService;
import com.bkanent.customer.service.CustomerManagementService;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import static com.bkanent.common.customer.StudioCustomerRef.*;

/** 仅消费对话原登录角色下的一次明确引用，不将 Agent 服务密钥、人员 UUID 或房源送审许可当客户权限。 */
@DubboService(serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
public class CustomerStudioReferenceRpcServiceImpl implements CustomerStudioReferenceRpcService {
    private final CustomerManagementService profiles;
    private final CustomerBuyerProjectRelationService relations;
    private final CustomerAuthorizationProperties authority;
    private final boolean enabled;
    private final String keyId,secret;
    public CustomerStudioReferenceRpcServiceImpl(CustomerManagementService profiles,CustomerBuyerProjectRelationService relations,
            CustomerAuthorizationProperties authority,@Value("${customer.studio.v3.enabled:false}") boolean enabled,
            @Value("${customer.studio.v3.reference-key-id:agent-customer-studio-ref-current}") String keyId,
            @Value("${customer.studio.v3.reference-signing-secret:}") String secret) {
        this.profiles=profiles;this.relations=relations;this.authority=authority;this.enabled=enabled;this.keyId=keyId;this.secret=secret;
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private StudioCustomerViewingRead studioViewing;
    @Override public com.bkanent.common.viewing.StudioViewingHuman.Reply readStudioViewingHuman(
            com.bkanent.common.viewing.StudioViewingHuman.Request request,RagAuthEnvelope caller,AuthzResponse authorization){
        if(studioViewing==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        return studioViewing.read(request,caller,authorization);
    }

    @Override
    public Reply readStudioCustomerRef(Request req,RagAuthEnvelope caller,AuthzResponse auth){
        if(!enabled||!authority.isEnabled()||keyId==null||secret==null||secret.getBytes(StandardCharsets.UTF_8).length<32)
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        try{
            if(req==null||caller==null||auth==null||!keyId.equals(caller.keyId())||!CONSUMER.equals(caller.callerService())
                    ||caller.actorMode()!=RagActorMode.USER||!CONSUMER.equals(auth.context().audience())
                    ||!auth.context().actorId().equals(caller.actorId())||auth.context().runId()!=null||auth.context().sessionId()!=null
                    ||!req.authorizationHash().equals(AuthzCanonicalHash.signedResponseHash(auth)))throw denied();
            byte[] key=secret.getBytes(StandardCharsets.UTF_8);
            Instant now=Instant.now();var ctx=auth.context();
            long deadline=AuthzDeadlines.effectiveDeadline(ctx,auth.snapshot(),auth.freshness());
            if(caller.issuedAtEpochSecond()<ctx.issuedAtEpochSecond()||caller.expiresAtEpochSecond()>deadline)throw denied();
            RagRequestSigner.verify(caller,req.digest(),PROVIDER,RagOperation.READ,req.requestId(),null,
                    new RagSigningKey(keyId,CONSUMER,null,Set.of(RagOperation.READ),key),now);
            var keys=authority.getAuthorityPublicKeys().entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                    item->ServiceIdentityCrypto.decodePublicKey(item.getValue())));
            try(var scope=AuthzRequestScope.verifyAndOpenForwarded(auth,CONSUMER,keys,now)){
                AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.read.all")?"customer.read.all":"customer.read");
                // 完整源权限通过前不比较版本，避免无权账号用版本冲突推知实际对象存在。
                Fact fact=BUYER_PROJECT_RELATION.equals(req.type())?relations.studioProjectReference(req.id()):
                        profiles.studioRoleReference(req.id(),req.type());
                if(fact==null||!req.type().equals(fact.type())||fact.id()!=req.id())
                    throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
                AuthzRequestScope.requireCurrent();
                long at=Instant.now().getEpochSecond();
                if(at>=caller.expiresAtEpochSecond())throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
                if(req.expectedVersion()!=null&&req.expectedVersion()!=fact.version())
                    throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
                return new Reply(fact,RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,CONSUMER,PROVIDER,RagOperation.READ,
                        req.requestId(),responseDigest(req,fact),RagActorMode.USER,caller.actorId(),at,caller.expiresAtEpochSecond(),
                        null,null),key));
            }
        }catch(RagException e){throw e;}
        catch(AuthzException e){throw new RagException(switch(e.code()){
            case EXPIRED -> RagErrorCode.AUTHENTICATION_EXPIRED;
            case PERMISSION_DENIED -> RagErrorCode.FORBIDDEN;
            case INVALID_ARGUMENT -> RagErrorCode.INVALID_ARGUMENT;
            case AUTHORIZATION_UNAVAILABLE,CONTEXT_CONFLICT,REPLAY_DETECTED -> RagErrorCode.DEPENDENCY_UNAVAILABLE;
            default -> RagErrorCode.AUTHENTICATION_FAILED;
        });}
        catch(RuntimeException e){throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);}
    }
    private static RagException denied(){return new RagException(RagErrorCode.AUTHENTICATION_FAILED);}
}
