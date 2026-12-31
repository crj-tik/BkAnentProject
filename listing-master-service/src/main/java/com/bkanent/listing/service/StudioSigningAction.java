package com.bkanent.listing.service;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioSigningPreparation.*;
import static com.bkanent.common.listing.StudioSigningPreparation.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.StudioSigningPreparationRpc;
import com.bkanent.listing.config.*;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Instant;
import java.util.*;
/** 预检不占位；草稿仅复用原事务。既不申请正式签约，也不代替独立审核或两侧确认。 */
@DubboService(serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
public class StudioSigningAction implements StudioSigningPreparationRpc{
    final boolean enabled;final ListingAuthorizationProperties authority;final ListingRagProperties peers;final JdbcTemplate jdbc;
    final ListingSigningRegistrationService drafts;final ListingSigningPrecheckService identities;final TransactionTemplate tx;
    public StudioSigningAction(@Value("${listing.studio.v3.enabled:false}") boolean enabled,ListingAuthorizationProperties authority,ListingRagProperties peers,JdbcTemplate jdbc,
        PlatformTransactionManager transactions,ListingSigningRegistrationService drafts,ListingSigningPrecheckService identities){
        this.enabled=enabled;this.authority=authority;this.peers=peers;this.jdbc=jdbc;this.drafts=drafts;this.identities=identities;tx=new TransactionTemplate(transactions);}
    void enabled(){if(!enabled||!authority.isEnabled())throw unavailable();}
    byte[] transport(RagAuthEnvelope env){if(env==null)throw denied();var p=peers.getTrustedCallers().get(env.keyId());
        if(p==null||!AGENT.equals(p.getCallerService())||p.getSecret()==null)throw denied();return p.getSecret().getBytes(StandardCharsets.UTF_8);}
    public Reply execute(Target t,StudioScopedAction.Command c,StudioScopedAction.Delegation d,RagAuthEnvelope env){
        enabled();if(t==null||c==null||d==null)throw denied();t.bind(c);var keys=authority.decodedAuthorityPublicKeys();d.verify(c,keys,Instant.now());
        byte[] key=transport(env);String actor=d.bound().context().actorId();verify(env,key,LISTING,AGENT,RagOperation.SUBMIT,c.requestId(),c.digest(),actor,d.issuerProof().issued(),d.deadline());
        try(var s=AuthzRequestScope.verifyAndOpenForwarded(d.bound(),AGENT,keys,Instant.now())){
            var g=new Verified(t,c,d,keys,env.expiresAtEpochSecond());g.owner(jdbc);
            Fact f;
            if(t.action()==StudioScopedAction.Action.SIGNING_DRAFT){var r=drafts.studio(g);f=new Fact(r.listingId(),r.listingVersion(),t.buyerProfileId(),r.status(),r.draftId());}
            else{
                var proved=identities.studio(g);f=fact(t,null);
                tx.executeWithoutResult(st->{var seller=jdbc.queryForObject("SELECT owner_customer_id FROM listing_info WHERE id=? FOR UPDATE",Long.class,t.listingId());
                    if(!Objects.equals(seller,proved.binding().seller())||Instant.now().getEpochSecond()>=proved.receipt().expiresAtEpochSecond())throw conflict();
                    g.owner(jdbc);if(g.hasReceipt(jdbc))g.checkReceipt(jdbc,null);else g.record(jdbc,null);});
            }
            g.live();return reply(t,f,env,key,c.digest());}}
    public Reply read(Read q,RagAuthEnvelope env,AuthzResponse a){
        enabled();if(q==null||a==null||!q.authHash().equals(AuthzCanonicalHash.signedResponseHash(a)))throw denied();
        var key=transport(env);verify(env,key,LISTING,AGENT,RagOperation.READ,q.requestId(),q.digest(),a.context().actorId(),a.context().issuedAtEpochSecond(),deadline(a));
        try(var s=AuthzRequestScope.verifyAndOpenForwarded(a,AGENT,authority.decodedAuthorityPublicKeys(),Instant.now())){
            requireCustomerRead(a);if(!HrRolePolicyEvidence.permitsVerified(a))throw denied();
            var t=q.target();t.action().permissions().forEach(AuthzRequestScope::requireOperation);owner(jdbc,t);
            String draft=null;if(t.action()==StudioScopedAction.Action.SIGNING_DRAFT){
                var rows=jdbc.queryForList("SELECT draft_id FROM listing_signing_draft WHERE listing_id=? AND listing_version=? AND buyer_profile_id=? AND actor_user_id=? AND broker_id=? AND request_id=?",
                    String.class,t.listingId(),t.listingVersion(),t.buyerProfileId(),AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity(),t.businessKey());
                if(rows.size()!=1)throw denied();draft=rows.get(0);}
            var f=fact(t,draft);receipt(jdbc,t,f);identities.studioRead(q,a,env.expiresAtEpochSecond());owner(jdbc,t);return reply(t,f,env,key,q.digest());}}
    public Fact readOriginalDraft(long listing,UUID draft,String work,String run,long version){
        enabled();var a=AuthzRequestScope.requireCurrent();
        if(!LISTING.equals(a.context().audience())||!HrRolePolicyEvidence.permitsVerified(a))throw denied();AuthzRequestScope.requireOriginalIngress();
        requireCustomerRead(a);StudioScopedAction.Action.SIGNING_DRAFT.permissions().forEach(AuthzRequestScope::requireOperation);
        var rows=jdbc.queryForList("SELECT buyer_profile_id FROM listing_signing_draft WHERE draft_id=? AND listing_id=? AND listing_version=? AND actor_user_id=? AND broker_id=?",Long.class,draft.toString(),listing,version,AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity());
        if(rows.size()!=1)throw denied();var t=new Target(work,run,StudioScopedAction.Action.SIGNING_DRAFT,listing,version,rows.get(0));
        owner(jdbc,t);var f=fact(t,draft.toString());receipt(jdbc,t,f);
        var exact=new Read(UUID.randomUUID().toString(),t,AuthzCanonicalHash.signedResponseHash(a));identities.studioRead(exact,a,deadline(a)-1);owner(jdbc,t);return f;}
    static Reply reply(Target t,Fact f,RagAuthEnvelope env,byte[] key,String challenge){return new Reply(f,sign(env.keyId(),key,AGENT,LISTING,env.operation(),env.requestId(),hash(challenge,f.digest(t)),env.actorId(),env.expiresAtEpochSecond()));}
    static Fact fact(Target t,String draft){return new Fact(t.listingId(),t.listingVersion(),t.buyerProfileId(),draft==null?"IDENTITIES_PRECHECKED":"DRAFT",draft);}
    static final String LEDGER="studio.signing.prepare";
    static void owner(JdbcTemplate db,Target t){
        var rows=db.queryForList("SELECT version FROM listing_info WHERE id=? AND deleted=0 AND status='ON_SALE' AND seller_first_company=? AND owner_user_id=? AND broker_id=?",Long.class,t.listingId(),AuthzRequestScope.requireCurrent().context().companyId(),AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity());
        if(rows.size()!=1)throw denied();if(rows.get(0)!=t.listingVersion())throw conflict();}
    static void receipt(JdbcTemplate db,Target t,Fact f){
        var rows=db.queryForList("SELECT request_hash FROM listing_command_receipt WHERE actor_user_id=? AND operation=? AND request_id=? AND listing_id=? AND status='COMPLETED'",byte[].class,AuthzRequestScope.actorId(),LEDGER,t.businessKey(),t.listingId());
        if(rows.size()!=1||!HexFormat.of().formatHex(rows.get(0)).equals(f.digest(t)))throw denied();}
    static final class Verified{
        final Target t;final StudioScopedAction.Command c;final StudioScopedAction.Delegation d;final Map<String,PublicKey> keys;final long until;
        private Verified(Target t,StudioScopedAction.Command c,StudioScopedAction.Delegation d,Map<String,PublicKey> keys,long until){this.t=t;this.c=c;this.d=d;this.keys=keys;this.until=until;}
        void live(){if(Instant.now().getEpochSecond()>=until||AuthzRequestScope.requireCurrent()!=d.bound())throw denied();d.verify(c,keys,Instant.now());
            if(!HrRolePolicyEvidence.permitsBoundVerified(d.ingress(),d.bound().context(),d.bound().snapshot()))throw denied();requireCustomerRead(d.ingress());
            t.action().permissions().forEach(AuthzRequestScope::requireOperation);}
        void owner(JdbcTemplate db){live();StudioSigningAction.owner(db,t);}
        boolean hasReceipt(JdbcTemplate db){return db.queryForObject("SELECT COUNT(*) FROM listing_command_receipt WHERE actor_user_id=? AND operation=? AND request_id=?",Integer.class,AuthzRequestScope.actorId(),LEDGER,t.businessKey())>0;}
        void checkReceipt(JdbcTemplate db,String draft){receipt(db,t,fact(t,draft));}
        void record(JdbcTemplate db,String draft){db.update("INSERT INTO listing_command_receipt(actor_user_id,operation,request_id,request_hash,listing_id,status) VALUES(?,?,?,?,?,'COMPLETED')",AuthzRequestScope.actorId(),LEDGER,t.businessKey(),HexFormat.of().parseHex(fact(t,draft).digest(t)),t.listingId());}
        ListingSigningPrecheckService.Input input(){return new ListingSigningPrecheckService.Input(t.buyerProfileId(),t.listingVersion(),t.businessKey());}
        String originDigest(){return hash("studio-signing-signed-origin",d.issuerProof().signature());}
        void recordOrigin(JdbcTemplate db,String draft){
            live();var p=d.issuerProof();var store=p.dayStore();if(store==null||!store.day().equals(ListingRegistrationDayStoreReceipt.businessDate(Instant.now()).toString()))throw denied();
            var a=store.attributed();var v=store.current();
            db.update("""
                INSERT INTO listing_signing_draft_day_store_origin(draft_id,listing_id,listing_version,business_date,company_id,actor_user_id,broker_id,
                attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,
                command_id,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,draft,t.listingId(),t.listingVersion(),java.sql.Date.valueOf(store.day()),d.bound().context().companyId(),AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity(),a.membership(),a.organization(),a.business(),a.mappingVersion(),v.membership(),v.organization(),v.business(),v.mappingVersion(),t.businessKey(),c.digest(),p.ingressBodyHash(),originDigest(),p.issued());}
    }
}
