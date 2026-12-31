package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 隔离同案实业务准入。只保存确切原店边界，不复制委托、档案或房源内容。 */
public final class ListingHrScopeAdmission {
    public static final String SWITCH="handoff.hr-rehearsal.listing-scope-admission-enabled";
    public enum Kind { LISTING,APPLICATION,DRAFT,FORMAL,TEMPORARY,TRANSFER,COLLAB_SELLER,COLLAB_BUYER }
    public static final class Open{
        private final long actor;private final Long shop;private final String authority;
        private Open(long a,Long s,String d){actor=a;shop=s;authority=d;}
        public long actor(){return actor;}
        Long shop(){return shop;}
        String authority(){return authority;}
    }
    private record Hold(long store,UUID ref,long version,String target,String prepare){}
    private final JdbcTemplate jdbc;
    private final long company;
    private final Clock clock;
    private final HrHandoffEffectiveVisibilityRpc central;
    private final Pin market,signer;
    private final PrivateKey key;

    ListingHrScopeAdmission(JdbcTemplate jdbc,long company,Clock t,HrHandoffEffectiveVisibilityRpc central,Pin m,Pin s,PrivateKey key) {
        this.jdbc=jdbc;this.company=company;clock=t;this.central=central;market=m;signer=s;this.key=key;
    }
    public Open original(long actor){
        var a=AuthzRequestScope.requireCurrent();var ctx=a.context();
        if(actor!=AuthzRequestScope.actorId())throw denied();
        if(!Long.valueOf(company).equals(ctx.companyId())||ctx.orgStoreId()==null||ctx.departmentId()!=null
                ||!com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(a)||ctx.businessIdentities().get("BROKER")==null)return new Open(actor,null,null);
        try{
            var b=AuthzRequestScope.requireOriginalIngress().binding();
            if("gateway".equals(b.callerService())&&"listing-master-service".equals(b.audience())&&"POST".equals(b.method()))
                return new Open(actor,ctx.orgStoreId(),digest(AuthzCanonicalHash.signedResponseHash(a)+"\n"+AuthzCanonicalHash.requestBindingHash(b)));
        }catch(AuthzException e){if(e.code()!=AuthzErrorCode.PERMISSION_DENIED)throw e;}
        return new Open(actor,null,null);
    }
    Open studioSigning(StudioSigningAction.Verified g){
        g.live();var ctx=AuthzRequestScope.requireCurrent().context();var day=g.d.issuerProof().dayStore();
        if(!Long.valueOf(company).equals(ctx.companyId())||day==null||ctx.orgStoreId()==null||ctx.orgStoreId()!=day.current().organization()||ctx.departmentId()!=null)throw denied();
        return new Open(AuthzRequestScope.actorId(),ctx.orgStoreId(),g.originDigest());
    }
    Open studioBooking(long actor,StudioBookingProvider.Verified grant){
        grant.live();var ctx=AuthzRequestScope.requireCurrent().context();
        if(actor!=AuthzRequestScope.actorId()||!Long.valueOf(company).equals(ctx.companyId())||ctx.orgStoreId()==null||ctx.departmentId()!=null
                ||!HrRolePolicyEvidence.permitsVerified(grant.d.ingress())||AuthzRequestScope.requireBrokerIdentity()<1)throw denied();
        return new Open(actor,ctx.orgStoreId(),digest("studio-viewing-booking-hr.v1:"+grant.c.digest()+":"+grant.d.issuerProof().signature()));
    }
    Open buyer(long actor,SigningBrokerPair.Receipt proof){
        proof.requireLive(java.time.Instant.now());
        if(actor<=0||proof.companyId()!=company||proof.inviteBuyerStore()==null||proof.inviteBuyerStore()<1
                ||proof.signature()==null||proof.signature().isBlank())throw denied();
        return new Open(actor,proof.inviteBuyerStore(),digest("listing-hr-pair-counterparty-store:v1\n"+proof.signature()));
    }
    public void locks(long... actors){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw denied();
        for(long actor:Arrays.stream(actors).distinct().sorted().toArray()){
            if(actor<=0)throw denied();
            jdbc.update("INSERT INTO listing_hr_scope_actor_lock(actor_id) VALUES(?) ON DUPLICATE KEY UPDATE actor_id=actor_id",actor);
            if(!jdbc.queryForList("SELECT actor_id FROM listing_hr_scope_actor_lock WHERE actor_id=? FOR UPDATE",Long.class,actor).equals(List.of(actor)))
                throw conflict();
        }
    }
    private HrHandoffLocalPartialPreparation partial;
    void bindPartial(HrHandoffLocalPartialPreparation value){if(partial!=null)throw conflict();partial=Objects.requireNonNull(value);}
    void lockHandoff(Target t){
        if(t.source().company()!=company)throw denied();
        if(partial==null){locks(t.source().outgoing());return;}
        locks(t.source().outgoing(),t.source().receiver());
        partial.allowIncomingHandoff(t.source().outgoing(),t.originalStore());partial.allowScope(t.source().receiver(),t.originalStore());
        for(var old:holds(t.source().receiver(),t.originalStore()))release(t.source().receiver(),old);
    }
    void requireOldScope(Target target){
        if(target.source().company()!=company)throw denied();
        long actor=target.source().outgoing();lockHandoff(target);
        for(var h:holds(actor,target.originalStore()))release(actor,h);
    }
    void allowCommissionCreation(long expectedCompany,long buyer,long seller){
        if(expectedCompany!=company)throw denied();
        locks(buyer,seller);
        for(long actor:java.util.stream.LongStream.of(buyer,seller).distinct().sorted().toArray()){
            if(partial!=null)partial.allowScope(actor,null);
            for(var h:holds(actor,null))release(actor,h);
        }
    }
    public void allowCreation(Open open){
        locks(open.actor());
        if(partial!=null)partial.allowScope(open.actor(),open.shop());
        for(var pending:holds(open.actor(),open.shop()))release(open.actor(),pending);
    }
    public void record(Open open,Kind kind,String id){
        if(open.shop()!=null&&(id==null||!id.matches("[A-Za-z0-9-]{1,40}")||open.authority()==null||jdbc.update("""
                INSERT INTO listing_hr_scope_admission(kind,entry_id,actor_id,company_id,original_store,authority_digest)
                VALUES (?,?,?,?,?,?)
                """,kind.name(),id,open.actor(),company,open.shop(),open.authority())!=1))throw conflict();
    }
    void reserve(Target t,String prepare){
        if(t.source().company()!=company)throw denied();
        long a=t.source().outgoing(),shop=t.originalStore();lockHandoff(t);
        if(partial!=null)partial.allowScope(a,shop);
        var held=holds(a,shop);
        if(!held.isEmpty()){
            var old=held.get(0);if(matches(t,prepare,old))return;
            release(a,old);
        }
        if(jdbc.update("""
                   INSERT INTO listing_hr_scope_reservation(actor_id,company_id,original_store,case_ref,version_no,target_digest,prepare_digest)
                   VALUES(?,?,?,?,?,?,?)
                """,a,company,shop,t.source().caseRef().toString(),t.version(),t.binding(),prepare)!=1)throw conflict();
    }
    void requireExact(Target t,String prepare){
        if(t.source().company()!=company)throw denied();
        lockHandoff(t);var holds=holds(t.source().outgoing(),t.originalStore());
        if(holds.size()!=1||!matches(t,prepare,holds.get(0)))throw conflict();
    }
    void requireCompletedEffect(Target t,String effect){
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,t.source().caseRef(),t.version(),t.binding(),effect,
                clock.instant(),signer.id(),key);
        var proof=central.check(q);if(proof==null)throw conflict();proof.verify(q,market,clock.instant());
    }
    private boolean matches(Target t,String p,Hold h){return h.ref().equals(t.source().caseRef())&&h.version()==t.version()
            &&h.target().equals(t.binding())&&h.prepare().equals(p);}
    private List<Hold> holds(long actor,Long shop){
        var query="""
              SELECT original_store,case_ref,version_no,target_digest,prepare_digest FROM listing_hr_scope_reservation
               WHERE actor_id=? AND company_id=?
              """+(shop==null?"":" AND original_store=?")+" ORDER BY original_store LIMIT 17 FOR UPDATE";
        var rows=jdbc.query(query,(r,n)->new Hold(r.getLong(1),UUID.fromString(r.getString(2)),r.getLong(3),r.getString(4),r.getString(5)),
                shop==null?new Object[]{actor,company}:new Object[]{actor,company,shop});
        if(rows.size()>16)throw conflict();return rows;
    }
    private void release(long actor,Hold h){
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,Domain.LISTING,
            h.ref(),h.version(),h.target(),h.prepare(),clock.instant(),signer.id(),key);
        var p=central.check(q);if(p==null)throw conflict();p.verify(q,market,clock.instant());
        if(jdbc.update("""
             DELETE FROM listing_hr_scope_reservation WHERE actor_id=? AND company_id=? AND original_store=?
                AND case_ref=? AND version_no=? AND target_digest=? AND prepare_digest=?
            """,actor,company,h.store(),h.ref().toString(),h.version(),h.target(),h.prepare())!=1)throw conflict();
    }
    static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
