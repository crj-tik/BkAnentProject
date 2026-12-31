package com.bkanent.customer.rpc;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.viewing.StudioBookingTarget;
import static com.bkanent.common.viewing.StudioBookingTarget.*;
import com.bkanent.customer.config.*;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.apache.dubbo.config.annotation.DubboService;
/** 房源域只可核对这次预约所选的一条问询或临客，不可代读其他客户。 */
@DubboService(serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
public class StudioBookingCustomerProvider implements StudioBookingCustomerRpc{
    private final boolean enabled;private final CustomerAuthorizationProperties auth;private final CustomerProfileVerifyProperties peers;
    private final ListingViewingAppointmentRpcServiceImpl formal;private final ListingTemporaryAppointmentRpcServiceImpl temporary;
    public StudioBookingCustomerProvider(@Value("${customer.studio.v3.enabled:false}") boolean enabled,CustomerAuthorizationProperties auth,
            CustomerProfileVerifyProperties peers,ListingViewingAppointmentRpcServiceImpl formal,ListingTemporaryAppointmentRpcServiceImpl temporary){
        this.enabled=enabled;this.auth=auth;this.peers=peers;this.formal=formal;this.temporary=temporary;}
    public Result confirm(Command c,RagAuthEnvelope p,Delegation d){
        if(!enabled||!auth.isEnabled()||p==null||c==null||d==null)throw denied();
        var t=StudioBookingTarget.parse(c.targetId(),c.version());t.require(c);
        Map<String,PublicKey> keys=new HashMap<>();auth.getAuthorityPublicKeys().forEach((id,key)->keys.put(id,ServiceIdentityCrypto.decodePublicKey(key)));
        d.verify(c,keys,Instant.now());if(!HrRolePolicyEvidence.permitsBoundVerified(d.ingress(),d.bound().context(),d.bound().snapshot()))throw denied();var peer=peers.getTrustedCallers().get(p.keyId());
        if(peer==null||!LISTING.equals(peer.getCallerService())||peer.getSecret()==null)throw denied();
        byte[] key=peer.getSecret().getBytes(StandardCharsets.UTF_8);
        verify(p,key,CUSTOMER,LISTING,RagOperation.READ,p.requestId(),t.askHash(c,p.requestId()),d.ingress().context().actorId(),d.issuerProof().issued(),d.deadline());
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(d.ingress(),AGENT,keys,Instant.now())){
            c.action().permissions().forEach(AuthzRequestScope::requireOperation);boolean wide=AuthzRequestScope.hasOperation("customer.read.all");
            AuthzRequestScope.requireOperation(wide?"customer.read.all":"customer.read");long broker=AuthzRequestScope.requireBrokerIdentity();
            var who=new CustomerRpcIdentity.VerifiedProfileCaller(AuthzRequestScope.actorId(),wide,broker);
            String original;long buyer;String authHash=c.authHash(),id=p.requestId();
            if(t.formal()){
                buyer=formal.requireFormal(who,t.listingId(),Long.parseLong(t.subject()),true);
                original=RagCanonicalHash.requestHash(new ListingViewingAppointmentRequest(1,id,t.businessKey(c),t.listingId(),t.listingVersion(),Long.parseLong(t.subject()),t.plannedMs(),authHash));
            }else{
                temporary.requireTemporary(who,t.subject());buyer=0;
                original=RagCanonicalHash.requestHash(new ListingTemporaryAppointmentRequest(1,id,t.businessKey(c),t.listingId(),t.listingVersion(),t.subject(),t.plannedMs(),authHash));
            }
            d.verify(c,keys,Instant.now());return new Result(original,buyer,sign(p.keyId(),key,LISTING,CUSTOMER,RagOperation.READ,id,t.replyHash(c,id,original,buyer),p.actorId(),p.expiresAtEpochSecond()));
        }
    }
}
