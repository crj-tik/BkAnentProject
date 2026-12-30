package com.bkanent.listing.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.service.ListingAppointmentLifecycleService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import static com.bkanent.common.viewing.StudioViewingAppointment.*;

/** 同原预约服务权限、同主体；只读独立协议，绝不开放 Agent 取消或登记实看。 */
@Component
@ConditionalOnProperty(name="listing.studio.v3.enabled",havingValue="true")
public final class StudioViewingAppointmentRead {
    private final ListingAppointmentLifecycleService appointments;
    private final ListingRagProperties transport;
    private final ListingAuthorizationProperties authority;
    public StudioViewingAppointmentRead(ListingAppointmentLifecycleService appointments,ListingRagProperties transport,ListingAuthorizationProperties authority){
        this.appointments=appointments;this.transport=transport;this.authority=authority;
    }
    public Reply read(Request req,RagAuthEnvelope caller,AuthzResponse auth){
        if(!authority.isEnabled()||req==null||auth==null||caller==null||!AGENT.equals(caller.callerService())
                ||caller.actorMode()!=RagActorMode.USER||!AGENT.equals(auth.context().audience())||!auth.context().actorId().equals(caller.actorId())
                ||!req.authHash().equals(AuthzCanonicalHash.signedResponseHash(auth)))throw denied();
        var peer=transport.getTrustedCallers().get(caller.keyId());
        if(peer==null||!AGENT.equals(peer.getCallerService())||peer.getSecret()==null
                ||caller.expiresAtEpochSecond()>AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness()))throw denied();
        var key=peer.getSecret().getBytes(StandardCharsets.UTF_8);
        RagRequestSigner.verify(caller,req.digest(),LISTING,RagOperation.READ,req.requestId(),null,
                new RagSigningKey(caller.keyId(),AGENT,null,Set.of(RagOperation.READ),key),Instant.now());
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(auth,AGENT,authority.decodedAuthorityPublicKeys(),Instant.now())){
            AuthzRequestScope.requireOperation(READ);
            Fact fact=appointments.studioRead(req);
            if(fact==null||!fact.ref().equals(req.ref()))throw denied();
            AuthzRequestScope.requireCurrent();long now=Instant.now().getEpochSecond();
            if(now>=caller.expiresAtEpochSecond())throw denied();
            return new Reply(fact,RagRequestSigner.sign(new RagAuthEnvelope(1,caller.keyId(),AGENT,LISTING,RagOperation.READ,
                req.requestId(),responseDigest(req,fact),RagActorMode.USER,caller.actorId(),now,caller.expiresAtEpochSecond(),null,null),key));
        }catch(AuthzException rejected){throw rejected;}
    }
    private static RagException denied(){return new RagException(RagErrorCode.AUTHENTICATION_FAILED);}
}
