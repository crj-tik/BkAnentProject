package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 当前站内经办另记，挂牌原作者、房源常规读取范围和房源内容不变。 */
final class ListingHrRegisteredProperty {
    static final String SWITCH="handoff.hr-rehearsal.linked-store-save-enabled";
    private final JdbcTemplate jdbc;
    private final long company;
    private final Clock clock;
    private final Pin marketing,auth,listing;
    private final PrivateKey key;
    private final HrHandoffEffectiveVisibilityRpc visibility;
    private final ListingHrSuccessorHandler successors;
    record Property(long id,UUID link,Item item,String closedApplication){}
    private record Observed(long id,Long store,Long saleVersion,String state,Long broker,Long recordedActor,Long recordedBroker,
                            Long storeProof,Long storeBusiness,Long issued,String signedOrigin,String admission){}
    private record Handler(UUID ref,long version,String target,String source,long actor,long broker,String prepared,String effect){}
    ListingHrRegisteredProperty(JdbcTemplate j,long company,Clock clock,Pin marketing,Pin auth,Pin listing,PrivateKey key,HrHandoffEffectiveVisibilityRpc visibility){
        this.jdbc=j;this.company=company;this.clock=clock;this.marketing=marketing;this.auth=auth;this.listing=listing;this.key=key;this.visibility=visibility;
        this.successors=new ListingHrSuccessorHandler(j,visibility,listing.id(),marketing,key,clock);
    }
    List<Property> read(Target t){return read(t,Set.of());}
    List<Property> read(Target t,Set<Long> signedWorkListings){return read(t,signedWorkListings,null);}
    List<Property> readPage(Target t,List<Long> selected){
        if(selected==null||selected.isEmpty()||selected.size()>HrHandoffJdbcPages.PAGE_SIZE
                ||selected.stream().anyMatch(id->id==null||id<=0)||!selected.equals(selected.stream().distinct().sorted().toList()))throw missing();
        return read(t,Set.of(),selected);
    }
    private List<Property> read(Target t,Set<Long> signedWorkListings,List<Long> selected){
        if(t.source().company()!=company)throw ListingHrScopeAdmission.denied();
        var args=new ArrayList<Object>(List.of(company,t.source().outgoing(),t.source().outgoing(),t.source().outgoing()));
        var exactFilter=selected==null?"":" AND l.id IN ("+String.join(",",Collections.nCopies(selected.size(),"?"))+")";
        if(selected!=null)args.addAll(selected);
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT l.id,a.original_store,l.version,l.status,l.broker_id,o.actor_user_id,o.broker_id,o.current_store_org_id,
                   o.current_store_business_id,o.verified_at_epoch,o.receipt_digest,a.authority_digest
            FROM listing_info l
            LEFT JOIN listing_hr_scope_admission a ON a.kind='LISTING' AND CAST(a.entry_id AS BINARY)=CAST(CAST(l.id AS CHAR) AS BINARY)
                  AND a.company_id=? AND a.actor_id=l.owner_user_id
            LEFT JOIN listing_registration_day_store_origin o ON o.listing_id=l.id AND o.company_id=a.company_id
                  AND o.current_store_org_id=a.original_store AND o.listing_version=0
                  AND o.current_membership_id>0 AND o.current_mapping_version>0
            WHERE (l.owner_user_id=? OR EXISTS(SELECT 1 FROM listing_hr_registered_property_handler h
                  WHERE h.listing_id=l.id AND h.next_actor=?)
               OR EXISTS(SELECT 1 FROM listing_hr_successor_handler h WHERE h.member_kind='REGISTERED_PROPERTY'
                  AND h.listing_id=l.id AND h.next_actor=?))
            """+exactFilter+" ORDER BY l.id /* HR_PAGE */",(r,n)->new Observed(r.getLong(1),r.getObject(2,Long.class),r.getObject(3,Long.class),r.getString(4),r.getObject(5,Long.class),
            r.getObject(6,Long.class),r.getObject(7,Long.class),r.getObject(8,Long.class),r.getObject(9,Long.class),r.getObject(10,Long.class),r.getString(11),r.getString(12)),
            args.toArray());
        var live=new ArrayList<Property>();
        for(var r:rows){
            if(!positive(r.store())||!Objects.equals(r.store(),r.storeProof())||!positive(r.storeBusiness())||!positive(r.issued())
                ||!positive(r.recordedActor())||!positive(r.broker())||!Objects.equals(r.broker(),r.recordedBroker())
                ||!ListingHrEffectMembership.hash(r.signedOrigin())||!ListingHrEffectMembership.hash(r.admission()))throw missing();
            var chain=chain(r.id(),false);
            if(chain==null&&!Long.valueOf(t.source().outgoing()).equals(r.recordedActor()))throw missing();
            if(chain!=null){
                if(chain.head().original()!=r.recordedActor()||chain.head().originalBroker()!=r.broker()||chain.head().store()!=r.store())throw missing();
                successors.requireComplete(chain.head());
                if(chain.head().current()!=t.source().outgoing())continue; // 已完成前案不再属于其旧经办。
            }
            if(r.store()!=t.originalStore()||signedWorkListings.contains(r.id()))continue;
            // 只接当前有效在售原件。删除、签约占用或其他未证状态都不假定为已办结。
            if(r.saleVersion()==null||r.saleVersion()<0||!"ON_SALE".equals(r.state())
                ||!exists("SELECT 1 FROM listing_info WHERE id=? AND deleted=0",r.id())
                ||exists("SELECT 1 FROM listing_signing_primary_hold WHERE listing_id=?",r.id())
                ||exists("SELECT 1 FROM listing_transfer_completion WHERE listing_id=?",r.id()))throw missing();
            var closed=approvedFirst(t.originalStore(),r.recordedActor(),r);
            String ref=HrHandoffStoreDraftJoin.listingPointer(t,r.id());
            String version=HrHandoffCompletionEvidence.digest(String.join("\n",ref,Long.toString(r.saleVersion()),r.state(),
                    Long.toString(r.broker()),r.signedOrigin(),r.admission(),String.join("\n",closed)));
            if(chain!=null)version=HrHandoffCompletionEvidence.digest(version+"\n"+successors.predecessor(t,chain));
            live.add(new Property(r.id(),UUID.nameUUIDFromBytes(ref.getBytes(StandardCharsets.US_ASCII)),new Item(ref,version),closed.get(0)));
        }
        // 同一原店可以有多笔在售，逐项保留真实原收件、审批及独立清单引用。
        if(live.stream().map(Property::id).distinct().count()!=live.size()
                ||selected!=null&&!live.stream().map(Property::id).sorted().toList().equals(selected))throw missing();
        return List.copyOf(live);
    }
    String closedApplicationForReturned(Target t,long listing){ return closedOriginalApplication(t,listing,t.source().outgoing()); }
    String closedOriginalApplication(Target t,long listing,long actualOriginal){
        var rows=jdbc.query("""
            SELECT id,version,broker_id FROM listing_info
             WHERE id=? AND owner_user_id=? AND deleted=0 AND status='ON_SALE' AND broker_id>0 AND version>=0
            """,(r,n)->new Observed(r.getLong(1),null,r.getLong(2),null,r.getLong(3),null,null,null,null,null,null,null),
                listing,actualOriginal);
        if(rows.size()!=1)throw missing();
        return approvedFirst(t.originalStore(),actualOriginal,rows.get(0)).get(0);
    }
    private List<String> approvedFirst(Target t,Observed r){
        return approvedFirst(t.originalStore(),t.source().outgoing(),r);
    }
    List<String> completedFirst(Target t,long listing,long version,long broker){
        return completedOriginalFirst(t,listing,version,broker,t.source().outgoing());
    }
    List<String> completedOriginalFirst(Target t,long listing,long version,long broker,long originalActor){
        return approvedFirst(t.originalStore(),originalActor,new Observed(listing,null,version,null,broker,null,null,null,null,null,null,null));
    }
    private List<String> approvedFirst(long store,long original,Observed r){
        // 只排除同一挂牌实际独立完成的首件。单独状态值、无原准入或其他待办绝不能充作已完成审批。
        var rows=jdbc.query("""
              SELECT a.application_id,a.request_hash,s.authority_digest,r.review_id,r.request_hash,h.id
              FROM listing_application a
              JOIN listing_hr_scope_admission s ON s.kind='APPLICATION' AND s.entry_id=a.application_id
                   AND s.actor_id=a.actor_user_id AND s.company_id=a.submitted_company_id AND s.original_store=?
              JOIN listing_application_review r ON r.application_id=a.application_id AND r.listing_id=a.listing_id
                   AND r.decision='APPROVE' AND r.application_status='APPROVED' AND r.listing_status='ON_SALE'
                   AND r.reviewed_submitted_version=a.submitted_version AND r.resulting_version=a.submitted_version+1
                   AND r.reviewer_user_id<>a.actor_user_id AND r.index_event_id IS NOT NULL
              JOIN listing_status_record h ON h.id=r.status_record_id AND h.listing_id=a.listing_id AND h.action='LISTING_APPROVED'
                   AND h.to_status='ON_SALE' AND h.operator_user_id=r.reviewer_user_id AND CAST(h.request_id AS BINARY)=CAST(r.review_id AS BINARY)
              WHERE a.listing_id=? AND a.actor_user_id=? AND a.submitted_owner_user_id=a.actor_user_id
                 AND a.submitted_broker_id=? AND a.submitted_company_id=? AND a.type='FIRST' AND a.binding_recorded=TRUE
                 AND a.history_incomparable=FALSE AND a.status='APPROVED' AND r.resulting_version=? LIMIT 2
              """,(x,n)->{
                var req=x.getBytes(2);var receipt=x.getBytes(5);
                if(req==null||req.length!=32||receipt==null||receipt.length!=32||!ListingHrEffectMembership.hash(x.getString(3)))throw missing();
                return List.of(x.getString(1),HexFormat.of().formatHex(req),x.getString(3),x.getString(4),HexFormat.of().formatHex(receipt),x.getString(6));
              },store,r.id(),original,r.broker(),company,r.saleVersion());
        if(rows.size()!=1)throw missing();return rows.get(0);
    }
    List<ListingHrEffectMembership.Member> applyAll(HrHandoffListingVacantRpc.Order o,List<Property> archived,
                                                      String aggregate,Set<Long> signedWorkListings){
        ListingHrEffectMembership.writable();
        if(archived==null)throw missing();
        var t=o.target();
        long receiver=o.verify(marketing,auth,clock.instant());
        var ordered=archived.stream().sorted(Comparator.comparingLong(Property::id)).toList();
        if(!archived.equals(ordered)||ordered.stream().map(Property::id).distinct().count()!=ordered.size())throw missing();
        // 全部原挂牌先按主键锁住，再一次比对完整切面；不能逐笔放行一个后来遗漏或已改版的清单。
        for(var home:ordered)lockParent(home.id());
        if(!read(t,signedWorkListings).equals(ordered))throw missing();
        var members=new ArrayList<ListingHrEffectMembership.Member>();
        for(var home:ordered)members.add(applyLocked(o.target(),o.effect(),o.activation(),home,aggregate,receiver));
        o.verify(marketing,auth,clock.instant());
        return List.copyOf(members);
    }
    ListingHrEffectMembership.Member applyPageMember(Target t,Property original,long receiver,String aggregate,UserSeal activation){
        ListingHrEffectMembership.writable();lockParent(original.id());
        if(!readPage(t,List.of(original.id())).equals(List.of(original))||(aggregate==null)!=(activation==null))throw missing();
        return applyLocked(t,activation==null?Effect.PREPARED_NO_EFFECT:Effect.EFFECTIVE,activation,original,aggregate,receiver);
    }
    private ListingHrEffectMembership.Member applyLocked(Target t,Effect mode,UserSeal activation,Property previous,
                                                            String aggregate,long receiver){
        var chain=chain(previous.id(),true);
        if(chain!=null){
            var receipt=successors.persist(t,chain,previous.link(),previous.item().versionDigest(),receiver,aggregate,activation);
            return new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.REGISTERED_PROPERTY,previous.id(),previous.link(),receipt);
        }
        var physical=existing(previous.id(),true);
        var prepared=HrHandoffCompletionEvidence.digest("listing-home-prepare:v1\n"+t.binding()+"\n"+previous.item().versionDigest()+"\n"+receiver);
        var id=previous.link().toString();var exact=t.source().caseRef();
        if(physical!=null&&(physical.version()!=t.version()||!physical.ref().equals(exact)||!physical.target().equals(t.binding())
                ||!physical.source().equals(previous.item().versionDigest())||physical.actor()!=t.source().receiver()
                ||physical.broker()!=receiver||!prepared.equals(physical.prepared())))throw ListingHrScopeAdmission.conflict();
        var kind=ListingHrEffectMembership.Kind.REGISTERED_PROPERTY;
        if(mode==Effect.PREPARED_NO_EFFECT){
            if(physical==null&&jdbc.update("""
                 INSERT INTO listing_hr_registered_property_handler(property_ref,listing_id,case_ref,version_no,target_digest,
                   source_version,original_actor,original_store,next_actor,next_broker,prepared_id) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                 """,id,previous.id(),exact.toString(),t.version(),t.binding(),previous.item().versionDigest(),t.source().outgoing(),
                 t.originalStore(),t.source().receiver(),receiver,prepared)!=1)throw ListingHrScopeAdmission.conflict();
            return new ListingHrEffectMembership.Member(kind,previous.id(),previous.link(),prepared);
        }
        if(physical==null||aggregate==null||!aggregate.equals(new ListingHrEffectMembership(jdbc).requirePrepared(exact,t.version(),t.binding(),
                new ListingHrEffectMembership.Member(kind,previous.id(),previous.link(),prepared))))throw ListingHrScopeAdmission.conflict();
        if(physical.effect()!=null)return new ListingHrEffectMembership.Member(kind,previous.id(),previous.link(),physical.effect());
        String effect=HrHandoffCompletionEvidence.digest("listing-home-effective:v1\n"+prepared+"\n"+activation.request()+"\n"+activation.previousStep());
        if(jdbc.update("""
               UPDATE listing_hr_registered_property_handler SET effect_id=? WHERE listing_id=? AND property_ref=? AND prepared_id=?
                 AND effect_id IS NULL
               """,effect,previous.id(),id,prepared)!=1)throw ListingHrScopeAdmission.conflict();
        return new ListingHrEffectMembership.Member(kind,previous.id(),previous.link(),effect);
    }
    com.bkanent.common.listing.ListingSnapshotBatchReadItem readContinuation(HrHandoffStoreContinuation target,String purpose,
            java.util.function.LongFunction<com.bkanent.common.listing.ListingSnapshotBatchReadItem> frozenRead){
        var lease=com.bkanent.common.a2a.A2aCredentialContext.required();
        var context=lease.authorizationContext();
        boolean confirm="MARKETING_DRAFT_CONFIRM".equals(purpose);
        if(target==null||!lease.versioned()||!"agent-service".equals(context.audience())
                ||!target.run().equals(context.runId())||context.sessionId()==null||!"listing.read".equals(lease.requireDelegatedOperation())
                ||(!confirm&&!"MARKETING_DRAFT_CREATE".equals(purpose))
                ||!Long.valueOf(company).equals(context.companyId())||context.departmentId()!=null
                ||!positive(context.orgStoreId())||!positive(context.businessIdentities().get("BROKER")))throw ListingHrScopeAdmission.denied();
        lease.requireOperation("marketing.draft.write.own");
        if(confirm)lease.requireOperation("marketing.draft.review.own");
        long actor=Long.parseLong(context.actorId()),store=context.orgStoreId(),broker=context.businessIdentities().get("BROKER");
        var manager=new org.springframework.jdbc.datasource.DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        var tx=new org.springframework.transaction.support.TransactionTemplate(manager);
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        tx.setReadOnly(true);tx.setTimeout(4);
        return Objects.requireNonNull(tx.execute(status->{
            var chain=chain(target.listing(),false);
            if(chain==null)throw missing();
            successors.fence(chain,false);
            var current=chain.head();
            if(!current.caseRef().equals(target.caseRef())||current.version()!=target.caseVersion()||current.store()!=store
                    ||current.current()!=actor||current.broker()!=broker)throw ListingHrScopeAdmission.denied();
            var rows=jdbc.query("""
                SELECT h.original_actor,h.property_ref,h.target_digest,h.effect_id,l.broker_id
                  FROM listing_hr_registered_property_handler h
                  JOIN listing_info l ON l.id=h.listing_id AND l.owner_user_id=h.original_actor
                   AND l.version=? AND l.deleted=0 AND l.status='ON_SALE'
                  JOIN listing_hr_scope_admission a ON a.kind='LISTING' AND CAST(a.entry_id AS BINARY)=CAST(CAST(l.id AS CHAR) AS BINARY)
                   AND a.actor_id=h.original_actor AND a.company_id=? AND a.original_store=h.original_store
                  JOIN listing_registration_day_store_origin o ON o.listing_id=l.id AND o.actor_user_id=h.original_actor
                   AND o.broker_id=l.broker_id AND o.company_id=a.company_id AND o.current_store_org_id=h.original_store
                   AND o.listing_version=0 AND o.current_membership_id>0 AND o.current_mapping_version>0
                   AND o.current_store_business_id>0 AND o.verified_at_epoch>0
                 WHERE h.listing_id=? AND h.original_store=? AND h.effect_id IS NOT NULL
                   AND LENGTH(a.authority_digest)=64 AND LENGTH(o.receipt_digest)=64 LIMIT 2
                """,(r,n)->new Received(r.getLong(1),UUID.fromString(r.getString(2)),r.getString(3),r.getString(4),r.getLong(5)),
                    target.listingVersion(),company,target.listing(),store);
            if(rows.size()!=1)throw ListingHrScopeAdmission.denied();
            var found=rows.get(0);
            // 同版独立首审以及该笔物理成员同时正确；别案/缺成员不可由后续中央缓存或普通房源读补上。
            approvedFirst(store,found.original(),new Observed(target.listing(),null,target.listingVersion(),"ON_SALE",
                    found.broker(),null,null,null,null,null,null,null));
            if(found.original()!=current.original()||found.broker()!=current.originalBroker())throw missing();
            var member=current.receipt(current.effect());
            var aggregate=new ListingHrEffectMembership(jdbc).require(target.caseRef(),target.caseVersion(),current.target(),member);
            var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,target.caseRef(),target.caseVersion(),current.target(),
                    aggregate,clock.instant(),listing.id(),key);
            var specific=HrHandoffEffectiveVisibilityRpc.StoreQuery.sign(q,target.run(),purpose,company,store,actor,broker,
                    AuthzCanonicalHash.signedContextHash(context),key);
            var proof=visibility.checkStore(specific);if(proof==null)throw missing();
            proof.verifyStore(specific,marketing,clock.instant());
            // 只传实际原作者作为本笔 SQL 条件；当前授权主体仍是指定接手人而不是历史账号。
            var snapshot=frozenRead.apply(found.original());
            if(snapshot==null||snapshot.status()!=com.bkanent.common.listing.ListingSourceStatus.CURRENT||snapshot.snapshot()==null
                    ||!("listing-v"+target.listingVersion()).equals(snapshot.snapshot().revision()))throw missing();
            proof.verifyStore(specific,marketing,clock.instant());
            lease.requireOperation("listing.read");lease.requireOperation("marketing.draft.write.own");
            if(confirm)lease.requireOperation("marketing.draft.review.own");
            return snapshot;
        }));
    }
    private record Received(long original,UUID property,String target,String effect,long broker){ }
    private HrHandoffLocalPartialPreparation partial;
    void bindPartial(HrHandoffLocalPartialPreparation value){if(partial!=null)throw missing();partial=Objects.requireNonNull(value);}
    void fence(long home){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw missing();
        lockParent(home);
        if(partial!=null)partial.allowResource(new HrHandoffLocalPartialPreparation.Resource("PROPERTY",Long.toString(home)));
        var chain=chain(home,true);
        if(chain!=null){successors.fence(chain,true);return;}
        var h=existing(home,true);if(h==null)return;
        var ids=jdbc.queryForList("SELECT property_ref FROM listing_hr_registered_property_handler WHERE listing_id=?",String.class,home);
        if(ids.size()!=1)throw missing();
        var ref=UUID.fromString(ids.get(0));var membership=new ListingHrEffectMembership(jdbc);
        var kind=ListingHrEffectMembership.Kind.REGISTERED_PROPERTY;
        String aggregate=h.effect()==null?membership.requirePrepared(h.ref(),h.version(),h.target(),new ListingHrEffectMembership.Member(kind,home,ref,h.prepared()))
                :membership.require(h.ref(),h.version(),h.target(),new ListingHrEffectMembership.Member(kind,home,ref,h.effect()));
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(h.effect()==null?HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED:
                HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE,Domain.LISTING,h.ref(),h.version(),h.target(),aggregate,clock.instant(),listing.id(),key);
        var proof=visibility.check(q);if(proof==null)throw missing();proof.verify(q,marketing,clock.instant());
        // 本次有了中央确切释放才能续用原业务；完成后该站内指针不授予任何普通房源写权。
        if(h.effect()==null&&jdbc.update("DELETE FROM listing_hr_registered_property_handler WHERE listing_id=? AND property_ref=? AND target_digest=? AND prepared_id=? AND effect_id IS NULL",
                home,ref.toString(),h.target(),h.prepared())!=1)throw ListingHrScopeAdmission.conflict();
    }
    private void lockParent(long home){
        if(!jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",Long.class,home).equals(List.of(home)))throw missing();
    }
    private ListingHrSuccessorHandler.Chain chain(long home,boolean lock){
        var rows=jdbc.query("""
           SELECT h.case_ref,h.version_no,h.target_digest,h.property_ref,h.original_actor,l.broker_id,h.original_store,
                  h.next_actor,h.next_broker,h.source_version,h.prepared_id,h.effect_id
             FROM listing_hr_registered_property_handler h JOIN listing_info l ON l.id=h.listing_id AND l.owner_user_id=h.original_actor
             WHERE h.listing_id=?
           """+(lock?" FOR UPDATE":""),(r,n)->new ListingHrSuccessorHandler.Member(ListingHrEffectMembership.Kind.REGISTERED_PROPERTY,
                Long.toString(home),home,UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),UUID.fromString(r.getString(4)),
                r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getString(10),r.getString(11),r.getString(12)),home);
        if(rows.size()>1)throw missing();
        if(rows.isEmpty()){
            if(exists("SELECT 1 FROM listing_hr_registered_property_handler WHERE listing_id=?",home))throw missing();
            return null;
        }
        var root=rows.get(0);return root.effect()==null?null:successors.chain(root,lock);
    }
    private Handler existing(long home,boolean lock){
        var rows=jdbc.query("""
           SELECT case_ref,version_no,target_digest,source_version,next_actor,next_broker,prepared_id,effect_id
             FROM listing_hr_registered_property_handler WHERE listing_id=?
           """+(lock?" FOR UPDATE":""),(r,n)->new Handler(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6),r.getString(7),r.getString(8)),home);
        if(rows.size()>1)throw missing();return rows.isEmpty()?null:rows.get(0);
    }
    private boolean exists(String q,Object...args){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS("+q+")",Boolean.class,args));}
    private static boolean positive(Long x){return x!=null&&x>0;}
    private static AuthzException missing(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
