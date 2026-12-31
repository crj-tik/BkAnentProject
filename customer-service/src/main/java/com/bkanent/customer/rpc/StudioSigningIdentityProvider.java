package com.bkanent.customer.rpc;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioSigningPreparation.*;
import static com.bkanent.common.listing.StudioSigningPreparation.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.*;
import com.bkanent.customer.service.CustomerIdentityAttestationService;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Value;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
/** 服务端只向已签名的房源域核对当前经办的两份正式档案，不提供批量档案读。 */
@DubboService(serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
public class StudioSigningIdentityProvider implements StudioSigningIdentityRpc{
    private final boolean enabled; private final CustomerAuthorizationProperties authority;private final CustomerProfileVerifyProperties peers;
    private final CustomerRpcIdentity original;private final CustomerIdentityAttestationService identity;private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    public StudioSigningIdentityProvider(@Value("${customer.studio.v3.enabled:false}") boolean enabled,CustomerAuthorizationProperties authority,CustomerProfileVerifyProperties peers,CustomerIdentityAttestationService identity,org.springframework.jdbc.core.JdbcTemplate jdbc){
        this.enabled=enabled;this.authority=authority;this.peers=peers;this.identity=identity;this.jdbc=jdbc;this.original=new CustomerRpcIdentity(peers,authority);}
    private Map<String,PublicKey> keys(){if(!enabled||!authority.isEnabled())throw unavailable();return authority.getAuthorityPublicKeys().entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,e->ServiceIdentityCrypto.decodePublicKey(e.getValue())));}
    public PairReply check(Parties p,StudioScopedAction.Command c,StudioScopedAction.Delegation grant,RagAuthEnvelope caller){
        if(p==null||grant==null||c==null||!c.digest().equals(p.challenge()))throw denied();p.target().bind(c);
        var keys=keys();grant.verify(c,keys,Instant.now());requireCustomerRead(grant.ingress());
        if(!HrRolePolicyEvidence.permitsBoundVerified(grant.ingress(),grant.bound().context(),grant.bound().snapshot()))throw denied();
        return active(p,caller,grant.bound(),AGENT,keys,grant.issuerProof().issued(),grant.deadline());}
    public PairReply read(Parties p,Read q,AuthzResponse auth,RagAuthEnvelope caller){
        if(p==null||q==null||auth==null||!p.target().equals(q.target())||!p.challenge().equals(q.digest())||!q.authHash().equals(AuthzCanonicalHash.signedResponseHash(auth)))throw denied();
        var keys=keys();boolean fromOriginal=LISTING.equals(auth.context().audience());
        // 工作台读原草稿仍走原直接入口验证；它绝不用于办理或替换 Agent 的执行授权。
        if(fromOriginal){
            if(p.target().action()!=StudioScopedAction.Action.SIGNING_DRAFT)throw denied();
            try{original.verifyListingCommandCaller(p.requestId(),p.digest(),q.authHash(),"listing.signing.precheck.own","customer.signing.identity.own",caller,auth);}
            catch(RagException e){throw denied();}
        }
        String audience=fromOriginal?LISTING:AGENT;
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(auth,audience,keys,Instant.now())){
            requireCustomerRead(auth);if(!HrRolePolicyEvidence.permitsVerified(auth))throw denied();
            return active(p,caller,auth,audience,keys,auth.context().issuedAtEpochSecond(),deadline(auth));}}
    private PairReply active(Parties p,RagAuthEnvelope caller,AuthzResponse auth,String audience,Map<String,PublicKey> keys,long since,long until){
        var ctx=auth.context();if(caller==null||!audience.equals(ctx.audience())||ctx.companyId()==null)throw denied();
        var peer=peers.getTrustedCallers().get(caller.keyId());if(peer==null||!LISTING.equals(peer.getCallerService())||peer.getSecret()==null)throw denied();
        var key=peer.getSecret().getBytes(StandardCharsets.UTF_8);verify(caller,key,CUSTOMER,LISTING,RagOperation.READ,p.requestId(),p.digest(),ctx.actorId(),since,until);
        try(var s=AuthzRequestScope.verifyAndOpenForwarded(auth,audience,keys,Instant.now())){
            p.target().action().permissions().forEach(AuthzRequestScope::requireOperation);
            currentSource(p.target().buyerProfileId(),"CUSTOMER",ctx.companyId());currentSource(p.seller(),"OWNER",ctx.companyId());
            var pair=identity.requirePairForVerifiedListing(p.target().buyerProfileId(),p.seller(),AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity(),ctx.companyId());
            var value=new ListingSigningIdentityReceipt(1,p.requestId(),p.digest(),caller.expiresAtEpochSecond(),party(pair.buyer()),party(pair.seller()));
            AuthzRequestScope.requireCurrent();
            return new PairReply(value,sign(caller.keyId(),key,LISTING,CUSTOMER,RagOperation.READ,p.requestId(),p.result(value),ctx.actorId(),caller.expiresAtEpochSecond()));}}
    // 限两份确切业务档案：须有当前角色经办及可核实的同公司来源，不推测历史归属。
    private void currentSource(long id,String role,long company){
        var companies=jdbc.queryForList("SELECT company_id FROM customer_profile_creation_origin WHERE profile_id=? UNION SELECT company_id FROM customer_profile_original_store WHERE profile_id=?",Long.class,id,id);
        if(!companies.equals(List.of(company)))throw denied();
        var n=jdbc.queryForObject("SELECT COUNT(*) FROM customer_profile p JOIN customer_profile_role r ON r.profile_id=p.id AND r.role_code=p.profile_type AND r.owner_user_id=p.owner_user_id AND r.broker_id=p.broker_id WHERE p.id=? AND p.deleted=0 AND r.role_code=? AND r.role_version>=1 AND r.owner_user_id=? AND r.broker_id=?",Integer.class,id,role,AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity());
        if(!Integer.valueOf(1).equals(n))throw denied();
    }
    static ListingSigningIdentityReceipt.Party party(CustomerIdentityAttestationService.SigningParty p){return new ListingSigningIdentityReceipt.Party(p.profileId(),p.attestationId(),p.identityRevision());}
}
