package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只续办原案的首份独立退回。签约登记和原稿仍记录历史提交者。 */
final class ListingHrReturnedSigning {
    private final JdbcTemplate jdbc;
    private final HrHandoffEffectiveVisibilityRpc central;
    private final Pin marketing;
    private final String keyId;
    private final PrivateKey key;
    private final Clock clock;
    ListingHrReturnedSigning(JdbcTemplate j,HrHandoffEffectiveVisibilityRpc c,Pin m,String id,PrivateKey k,Clock t){
        jdbc=j;central=c;marketing=m;keyId=id;key=k;clock=t;
    }
    record Original(long listing,UUID signing,long actor,long broker,String version){ }
    record Row(UUID ref,long version,String target,long company,long store,long original,long originalBroker,
               long recipient,long recipientBroker,String source,String prepared,String effect){ }
    static final class Access {
        private final Row row;
        private final long listing;
        private final UUID signing;
        private final HrHandoffEffectiveVisibilityRpc.Query query;
        private final HrHandoffEffectiveVisibilityRpc.Proof proof;
        private Access(Row row,HrHandoffEffectiveVisibilityRpc.Query q,HrHandoffEffectiveVisibilityRpc.Proof p,long listing,UUID signing){this.row=row;query=q;proof=p;this.listing=listing;this.signing=signing;}
        boolean admits(long l,long actor,long broker){return listing==l&&actor==row.recipient()&&broker==row.recipientBroker();}
        long original(){return row.original();}
        long originalBroker(){return row.originalBroker();}
    }
    Original origin(Target t,long listing,UUID signing){
        return origin(t.source().company(),t.originalStore(),t.source().outgoing(),listing,signing);
    }
    private Original origin(long company,long store,long outgoing,long listing,UUID signing){
        var version=new ListingHrExistingWorkOrigins(jdbc).returnedSigning(company,store,outgoing,listing,signing);
        if(version==null)return null;
        var ids=jdbc.queryForList("""
                SELECT d.broker_id FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                 WHERE d.listing_id=? AND r.signing_id=? AND r.actor_user_id=? AND d.actor_user_id=r.actor_user_id AND d.broker_id>0
                """,Long.class,listing,signing.toString(),outgoing);
        if(ids.size()!=1)throw conflict();
        return new Original(listing,signing,outgoing,ids.get(0),version);
    }
    String persistVerified(Target t,Original o,long recipientBroker,String prior,boolean applying){
        ListingHrEffectMembership.writable();
        if(t==null||o==null||recipientBroker<=0||recipientBroker==o.broker()||
           !jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",Long.class,o.listing()).equals(List.of(o.listing())))throw conflict();
        var row=lookup(o.listing(),o.signing(),true);
        var p=digest("listing-hr-returned-signing-prepare:v1\n"+t.binding()+"\n"+o.version()+"\n"+recipientBroker);
        var e=digest("listing-hr-returned-signing-effect:v1\n"+p);
        if(row!=null&&(!row.equals(new Row(t.source().caseRef(),t.version(),t.binding(),t.source().company(),t.originalStore(),o.actor(),o.broker(),
                t.source().receiver(),recipientBroker,o.version(),p,row.effect()))))throw conflict();
        if(applying&&(row==null||!p.equals(prior)))throw conflict();
        if(applying&&row.effect()!=null){ if(!e.equals(row.effect()))throw conflict();return e; }
        if(!o.equals(origin(t,o.listing(),o.signing())))throw conflict();
        if(!applying){
            if(row==null&&jdbc.update("""
                    INSERT INTO listing_hr_returned_signing_handler(signing_id,listing_id,case_ref,version_no,target_digest,company_id,original_store,
                            original_actor,original_broker,next_actor,next_broker,source_digest,prepared_id)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,o.signing().toString(),o.listing(),t.source().caseRef().toString(),t.version(),t.binding(),t.source().company(),
                    t.originalStore(),o.actor(),o.broker(),t.source().receiver(),recipientBroker,o.version(),p)!=1)throw conflict();
            return p;
        }
        if(jdbc.update("""
                UPDATE listing_hr_returned_signing_handler SET effect_id=? WHERE signing_id=? AND listing_id=? AND prepared_id=? AND effect_id IS NULL
                """,e,o.signing().toString(),o.listing(),p)!=1)throw conflict();
        return e;
    }
    Access forWrite(long listing,UUID signing,long actor,long broker){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var row=lookup(listing,signing,false);
        if(row==null)return null;
        return authenticate(listing,signing,row,actor,broker);
    }
    Access forRead(long listing,UUID signing,long actor,Long broker){
        var row=lookup(listing,signing,false);
        if(row==null||row.effect()==null)return null;
        if(row.original()==actor)throw denied();
        if(row.recipient()!=actor||!AuthzRequestScope.hasOperation(ListingSigningRegistrationService.WRITE))return null;
        if(broker==null)throw denied();
        return authenticate(listing,signing,row,actor,broker);
    }
    boolean recipient(long listing,UUID signing,long actor){var row=lookup(listing,signing,false);return row!=null&&row.recipient()==actor;}
    private Access authenticate(long listing,UUID signing,Row row,long actor,long broker){
        if(actor!=row.recipient()||broker!=row.recipientBroker()
           ||!Long.valueOf(row.company()).equals(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY))
           ||!Long.valueOf(row.store()).equals(AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY)))throw denied();
        if(row.effect()==null)throw conflict();
        AuthzRequestScope.requireOperation(ListingSigningRegistrationService.WRITE);
        var agg=new ListingHrEffectMembership(jdbc).require(row.ref(),row.version(),row.target(),
            new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.RETURNED_SIGNING,listing,signing,row.effect()));
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,row.ref(),row.version(),row.target(),agg,clock.instant(),keyId,key);
        var p=central.check(q);if(p==null)throw conflict();p.verify(q,marketing,clock.instant());
        return new Access(row,q,p,listing,signing);
    }
    void assertCurrent(long listing,UUID signing,Access a,boolean freshSource){
        var found=lookup(listing,signing,true);
        if(a==null){if(found!=null)throw conflict();return;}
        if(a.listing!=listing||!a.signing.equals(signing)||!a.row.equals(found))throw conflict();
        a.proof.verify(a.query,marketing,clock.instant());
        if(freshSource){
            var fact=origin(found.company(),found.store(),found.original(),listing,signing);
            if(fact==null||fact.broker()!=found.originalBroker()||!found.source().equals(fact.version()))throw conflict();
        }
    }
    void assertOwnReplay(Access a,ListingSigningRegistrationService.RevisionReceipt receipt){
        if(a==null||receipt==null)return;
        if(!jdbc.queryForList("""
                SELECT event_id FROM listing_hr_returned_signing_continuation WHERE event_id=? AND signing_id=? AND case_ref=? AND version_no=? AND effect_id=?
                """,String.class,receipt.eventId(),receipt.signingId(),a.row.ref().toString(),a.row.version(),a.row.effect()).equals(List.of(receipt.eventId())))throw conflict();
    }
    void recordActual(Access a,ListingSigningRegistrationService.RevisionReceipt receipt){
        if(a==null)return;
        var r=a.row; var actor=AuthzRequestScope.actorId(); var broker=AuthzRequestScope.requireBrokerIdentity();
        if(!TransactionSynchronizationManager.isActualTransactionActive() ||actor!=r.recipient()||broker!=r.recipientBroker()||receipt.registrationRevision()!=3)throw conflict();
        a.proof.verify(a.query,marketing,clock.instant());
        if(jdbc.update("""
                INSERT INTO listing_hr_returned_signing_continuation(event_id,signing_id,case_ref,version_no,effect_id,actual_actor,actual_broker)
                SELECT e.event_id,e.signing_id,?,?,?,?,? FROM listing_signing_revision e
                 JOIN listing_signing_single_resubmission_day_store_origin o ON o.event_id=e.event_id AND o.signing_id=e.signing_id
                       AND o.revision_after=e.revision_after AND o.actor_user_id=e.actor_user_id AND o.command_id=e.request_id
                 WHERE e.event_id=? AND e.signing_id=? AND e.action='RESUBMIT' AND e.revision_after=3
                   AND e.actor_user_id=? AND o.broker_id=? AND o.company_id=? AND o.current_store_org_id=? AND o.verified_at_epoch>0
                """,r.ref().toString(),r.version(),r.effect(),actor,broker,receipt.eventId(),receipt.signingId(),actor,broker,r.company(),r.store())!=1)throw conflict();
    }
    ListingHrSuccessorHandler.Member inherited(long listing,UUID signing,long company){
        var r=lookup(listing,signing,false);if(r==null)return null;
        if(company!=r.company()||r.effect()==null)throw conflict();
        // 已退回的合同只能在接手人真实补正后进入审批办结。同案受控确认绝不能挪给另一份合同。
        var n=jdbc.queryForObject("""
            SELECT COUNT(*) FROM listing_hr_returned_signing_continuation k JOIN listing_signing_revision v ON
              v.event_id=k.event_id AND v.signing_id=k.signing_id AND v.listing_id=? AND v.action='RESUBMIT' AND v.actor_user_id=k.actual_actor
            JOIN listing_signing_approval a ON a.signing_id=v.signing_id AND a.listing_id=v.listing_id AND a.hold_id=v.hold_id AND v.revision_after<=a.facts_revision
            JOIN listing_transfer_completion completed ON completed.signing_id=a.signing_id AND completed.listing_id=a.listing_id AND completed.approval_id=a.approval_id
              AND completed.hold_id=a.hold_id AND completed.signing_revision=a.revision_after
            WHERE k.signing_id=? AND k.case_ref=? AND k.version_no=? AND k.effect_id=? AND k.actual_actor=? AND k.actual_broker=?
            """,Long.class,listing,signing.toString(),r.ref().toString(),r.version(),r.effect(),r.recipient(),r.recipientBroker());
        if(n==null||n<1)throw conflict();
        var m=new ListingHrSuccessorHandler.Member(ListingHrEffectMembership.Kind.RETURNED_SIGNING,signing.toString(),listing,
          r.ref(),r.version(),r.target(),signing,r.original(),r.originalBroker(),r.store(),r.recipient(),r.recipientBroker(),r.source(),r.prepared(),r.effect());
        new ListingHrSuccessorHandler(jdbc,central,keyId,marketing,key,clock).requireComplete(m);return m;
    }
    private Row lookup(long listing,UUID signing,boolean lock){
        var rows=jdbc.query("""
                SELECT case_ref,version_no,target_digest,company_id,original_store,original_actor,original_broker,next_actor,next_broker,
                       source_digest,prepared_id,effect_id FROM listing_hr_returned_signing_handler WHERE signing_id=? AND listing_id=?
                """+(lock?" FOR UPDATE":""),(s,n)->new Row(UUID.fromString(s.getString(1)),s.getLong(2),s.getString(3),s.getLong(4),
                    s.getLong(5),s.getLong(6),s.getLong(7),s.getLong(8),s.getLong(9),s.getString(10),s.getString(11),s.getString(12)),signing.toString(),listing);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return ListingHrEffectMembership.conflict();}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
}
