package com.bkanent.customer.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.service.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import static com.bkanent.common.viewing.StudioViewingHuman.*;

/** 沿现有客户签名读取桥，仅按原本人/原键读取实看、反馈，不代理写入或生成实际发生事实。 */
@Component
@ConditionalOnProperty(name="customer.studio.v3.enabled",havingValue="true")
public class StudioCustomerViewingRead {
    private final CustomerActualViewingService formal;
    private final CustomerTemporaryActualViewingService temporary;
    private final CustomerActualViewingFeedbackService feedback;
    private final CustomerAuthorizationProperties authority;
    private final String keyId,secret;
    public StudioCustomerViewingRead(CustomerActualViewingService formal,CustomerTemporaryActualViewingService temporary,
            CustomerActualViewingFeedbackService feedback,CustomerAuthorizationProperties authority,
            @Value("${customer.studio.v3.reference-key-id:agent-customer-studio-ref-current}") String keyId,
            @Value("${customer.studio.v3.reference-signing-secret:}") String secret){
        this.formal=formal;this.temporary=temporary;this.feedback=feedback;this.authority=authority;this.keyId=keyId;this.secret=secret;
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Reply read(Request req,RagAuthEnvelope caller,AuthzResponse auth){
        if(!authority.isEnabled()||secret==null||secret.getBytes(StandardCharsets.UTF_8).length<32)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        if(req==null||caller==null||auth==null||!keyId.equals(caller.keyId())||!AGENT.equals(caller.callerService())||caller.actorMode()!=RagActorMode.USER
                ||!AGENT.equals(auth.context().audience())||!auth.context().actorId().equals(caller.actorId())||auth.context().runId()!=null
                ||auth.context().sessionId()!=null||!req.authHash().equals(AuthzCanonicalHash.signedResponseHash(auth)))throw denied();
        var now=Instant.now();var key=secret.getBytes(StandardCharsets.UTF_8);
        if(caller.issuedAtEpochSecond()<auth.context().issuedAtEpochSecond()||caller.expiresAtEpochSecond()>AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness()))throw denied();
        RagRequestSigner.verify(caller,req.digest(),CUSTOMER,RagOperation.READ,req.requestId(),null,new RagSigningKey(keyId,AGENT,null,Set.of(RagOperation.READ),key),now);
        var keys=authority.getAuthorityPublicKeys().entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,e->ServiceIdentityCrypto.decodePublicKey(e.getValue())));
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(auth,AGENT,keys,now)){
            AuthzRequestScope.requireOperation(READ);
            if(req.ref().source()==Source.TEMPORARY)AuthzRequestScope.requireOperation(TEMP_READ);
            Fact fact=req.ref().mode()==Mode.FEEDBACK?feedback.studioFeedback(req):req.ref().source()==Source.FORMAL?formal.studioActual(req):temporary.studioActual(req);
            AuthzRequestScope.requireCurrent();long at=Instant.now().getEpochSecond();if(at>=caller.expiresAtEpochSecond())throw denied();
            return new Reply(fact,RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,AGENT,CUSTOMER,RagOperation.READ,req.requestId(),
                responseDigest(req,fact),RagActorMode.USER,caller.actorId(),at,caller.expiresAtEpochSecond(),null,null),key));
        }catch(RagException e){throw e;}
        catch(AuthzException e){throw new RagException(switch(e.code()){
            case PERMISSION_DENIED -> RagErrorCode.FORBIDDEN;case CONTEXT_CONFLICT -> RagErrorCode.SOURCE_VERSION_CONFLICT;
            case EXPIRED -> RagErrorCode.AUTHENTICATION_EXPIRED;case INVALID_ARGUMENT -> RagErrorCode.INVALID_ARGUMENT;
            default -> RagErrorCode.DEPENDENCY_UNAVAILABLE;
        });}catch(RuntimeException e){throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);}
    }
    private static RagException denied(){return new RagException(RagErrorCode.AUTHENTICATION_FAILED);}
}
