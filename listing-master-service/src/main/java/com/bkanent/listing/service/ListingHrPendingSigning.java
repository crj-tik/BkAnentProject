package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.bkanent.listing.service.ListingHrEffectMembership.*;

/** 确切首提待审跟进；不授审核、直接材料或主位操作。 */
final class ListingHrPendingSigning {
    static final String SWITCH="handoff.hr-rehearsal.listing-linked-pending-signing-enabled";
    private final boolean nativeDay;
    private final ListingHrRegisteredDualPending dual;
    private final JdbcTemplate jdbc;
    private final HrHandoffEffectiveVisibilityRpc central;
    private final Pin marketing;
    private final String keyId;
    private final PrivateKey key;
    private final Clock clock;
    private final ListingHrSuccessorHandler successors;
    ListingHrPendingSigning(JdbcTemplate j,HrHandoffEffectiveVisibilityRpc c,Pin m,String id,PrivateKey k,Clock t){
        this(j,c,m,id,k,t,false);
    }
    ListingHrPendingSigning(JdbcTemplate j,HrHandoffEffectiveVisibilityRpc c,Pin m,String id,PrivateKey k,Clock t,boolean nativeDay){
        this(j,c,m,id,k,t,nativeDay,false);
    }
    ListingHrPendingSigning(JdbcTemplate j,HrHandoffEffectiveVisibilityRpc c,Pin m,String id,PrivateKey k,Clock t,boolean nativeDay,boolean dualEnabled){
        jdbc=j;central=c;marketing=m;keyId=id;key=k;clock=t;this.nativeDay=nativeDay;
        this.successors=new ListingHrSuccessorHandler(j,c,id,m,k,t);
        if(dualEnabled&&!nativeDay)throw conflict();
        this.dual=dualEnabled?new ListingHrRegisteredDualPending(j):null;
    }
    record Origin(long listing,UUID signing,long actor,long broker,long listingVersion,String version,ListingHrRegisteredDualPending.Dual dual){
        Origin(long listing,UUID signing,long actor,long broker,long listingVersion,String version){
            this(listing,signing,actor,broker,listingVersion,version,null);
        }
    }
    Origin origin(Target t,long listing,UUID signing){
        var chain=chain(listing,signing,false);
        if(chain!=null){
            var h=chain.head();
            var raw=origin(t.source().company(),t.originalStore(),h.original(),listing,signing);
            if(raw==null||raw.broker()!=h.originalBroker()||raw.dual()!=null&&raw.dual().buyer()==t.source().receiver())throw conflict();
            return new Origin(listing,signing,raw.actor(),raw.broker(),raw.listingVersion(),
                    digest(raw.version()+"\n"+successors.predecessor(t,chain)),raw.dual());
        }
        var candidate=origin(t.source().company(),t.originalStore(),t.source().outgoing(),listing,signing);
        if(candidate!=null&&candidate.dual()!=null&&candidate.dual().buyer()==t.source().receiver())throw conflict();
        return candidate;
    }
    private Origin origin(long company,long store,long actor,long listing,UUID signing){
        var rows=jdbc.query("""
            SELECT d.draft_id,d.listing_version,d.buyer_profile_id,d.seller_profile_id,d.actor_user_id,d.broker_id,d.created_ms,
              r.status,r.signed_at_ms,r.declared_price_yuan,r.declared_evidence,r.request_id,r.request_hash,r.buyer_attestation_id,
              r.buyer_identity_revision,r.seller_attestation_id,r.seller_identity_revision,h.hold_id,p.receipt_digest,
              o.draft_digest,o.declaration_digest,o.party_proof_digest,o.operation_digest,o.receipt_digest,r.registered_ms
            FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
            JOIN listing_info l ON l.id=d.listing_id AND l.deleted=0 AND l.status='ON_SALE' AND l.version=d.listing_version
              AND l.owner_user_id=d.actor_user_id AND l.owner_customer_id=d.seller_profile_id AND l.broker_id=d.broker_id
            JOIN listing_signing_primary_hold h ON h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id AND h.listing_id=l.id AND h.held_ms=r.registered_ms
            JOIN listing_signing_single_submission_day_store_origin o ON o.signing_id=r.signing_id AND o.draft_id=d.draft_id
              AND o.hold_id=h.hold_id AND o.listing_id=l.id AND o.listing_version=l.version AND o.actor_user_id=d.actor_user_id
              AND o.broker_id=d.broker_id AND o.company_id=r.registered_company_id AND o.command_id=r.request_id AND o.verified_at_epoch>0
            JOIN %s p ON p.listing_id=l.id AND p.listing_version=0 AND p.actor_user_id=d.actor_user_id
              AND p.broker_id=d.broker_id AND p.company_id=o.company_id AND p.%s=o.current_store_org_id
              AND p.%s=o.current_store_business_id AND p.verified_at_epoch>0
            WHERE r.signing_id=? AND l.id=? AND r.actor_user_id=? AND r.registered_company_id=? AND p.%s=?
              AND r.registration_revision=1 AND NOT EXISTS(SELECT 1 FROM listing_signing_collaboration_registration c WHERE c.signing_id=r.signing_id)
              AND NOT EXISTS(SELECT 1 FROM listing_signing_revision x WHERE x.signing_id=r.signing_id)
              AND NOT EXISTS(SELECT 1 FROM listing_signing_cancellation x WHERE x.signing_id=r.signing_id)
              AND NOT EXISTS(SELECT 1 FROM listing_signing_approval x WHERE x.signing_id=r.signing_id)
              AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission x WHERE x.signing_id=r.signing_id)
            LIMIT 2
            """.formatted(nativeDay?"listing_registration_day_store_origin":"listing_registration_store_origin",
                nativeDay?"current_store_org_id":"store_org_id",nativeDay?"current_store_business_id":"store_business_id",
                nativeDay?"current_store_org_id":"store_org_id"),(r,n)->{
                if(!ListingSigningRevisionJournal.PENDING.equals(r.getString(8)))return Optional.<Origin>empty();
                var draft=digest("single-signing-draft:v1\n"+r.getString(1)+":"+listing+":"+r.getLong(2)+":"+r.getLong(3)+":"+r.getLong(4)+":"+r.getLong(5)+":"+r.getLong(7));
                var party=digest("single-signing-party-proof:v1\n"+r.getString(14)+":"+r.getLong(15)+":"+r.getLong(3)+"\n"+r.getString(16)+":"+r.getLong(17)+":"+r.getLong(4));
                byte[] raw=r.getBytes(13); String actual;
                try{actual=HexFormat.of().formatHex(ListingSigningRegistrationService.declarationFor(new ListingSigningRegistrationService.Submission(
                    r.getString(12),true,Instant.ofEpochMilli(r.getLong(9)),r.getBigDecimal(10),r.getString(11)),"listing-signing:v1",r.getString(1)).hash());}
                catch(IllegalArgumentException|AuthzException bad){return Optional.<Origin>empty();}
                if(raw==null||raw.length!=32||!actual.equals(HexFormat.of().formatHex(raw))||!actual.equals(r.getString(21))
                        ||!draft.equals(r.getString(20))||!party.equals(r.getString(22))||!hash(r.getString(19))||!hash(r.getString(23))||!hash(r.getString(24))
                        ||r.getLong(6)<=0||r.getObject(15,Long.class)==null||r.getLong(15)<0
                        ||r.getObject(17,Long.class)==null||r.getLong(17)<0||r.getLong(25)<=0)return Optional.<Origin>empty();
                var v=digest("listing-hr-pending-origin:v1\n"+signing+"\n"+r.getString(18)+"\n"+r.getLong(25)+"\n"+r.getString(19)
                        +"\n"+draft+"\n"+actual+"\n"+party+"\n"+r.getString(23)+"\n"+r.getString(24));
                return Optional.of(new Origin(listing,signing,r.getLong(5),r.getLong(6),r.getLong(2),v));
            },signing.toString(),listing,actor,company,store);
        var found=rows.size()==1?rows.get(0).orElse(null):null;
        if(found==null)return dual==null?null:dual.read(company,store,actor,listing,signing);
        if(!nativeDay)return found;
        var f=forward(company,store,actor,found);
        return f==null?null:new Origin(listing,signing,found.actor(),found.broker(),found.listingVersion(),
                digest(found.version()+"\n"+String.join("\n",f)));
    }
    record Admitted(Origin origin,String draft,String closedApplication){ }
    List<Admitted> bounded(Target t,ListingHrRegisteredProperty properties){return bounded(t,properties,null,Set.of());}
    List<Admitted> boundedPage(Target t,ListingHrRegisteredProperty properties,List<String> selected){
        if(selected==null||selected.isEmpty()||selected.size()>HrHandoffJdbcPages.PAGE_SIZE
                ||!selected.equals(selected.stream().distinct().sorted().toList()))throw conflict();
        return bounded(t,properties,selected,Set.of());
    }
    List<Admitted> boundedExceptConsumed(Target t,ListingHrRegisteredProperty properties,Set<String> consumed){
        return bounded(t,properties,null,consumed);
    }
    private List<Admitted> bounded(Target t,ListingHrRegisteredProperty properties,List<String> selected,Set<String> consumed){
        var args=new ArrayList<Object>(List.of(t.source().outgoing(),t.source().outgoing(),t.source().outgoing()));
        var filter=selected==null?"":" AND r.signing_id IN ("+String.join(",",Collections.nCopies(selected.size(),"?"))+")";
        if(selected!=null)args.addAll(selected);
        // 已登记双经纪须比对正式原件；仅有草稿或两份确认均不能当成待审。
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT r.signing_id,COALESCE(d.listing_id,0) FROM listing_signing_registration r
                 LEFT JOIN listing_signing_draft d ON d.draft_id=r.draft_id
               WHERE (r.actor_user_id=? OR EXISTS(SELECT 1 FROM listing_hr_signing_followup h
                    WHERE h.signing_id=r.signing_id AND h.next_actor=?)
                  OR EXISTS(SELECT 1 FROM listing_hr_successor_handler h WHERE h.member_kind='PENDING_SIGNING'
                    AND h.stable_id=r.signing_id AND h.next_actor=?))
                 AND r.status='PENDING_REVIEW'
            """+filter+" ORDER BY r.signing_id /* HR_PAGE */",(r,n)->new String[]{r.getString(1),r.getString(2)},args.toArray());
        if(properties==null&&!rows.isEmpty())throw conflict();
        var exact=new ArrayList<Admitted>();
        for(var k:rows){
            long house=Long.parseLong(k[1]);
            var chain=chain(house,UUID.fromString(k[0]),false);
            if(chain!=null&&chain.head().current()!=t.source().outgoing()){
                successors.requireComplete(chain.head());continue;
            }
            var observed=origin(t,house,UUID.fromString(k[0]));
            if(observed==null)throw conflict();
            if(observed.dual()!=null){
                exact.add(new Admitted(observed,observed.dual().draft(),properties.closedOriginalApplication(t,house,observed.actor())));
            }else{
                var origin=forward(t.source().company(),t.originalStore(),observed.actor(),observed);
                if(origin==null)throw conflict();
                exact.add(new Admitted(observed,origin.get(0),properties.closedOriginalApplication(t,house,observed.actor())));
            }
        }
        if(selected!=null){
            if(!exact.stream().map(x->x.origin().signing().toString()).sorted().toList().equals(selected))throw conflict();
            return exact.stream().sorted(Comparator.comparingLong(x->x.origin().listing())).toList();
        }
        // 非当前实际待审的历史成员不得被静默假定为可交接。
        var previous=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT DISTINCT listing_id,signing_id FROM listing_hr_signing_followup WHERE next_actor=?
            UNION SELECT DISTINCT listing_id,stable_id FROM listing_hr_successor_handler
             WHERE member_kind='PENDING_SIGNING' AND next_actor=? ORDER BY listing_id,signing_id /* HR_PAGE */
            """,(r,n)->new String[]{r.getString(1),r.getString(2)},t.source().outgoing(),t.source().outgoing());
        for(var h:previous){
            var c=chain(Long.parseLong(h[0]),UUID.fromString(h[1]),false);
            if(c==null)throw conflict();
            if(!consumed.contains(h[1])&&c.head().current()==t.source().outgoing()&&exact.stream().noneMatch(x->x.origin().signing().toString().equals(h[1])))throw conflict();
            successors.requireComplete(c.head());
        }
        return exact.stream().sorted(Comparator.comparingLong(x->x.origin().listing())).toList();
    }
    private List<String> forward(long company,long store,long actor,Origin candidate){
        var rows=jdbc.query("""
            SELECT d.draft_id,g.receipt_digest,p.receipt_digest,ds.authority_digest,ls.authority_digest
             FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
             JOIN listing_registration_day_store_origin p ON p.listing_id=d.listing_id AND p.company_id=r.registered_company_id
               AND p.actor_user_id=d.actor_user_id AND p.broker_id=d.broker_id AND p.listing_version=0 AND p.verified_at_epoch>0
             JOIN listing_signing_draft_day_store_origin g ON g.draft_id=d.draft_id AND g.listing_id=d.listing_id
               AND g.listing_version=d.listing_version AND g.actor_user_id=d.actor_user_id AND g.broker_id=d.broker_id
               AND g.company_id=p.company_id AND g.current_store_org_id=p.current_store_org_id
               AND g.current_store_business_id=p.current_store_business_id AND g.command_id=d.request_id AND g.verified_at_epoch>0
             JOIN listing_hr_scope_admission ds ON ds.kind='DRAFT' AND CAST(ds.entry_id AS BINARY)=CAST(d.draft_id AS BINARY)
               AND ds.actor_id=d.actor_user_id AND ds.company_id=p.company_id AND ds.original_store=p.current_store_org_id
             JOIN listing_hr_scope_admission ls ON ls.kind='LISTING' AND CAST(ls.entry_id AS BINARY)=CAST(CAST(p.listing_id AS CHAR) AS BINARY)
               AND ls.actor_id=p.actor_user_id AND ls.company_id=p.company_id AND ls.original_store=p.current_store_org_id
            WHERE r.signing_id=? AND r.actor_user_id=? AND d.listing_id=? AND p.company_id=? AND p.current_store_org_id=?
               AND p.current_membership_id>0 AND p.current_mapping_version>0 LIMIT 2
            """,(r,n)->{
                var out=new ArrayList<String>();out.add(r.getString(1));
                for(int i=2;i<=5;i++){var v=r.getString(i);if(!hash(v))throw conflict();out.add(v);}
                return List.copyOf(out);
            },candidate.signing().toString(),actor,candidate.listing(),company,store);
        return rows.size()==1?rows.get(0):null;
    }
    String preparedId(Target target,Origin o){
        var chain=chain(o.listing(),o.signing(),true);
        if(chain!=null){
            successors.predecessor(target,chain);
            var pending=chain.pending();
            if(pending==null||!pending.member().source().equals(o.version()))throw conflict();
            return pending.member().prepared();
        }
        var p=find(o.listing(),o.signing(),true);
        if(p==null||!p.exact().equals(target.source().caseRef())||p.version()!=target.version()||!p.target().equals(target.binding())
             ||!p.source().equals(o.version()))throw conflict();
        return p.prepared();
    }
    // 上层同案活授权、真实整域准备及执行阶段均需先核；本方法不签票。
    String persistVerified(Target t,Origin old,long broker,String prepared,boolean applying){
        return persistVerified(t,old,broker,prepared,applying,null,null);
    }
    String persistVerified(Target t,Origin old,long broker,String prepared,boolean applying,String aggregate,UserSeal activation){
        writable();
        if(t==null||old==null||broker<=0||broker==old.broker()
                ||(old.dual()!=null&&(broker==old.dual().buyerBroker()||t.source().receiver()==old.dual().buyer()))||
                !jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",Long.class,old.listing()).equals(List.of(old.listing())))throw conflict();
        var chain=chain(old.listing(),old.signing(),true);
        if(chain!=null&&!chain.head().caseRef().equals(t.source().caseRef())){
            if(!old.equals(origin(t,old.listing(),old.signing()))||applying!=(aggregate!=null))throw conflict();
            if(applying&&(chain.pending()==null||!prepared.equals(chain.pending().member().prepared())))throw conflict();
            return successors.persist(t,chain,old.signing(),old.version(),broker,aggregate,activation);
        }
        var h=find(old.listing(),old.signing(),true);
        var p=digest("listing-hr-pending-prep:v1\n"+t.binding()+"\n"+old.version()+"\n"+broker);
        var e=digest("listing-hr-pending-effect:v1\n"+p);
        if(h!=null&&(!h.exact().equals(t.source().caseRef())||h.version()!=t.version()||!h.target().equals(t.binding())||!h.source().equals(old.version())
                ||h.receiver()!=t.source().receiver()||h.broker()!=broker||!h.prepared().equals(p)))throw conflict();
        if(applying&&(h==null||!p.equals(prepared)))throw conflict();
        if(applying&&h.effect()!=null){if(!e.equals(h.effect()))throw conflict();return e;}
        if(!old.equals(origin(t,old.listing(),old.signing())))throw conflict();
        if(!applying){
            if(h==null&&jdbc.update("""
               INSERT INTO listing_hr_signing_followup(signing_id,listing_id,case_ref,version_no,target_digest,source_digest,company_id,
               original_store,original_actor,next_actor,next_broker,prepared_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
               """,old.signing().toString(),old.listing(),t.source().caseRef().toString(),t.version(),t.binding(),old.version(),
               t.source().company(),t.originalStore(),old.actor(),t.source().receiver(),broker,p)!=1)throw conflict();
            return p;
        }
        if(jdbc.update("UPDATE listing_hr_signing_followup SET effect_id=? WHERE signing_id=? AND case_ref=? AND version_no=? AND prepared_id=? AND effect_id IS NULL",
                e,old.signing().toString(),t.source().caseRef().toString(),t.version(),p)!=1)throw conflict();
        return e;
    }
    private record Handler(UUID exact,long version,String target,String source,long company,long store,long outgoing,long receiver,long broker,String prepared,String effect){ }
    private ListingHrSuccessorHandler.Chain chain(long listing,UUID signing,boolean lock){
        if(!nativeDay)return null;
        var base=find(listing,signing,lock);if(base==null||base.effect()==null)return null;
        var broker=jdbc.queryForList("""
            SELECT d.broker_id FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
             WHERE d.listing_id=? AND r.signing_id=? AND r.actor_user_id=? AND r.registered_company_id=?
            """,Long.class,listing,signing.toString(),base.outgoing(),base.company());
        if(broker.size()!=1||broker.get(0)<1)throw conflict();
        var root=new ListingHrSuccessorHandler.Member(Kind.PENDING_SIGNING,signing.toString(),listing,base.exact(),base.version(),base.target(),
            signing,base.outgoing(),broker.get(0),base.store(),base.receiver(),base.broker(),base.source(),base.prepared(),base.effect());
        return successors.chain(root,lock);
    }
    ListingHrSuccessorHandler.Member inherited(long listing,UUID signing,long company){
        var original=find(listing,signing,false);if(original==null)return null;
        if(original.company()!=company||original.effect()==null)throw conflict();
        var c=chain(listing,signing,false);
        if(c==null||c.pending()!=null)throw conflict();
        successors.requireComplete(c.head());return c.head();
    }
    private Handler find(long listing,UUID signing,boolean lock){
        var rows=jdbc.query("""
            SELECT case_ref,version_no,target_digest,source_digest,company_id,original_store,original_actor,next_actor,next_broker,prepared_id,effect_id
            FROM listing_hr_signing_followup WHERE listing_id=? AND signing_id=?
            """+(lock?" FOR UPDATE":""),(r,n)->new Handler(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getLong(5),
                r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getString(10),r.getString(11)),listing,signing.toString());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private HrHandoffLocalPartialPreparation partial;
    void bindPartial(HrHandoffLocalPartialPreparation value){if(partial!=null)throw conflict();partial=Objects.requireNonNull(value);}
    void requireMutationOpen(long listing,UUID signing){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw conflict();
        if(partial!=null)partial.allowResource(new HrHandoffLocalPartialPreparation.Resource("PENDING_SIGNING",listing+":"+signing));
        var chain=chain(listing,signing,true);
        if(chain!=null){successors.fence(chain,true);return;}
        var h=find(listing,signing,true);
        if(h==null)return;
        var membership=new ListingHrEffectMembership(jdbc);
        var m=new Member(Kind.PENDING_SIGNING,listing,signing,h.effect()==null?h.prepared():h.effect());
        String receipt=h.effect()==null?membership.requirePrepared(h.exact(),h.version(),h.target(),m):membership.require(h.exact(),h.version(),h.target(),m);
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(h.effect()==null?HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED:
                HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE,Domain.LISTING,h.exact(),h.version(),h.target(),receipt,
                clock.instant(),keyId,key);
        var proof=central.check(q);
        if(proof==null)throw conflict();
        proof.verify(q,marketing,clock.instant());
        if(h.effect()==null && jdbc.update("""
             DELETE FROM listing_hr_signing_followup WHERE signing_id=? AND listing_id=? AND case_ref=? AND version_no=?
              AND target_digest=? AND prepared_id=? AND effect_id IS NULL
             """,signing.toString(),listing,h.exact().toString(),h.version(),h.target(),h.prepared())!=1)throw conflict();
        // 释放仅解绑失效准备行；历史成员、已发生的主位、原签约及审核动作不跟着改。
    }
    boolean designated(long listing,UUID signing,long actor){
        var c=chain(listing,signing,false);
        if(c!=null){successors.requireComplete(c.head());return c.head().current()==actor;}
        var h=find(listing,signing,false);return h!=null&&h.receiver()==actor;
    }
    boolean handlesOriginalDual(){return dual!=null;}
    boolean requireOriginalDualReceipt(long listing,UUID signing,UUID collaboration,long actor,long broker,long company,String originalHash){
        if(dual==null)return false;
        var h=find(listing,signing,false);if(h==null||h.effect()==null)return false;
        if(h.outgoing()!=actor||h.company()!=company||h.broker()==broker||!hash(originalHash)
                ||!Objects.equals(h.store(),AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY)))throw denied();
        var binding=AuthzRequestScope.requireOriginalIngress().binding();
        var path="/listings/"+listing+"/signing/collaborations/"+collaboration+"/registration";
        if(!"POST".equals(binding.method())||!"gateway".equals(binding.callerService())
                ||!"listing-master-service".equals(binding.audience())||!path.equals(binding.originalPath())
                ||!path.equals(binding.targetPath())||!binding.query().isEmpty())throw denied();
        var rows=jdbc.queryForList("""
            SELECT o.receipt_digest FROM listing_signing_collab_registration_day_store_origin o
              JOIN listing_signing_collaboration_registration cr ON cr.signing_id=o.signing_id AND cr.collaboration_id=o.collaboration_id
                    AND cr.collaboration_version=o.collaboration_version
              JOIN listing_signing_registration r ON r.signing_id=o.signing_id AND r.draft_id=o.draft_id AND r.initial_hold_id=o.hold_id
                    AND r.actor_user_id=o.actor_user_id AND r.registered_company_id=o.company_id AND r.request_id=o.command_id
              JOIN listing_signing_collaboration c ON c.collaboration_id=cr.collaboration_id AND c.listing_id=o.listing_id
                    AND c.seller_user_id=o.actor_user_id AND c.seller_broker_id=o.broker_id AND c.company_id=o.company_id
                    AND r.registered_ms<c.expires_ms
             WHERE o.listing_id=? AND o.signing_id=? AND o.collaboration_id=? AND o.collaboration_version=1
                    AND o.actor_user_id=? AND o.broker_id=? AND o.company_id=? AND o.current_store_org_id=?
                    AND o.declaration_digest=? AND o.verified_at_epoch>0
            """,String.class,listing,signing.toString(),collaboration.toString(),actor,broker,company,h.store(),originalHash);
        if(rows.size()!=1||!hash(rows.get(0)))throw conflict();
        var member=new Member(Kind.PENDING_SIGNING,listing,signing,h.effect());
        var aggregate=new ListingHrEffectMembership(jdbc).require(h.exact(),h.version(),h.target(),member);
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,h.exact(),h.version(),h.target(),aggregate,clock.instant(),keyId,key);
        var proof=central.check(q);if(proof==null)throw conflict();proof.verify(q,marketing,clock.instant());
        AuthzRequestScope.requireCurrent();
        return true;
    }
    boolean originalPendingViewMoved(long listing,UUID signing,long actor){
        var h=find(listing,signing,false);
        return h!=null&&h.effect()!=null&&h.outgoing()==actor;
    }
    private boolean hasDualRegister(long listing,UUID signing){
        return dual!=null&&Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM listing_signing_collaboration_registration r
                    JOIN listing_signing_collaboration c ON c.collaboration_id=r.collaboration_id
                    WHERE r.signing_id=? AND c.listing_id=?)
                """,Boolean.class,signing.toString(),listing));
    }
    ListingSigningCurrentVersionService.Projection current(long listing,UUID signing){
        if(!nativeDay)return legacyCurrent(listing,signing);
        var h=find(listing,signing,false);if(h==null||h.effect()==null)return null;
        var chain=chain(listing,signing,false);if(chain==null)throw conflict();
        var current=chain.head();
        long actor=AuthzRequestScope.actorId();
        if(h.outgoing()==actor){
            // 已办终态的历史依原入口规则；退出的是待审办理，不能注销原登记回执。
            if(hasDualRegister(listing,signing)&&!jdbc.queryForList("SELECT status FROM listing_signing_registration WHERE signing_id=?",
                    String.class,signing.toString()).equals(List.of(ListingSigningRevisionJournal.PENDING)))return null;
            throw denied();
        }
        if(current.current()!=actor)return null;
        AuthzRequestScope.requireOperation(ListingSigningRegistrationService.WRITE);
        if(!Objects.equals(h.company(),AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY))
                ||!Objects.equals(h.store(),AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY))
                ||current.broker()!=AuthzRequestScope.requireBrokerIdentity())throw denied();
        successors.fence(chain,false);
        var live=origin(h.company(),h.store(),h.outgoing(),listing,signing);
        if(live==null||!h.source().equals(live.version()))throw conflict();
        AuthzRequestScope.requireCurrent();
        long v=live.listingVersion();
        return new ListingSigningCurrentVersionService.Projection(listing,signing.toString(),null,true,ListingSigningRevisionJournal.PENDING,
                1,1,v,v,"ON_SALE",true,null,null,null,null,null,null,null,false);
    }
    private ListingSigningCurrentVersionService.Projection legacyCurrent(long listing,UUID signing){
        var h=find(listing,signing,false);if(h==null||h.effect()==null)return null;
        long actor=AuthzRequestScope.actorId();
        if(h.outgoing()==actor){
            // 已办终态的历史依原入口规则；退出的是待审办理，不能注销原登记回执。
            if(hasDualRegister(listing,signing)&&!jdbc.queryForList("SELECT status FROM listing_signing_registration WHERE signing_id=?",
                    String.class,signing.toString()).equals(List.of(ListingSigningRevisionJournal.PENDING)))return null;
            throw denied();
        }
        if(h.receiver()!=actor)return null;
        AuthzRequestScope.requireOperation(ListingSigningRegistrationService.WRITE);
        if(!Objects.equals(h.company(),AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY))
                ||!Objects.equals(h.store(),AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY))
                ||h.broker()!=AuthzRequestScope.requireBrokerIdentity())throw denied();
        var m=new Member(Kind.PENDING_SIGNING,listing,signing,h.effect());
        var aggregate=new ListingHrEffectMembership(jdbc).require(h.exact(),h.version(),h.target(),m);
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,h.exact(),h.version(),h.target(),aggregate,clock.instant(),keyId,key);
        var proof=central.check(q);if(proof==null)throw conflict();proof.verify(q,marketing,clock.instant());
        var live=origin(h.company(),h.store(),h.outgoing(),listing,signing);
        if(live==null||!h.source().equals(live.version()))throw conflict();
        AuthzRequestScope.requireCurrent();
        long v=live.listingVersion();
        return new ListingSigningCurrentVersionService.Projection(listing,signing.toString(),null,true,ListingSigningRevisionJournal.PENDING,
                1,1,v,v,"ON_SALE",true,null,null,null,null,null,null,null,false);
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static String digest(String v){return HrHandoffCompletionEvidence.digest(v);}
}
