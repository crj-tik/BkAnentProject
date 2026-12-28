package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只续办案中真实未送审原草稿；正式新申请由实际提交者署名，不改原稿。 */
final class ListingHrUnsignedSigning {
    private final JdbcTemplate jdbc;
    private final HrHandoffEffectiveVisibilityRpc central;
    private final Pin marketing;
    private final String keyId;
    private final PrivateKey key;
    private final Clock clock;
    ListingHrUnsignedSigning(JdbcTemplate j,HrHandoffEffectiveVisibilityRpc c,Pin m,String id,PrivateKey k,Clock t){
        jdbc=j;central=c;marketing=m;keyId=id;key=k;clock=t;
    }
    record Original(long listing,UUID draft,long actor,long broker,String version){ }
    record Row(UUID ref,long version,String target,long company,long store,long original,long originalBroker,
               long recipient,long recipientBroker,String source,String prepared,String effect){ }
    static final class Access {
        private final Row row;
        private final long listing;
        private final UUID draft;
        private final HrHandoffEffectiveVisibilityRpc.Query query;
        private final HrHandoffEffectiveVisibilityRpc.Proof proof;
        private Access(Row row,HrHandoffEffectiveVisibilityRpc.Query q,HrHandoffEffectiveVisibilityRpc.Proof p,long listing,UUID draft){this.row=row;query=q;proof=p;this.listing=listing;this.draft=draft;}
        boolean admits(long l,long actor,long broker){return listing==l&&actor==row.recipient()&&broker==row.recipientBroker();}
        long original(){return row.original();}
        long originalBroker(){return row.originalBroker();}
    }
    Original origin(Target t,long listing,UUID draft){
        return origin(t.source().company(),t.originalStore(),t.source().outgoing(),listing,draft);
    }
    private Original origin(long company,long store,long outgoing,long listing,UUID draft){
        var version=new ListingHrExistingWorkOrigins(jdbc).unsigned(company,store,outgoing,listing,draft);
        if(version==null)return null;
        var ids=jdbc.queryForList("""
                SELECT d.broker_id FROM listing_signing_draft d
                 WHERE d.listing_id=? AND d.draft_id=? AND d.actor_user_id=? AND d.broker_id>0
                """,Long.class,listing,draft.toString(),outgoing);
        if(ids.size()!=1)throw conflict();
        return new Original(listing,draft,outgoing,ids.get(0),version);
    }
    String persistVerified(Target t,Original o,long recipientBroker,String prior,boolean applying){
        ListingHrEffectMembership.writable();
        if(t==null||o==null||recipientBroker<=0||recipientBroker==o.broker()||
           !jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",Long.class,o.listing()).equals(List.of(o.listing())))throw conflict();
        var row=lookup(o.listing(),o.draft(),true);
        var p=digest("listing-hr-unsigned-draft-prepare:v1\n"+t.binding()+"\n"+o.version()+"\n"+recipientBroker);
        var e=digest("listing-hr-unsigned-draft-effect:v1\n"+p);
        if(row!=null&&(!row.equals(new Row(t.source().caseRef(),t.version(),t.binding(),t.source().company(),t.originalStore(),o.actor(),o.broker(),
                t.source().receiver(),recipientBroker,o.version(),p,row.effect()))))throw conflict();
        if(applying&&(row==null||!p.equals(prior)))throw conflict();
        if(applying&&row.effect()!=null){ if(!e.equals(row.effect()))throw conflict();return e; }
        if(!o.equals(origin(t,o.listing(),o.draft())))throw conflict();
        if(!applying){
            if(row==null&&jdbc.update("""
                    INSERT INTO listing_hr_unsigned_signing_handler(draft_id,listing_id,case_ref,version_no,target_digest,company_id,original_store,
                            original_actor,original_broker,next_actor,next_broker,source_digest,prepared_id)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,o.draft().toString(),o.listing(),t.source().caseRef().toString(),t.version(),t.binding(),t.source().company(),
                    t.originalStore(),o.actor(),o.broker(),t.source().receiver(),recipientBroker,o.version(),p)!=1)throw conflict();
            return p;
        }
        if(jdbc.update("""
                UPDATE listing_hr_unsigned_signing_handler SET effect_id=? WHERE draft_id=? AND listing_id=? AND prepared_id=? AND effect_id IS NULL
                """,e,o.draft().toString(),o.listing(),p)!=1)throw conflict();
        return e;
    }
    Access forWrite(long listing,UUID draft,long actor,long broker){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var row=lookup(listing,draft,false);
        if(row==null)return null;
        return authenticate(listing,draft,row,actor,broker);
    }
    Access forRead(long listing,UUID draft,long actor,Long broker){
        var row=lookup(listing,draft,false);
        if(row==null||row.effect()==null)return null;
        if(row.original()==actor)throw denied();
        if(row.recipient()!=actor||!AuthzRequestScope.hasOperation(ListingSigningRegistrationService.WRITE))return null;
        if(broker==null)throw denied();
        return authenticate(listing,draft,row,actor,broker);
    }
    boolean recipient(long listing,UUID draft,long actor){var row=lookup(listing,draft,false);return row!=null&&row.recipient()==actor;}
    private Access authenticate(long listing,UUID draft,Row row,long actor,long broker){
        if(actor!=row.recipient()||broker!=row.recipientBroker()
           ||!Long.valueOf(row.company()).equals(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY))
           ||!Long.valueOf(row.store()).equals(AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY)))throw denied();
        if(row.effect()==null)throw conflict();
        AuthzRequestScope.requireCurrent();
        var agg=new ListingHrEffectMembership(jdbc).require(row.ref(),row.version(),row.target(),
            new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.UNSIGNED_SIGNING,listing,draft,row.effect()));
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,row.ref(),row.version(),row.target(),agg,clock.instant(),keyId,key);
        var p=central.check(q);if(p==null)throw conflict();p.verify(q,marketing,clock.instant());
        return new Access(row,q,p,listing,draft);
    }
    void assertCurrent(long listing,UUID draft,Access a,boolean freshSource){
        var found=lookup(listing,draft,true);
        if(a==null){if(found!=null)throw conflict();return;}
        if(a.listing!=listing||!a.draft.equals(draft)||!a.row.equals(found))throw conflict();
        a.proof.verify(a.query,marketing,clock.instant());
        if(freshSource){
            var fact=origin(found.company(),found.store(),found.original(),listing,draft);
            if(fact==null||fact.broker()!=found.originalBroker()||!found.source().equals(fact.version()))throw conflict();
        }
    }
    private Row lookup(long listing,UUID draft,boolean lock){
        var rows=jdbc.query("""
                SELECT case_ref,version_no,target_digest,company_id,original_store,original_actor,original_broker,next_actor,next_broker,
                       source_digest,prepared_id,effect_id FROM listing_hr_unsigned_signing_handler WHERE draft_id=? AND listing_id=?
                """+(lock?" FOR UPDATE":""),(s,n)->new Row(UUID.fromString(s.getString(1)),s.getLong(2),s.getString(3),s.getLong(4),
                    s.getLong(5),s.getLong(6),s.getLong(7),s.getLong(8),s.getLong(9),s.getString(10),s.getString(11),s.getString(12)),draft.toString(),listing);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    // 用真实 2330 原件及同事务主位验证这次实际首提，并另存继承关系，不改原作者。
    void append(Access a,ListingSigningRegistrationService.Signing row,String request,long listing,Long company){
        if(a==null)return;
        var r=a.row;long actor=AuthzRequestScope.actorId(),broker=AuthzRequestScope.requireBrokerIdentity();
        if(company==null||company!=r.company()||!a.admits(listing,actor,broker)||!a.draft.toString().equals(row.draft())
                ||!TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        a.proof.verify(a.query,marketing,clock.instant());
        if(jdbc.update("""
                INSERT INTO listing_hr_unsigned_signing_submission(signing_id,draft_id,listing_id,initial_hold_id,case_ref,version_no,effect_id,
                          original_actor,original_broker,actual_actor,actual_broker,company_id,original_store,receipt_digest)
                SELECT s.signing_id,s.draft_id,?,s.initial_hold_id,?,?,?,?,?,?,?,?,?,o.receipt_digest
                  FROM listing_signing_registration s JOIN listing_signing_single_submission_day_store_origin o
                    ON o.signing_id=s.signing_id AND o.draft_id=s.draft_id AND o.hold_id=s.initial_hold_id AND o.actor_user_id=s.actor_user_id
                    AND o.company_id=s.registered_company_id AND o.command_id=s.request_id
                 WHERE s.signing_id=? AND s.draft_id=? AND s.actor_user_id=? AND s.request_id=? AND o.broker_id=?
                   AND o.listing_id=? AND o.current_store_org_id=? AND o.verified_at_epoch>0
                """,listing,r.ref().toString(),r.version(),r.effect(),r.original(),r.originalBroker(),actor,broker,
                r.company(),r.store(),row.id(),row.draft(),actor,request,broker,listing,r.store())!=1)throw conflict();
    }
    void requireReplay(Access a,ListingSigningRegistrationService.Signing row){
        if(a==null||row==null)return;
        if(!jdbc.queryForList("""
                SELECT signing_id FROM listing_hr_unsigned_signing_submission WHERE signing_id=? AND draft_id=? AND case_ref=? AND version_no=?
                  AND effect_id=? AND actual_actor=? AND actual_broker=?
                """,String.class,row.id(),row.draft(),a.row.ref().toString(),a.row.version(),a.row.effect(),a.row.recipient(),a.row.recipientBroker())
                .equals(List.of(row.id())))throw conflict();
    }
    static final String MATCH_LINEAGE="""
        b.signing_id=r.signing_id AND b.draft_id=r.draft_id AND b.listing_id=d.listing_id
        AND b.initial_hold_id=r.initial_hold_id AND b.company_id=r.registered_company_id
        AND b.original_actor=d.actor_user_id AND b.original_broker=d.broker_id AND b.actual_actor=r.actor_user_id
        AND EXISTS (SELECT 1 FROM listing_hr_unsigned_signing_handler hx
          JOIN listing_signing_single_submission_day_store_origin fx ON fx.signing_id=b.signing_id AND fx.draft_id=hx.draft_id
            AND fx.hold_id=b.initial_hold_id AND fx.listing_id=b.listing_id AND fx.actor_user_id=b.actual_actor
            AND fx.broker_id=b.actual_broker AND fx.company_id=b.company_id AND fx.current_store_org_id=b.original_store
            AND fx.receipt_digest=b.receipt_digest AND fx.command_id=r.request_id AND fx.verified_at_epoch>0
          WHERE hx.draft_id=b.draft_id AND hx.listing_id=b.listing_id AND hx.effect_id=b.effect_id AND hx.case_ref=b.case_ref
            AND hx.version_no=b.version_no AND hx.original_actor=b.original_actor AND hx.original_broker=b.original_broker
            AND hx.next_actor=b.actual_actor AND hx.next_broker=b.actual_broker AND hx.company_id=b.company_id AND hx.original_store=b.original_store)
        """;
    void assertContinuation(long listing,Access a){if(a!=null)assertCurrent(listing,a.draft,a,false);}
    // 这些 SQL 片段只在真实首提桥已绑定时启用；普通环境无隔离表依赖。
    static String holdScope(String sql){
        return sql.replace("l.owner_user_id=r.actor_user_id","l.owner_user_id=d.actor_user_id")
                .replace("AND d.actor_user_id=r.actor_user_id","AND (d.actor_user_id=r.actor_user_id OR EXISTS(SELECT 1 FROM listing_hr_unsigned_signing_submission b WHERE "+MATCH_LINEAGE+"))")
                .replace("r.actor_user_id<>?","? NOT IN (r.actor_user_id,d.actor_user_id)");
    }
    static String transferMaterialScope(String sql) {
        return holdScope(sql).replace("s.broker_id=d.broker_id","(s.broker_id=d.broker_id OR EXISTS(SELECT 1 FROM listing_hr_unsigned_signing_submission b WHERE "
            +MATCH_LINEAGE+" AND b.actual_broker=s.broker_id))");
    }
    record Binding(UUID draft,long original,long originalBroker,long receiver,long receiverBroker,long company,long store){}
    Binding registered(long listing,String signing){
        var rows=jdbc.query("""
                SELECT b.draft_id,b.original_actor,b.original_broker,b.actual_actor,b.actual_broker,b.company_id,b.original_store
                FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                  JOIN listing_hr_unsigned_signing_submission b ON
                """+MATCH_LINEAGE+" WHERE b.listing_id=? AND b.signing_id=?",
                (r,n)->new Binding(UUID.fromString(r.getString(1)),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),r.getLong(6),r.getLong(7)),
                listing,signing);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    ListingHrSuccessorHandler.Member inherited(long listing,String signing,long actor,long broker,long company){
        var b=registered(listing,signing);
        if(b==null||b.receiver()!=actor||b.receiverBroker()!=broker||b.company()!=company)throw conflict();
        var r=lookup(listing,b.draft(),false);if(r==null||r.effect()==null||r.original()!=b.original()||r.originalBroker()!=b.originalBroker())throw conflict();
        var m=new ListingHrSuccessorHandler.Member(ListingHrEffectMembership.Kind.UNSIGNED_SIGNING,b.draft().toString(),listing,
          r.ref(),r.version(),r.target(),b.draft(),r.original(),r.originalBroker(),r.store(),r.recipient(),r.recipientBroker(),r.source(),r.prepared(),r.effect());
        new ListingHrSuccessorHandler(jdbc,central,keyId,marketing,key,clock).requireComplete(m);return m;
    }
    Access active(long listing,UUID signing,long actor,long broker){
        var b=registered(listing,signing.toString());if(b==null)return null;
        var row=lookup(listing,b.draft(),false);
        if(row==null||b.receiver()!=actor||b.receiverBroker()!=broker)throw denied();
        return authenticate(listing,b.draft(),row,actor,broker);
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return ListingHrEffectMembership.conflict();}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
}
