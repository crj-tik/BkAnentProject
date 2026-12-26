package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.SigningWaitlistQualification.Mode;
import com.bkanent.listing.service.ListingSigningWaitlist.Entry;
import com.bkanent.listing.service.ListingSigningWaitlist.Who;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.bkanent.listing.service.ListingSigningWaitlist.*;

/** 候补单用已有 Listing HR 接手族，客户、挂牌、排队序号和原截止均不变。 */
final class ListingHrWaitlistResponsibility {
    private static final ListingHrEffectMembership.Kind KIND=ListingHrEffectMembership.Kind.SIGNING_WAITLIST;
    private static final String SIGNED_SOURCE_SKETCH=HrHandoffCompletionEvidence.digest("listing-native-vacant-source-only");
    static final Set<String> TABLES=Set.of("listing_signing_waitlist_cycle","listing_signing_waitlist_entry",
            "listing_signing_waitlist_action","listing_signing_waitlist_notice","listing_hr_waitlist_handler");
    private final JdbcTemplate jdbc;
    private final HrHandoffEffectiveVisibilityRpc visibility;
    private final Pin market,signer;
    private final PrivateKey key;
    private final Clock clock;
    private final ListingHrSuccessorHandler completed;
    ListingHrWaitlistResponsibility(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc visibility,Pin market,Pin signer,PrivateKey key,Clock clock){
        this.jdbc=jdbc;this.visibility=visibility;this.market=market;this.signer=signer;this.key=key;this.clock=clock;
        completed=new ListingHrSuccessorHandler(jdbc,visibility,signer.id(),market,key,clock);
    }
    record Candidate(Entry row,Item item,String predecessor,Who current){ }
    record Edge(UUID caseRef,long version,String binding,long previous,long previousBroker,long next,long nextBroker,long store,
                String prior,String source,String prepared,String effect){
        ListingHrEffectMembership.Member member(Entry row,String value){return new ListingHrEffectMembership.Member(KIND,row.listing(),row.id(),value);}
    }
    record Chain(Who holder,String proof,Edge pending,boolean transferred){}
    private HrHandoffLocalPartialPreparation partial;
    void bindPartial(HrHandoffLocalPartialPreparation value){if(partial!=null)throw conflict();partial=Objects.requireNonNull(value);}
    void requireOldMutationOpen(String id){
        var found=jdbc.query(ListingSigningWaitlist.ENTRY+" e WHERE e.waitlist_id=? FOR UPDATE",ListingSigningWaitlist::row,id);
        if(found.size()!=1||!found.get(0).id().toString().equals(id))throw conflict();
        holder(found.get(0),true);
    }
    Who holder(Entry row,boolean lock){
        if(lock&&partial!=null)partial.allowResource(new HrHandoffLocalPartialPreparation.Resource("WAITLIST",row.id().toString()));
        var chain=chain(row,lock);
        if(lock&&chain.pending()!=null)release(row,chain.pending());
        return chain.holder();
    }
    /** 仅已办结原候补成员链中的当前本人；不是普通候补新登记的授权。 */
    boolean isCompletedCurrentHolder(Entry row,Who candidate){
        var c=chain(row,false);
        return c.transferred()&&c.holder().equals(candidate);
    }
    private Chain chain(Entry row,boolean lock){
        var edges=jdbc.query("""
                SELECT case_ref,version_no,target_digest,previous_actor,previous_broker,next_actor,next_broker,original_store,
                   predecessor,source_digest,prepared_id,effect_id FROM listing_hr_waitlist_handler
                 WHERE waitlist_id=? AND listing_id=? ORDER BY case_ref,version_no LIMIT 65
                """+(lock?" FOR UPDATE":""),(r,n)->new Edge(uuid(r.getString(1)),r.getLong(2),r.getString(3),r.getLong(4),
                    r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12)),
                row.id().toString(),row.listing());
        if(edges.size()>64)throw unavailable();
        var each=new HashMap<String,Edge>();
        for(var edge:edges)if(each.put(edge.prior(),edge)!=null)throw conflict();
        var holder=new Who(row.originActor(),row.originBroker(),row.company(),row.store());
        String proof=stamp("原候补来源",row.id(),row.listing(),row.cycle(),row.company(),row.store(),row.intakeDigest());
        var cases=new HashSet<UUID>();Edge incomplete=null;boolean transferred=false;
        while(true){
            var e=each.remove(proof);if(e==null)break;
            if(!cases.add(e.caseRef())||e.previous()!=holder.actor()||e.previousBroker()!=holder.broker()||e.store()!=row.store()
                    ||e.next()==holder.actor()||e.nextBroker()==holder.broker())throw conflict();
            if(e.effect()==null){incomplete=e;break;}
            completed.requireComplete(new ListingHrSuccessorHandler.Member(KIND,row.id().toString(),row.listing(),e.caseRef(),e.version(),
                    e.binding(),row.id(),row.originActor(),row.originBroker(),row.store(),e.next(),e.nextBroker(),e.source(),e.prepared(),e.effect()));
            proof=e.effect();holder=new Who(e.next(),e.nextBroker(),row.company(),row.store());transferred=true;
        }
        if(!each.isEmpty())throw conflict();
        return new Chain(holder,proof,incomplete,transferred);
    }
    private void release(Entry row,Edge edge) {
        var aggregate=new ListingHrEffectMembership(jdbc).requirePrepared(edge.caseRef(),edge.version(),edge.binding(),edge.member(row,edge.prepared()));
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,
                Domain.LISTING,edge.caseRef(),edge.version(),edge.binding(),aggregate,clock.instant(),signer.id(),key);
        var result=visibility.check(q);if(result==null)throw conflict();result.verify(q,market,clock.instant());
        expectOne(jdbc.update("""
                DELETE FROM listing_hr_waitlist_handler WHERE waitlist_id=? AND case_ref=? AND version_no=?
                  AND target_digest=? AND prepared_id=? AND effect_id IS NULL
                """,row.id().toString(),edge.caseRef().toString(),edge.version(),edge.binding(),edge.prepared()));
    }
    List<Candidate> bounded(Target t,boolean sourceRead){return bounded(t,sourceRead,null);}
    List<Candidate> boundedPage(Target t,List<String> selected){
        if(selected==null||selected.isEmpty()||selected.size()>HrHandoffJdbcPages.PAGE_SIZE
                ||!selected.equals(selected.stream().distinct().sorted().toList()))throw conflict();
        return bounded(t,false,selected);
    }
    private List<Candidate> bounded(Target t,boolean sourceRead,List<String> selected){
        long outgoing=t.source().outgoing();
        var args=new ArrayList<Object>(List.of(outgoing,outgoing));
        var filter=selected==null?"":" AND e.waitlist_id IN ("+String.join(",",Collections.nCopies(selected.size(),"?"))+")";
        if(selected!=null)args.addAll(selected);
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,ListingSigningWaitlist.ENTRY+"""
            e WHERE e.stage IN ('WAITING','RESERVED','CONFIRMED') AND (e.original_actor=? OR
                EXISTS(SELECT 1 FROM listing_hr_waitlist_handler h WHERE h.waitlist_id=e.waitlist_id AND h.next_actor=?))
            """+filter+" ORDER BY e.listing_id,e.waitlist_id /* HR_PAGE */",ListingSigningWaitlist::row,args.toArray());
        var found=new ArrayList<Candidate>();
        for(var row:rows){
            if(row.company()!=t.source().company()||row.store()<=0||!ListingHrEffectMembership.hash(row.intakeDigest()))throw unavailable();
            var chain=chain(row,false);
            // 只排除有真实原店证或已完成移交的旧经办；不能将缺证订单当作空。
            if(row.store()!=t.originalStore()||chain.holder().actor()!=outgoing)continue;
            var item=item(t,row,chain);
            if(chain.pending()!=null&&!belongs(t,chain.pending())){
                if(!sourceRead||t.version()!=1||!SIGNED_SOURCE_SKETCH.equals(t.manifestDigest()))throw conflict();
                verifyPreparedSourceOnly(t,row,chain,item);
            }
            found.add(new Candidate(row,item,chain.proof(),chain.holder()));
        }
        if(selected!=null&&!found.stream().map(x->x.row().id().toString()).sorted().toList().equals(selected))throw conflict();
        return List.copyOf(found);
    }
    private void verifyPreparedSourceOnly(Target t,Entry row,Chain chain,Item item){
        var p=chain.pending();
        // 验源的受签草图不是归档版；按同案真实版本核本地准备，不赋予生效或变更经办。
        if(!p.caseRef().equals(t.source().caseRef())||p.store()!=t.originalStore()||p.next()!=t.source().receiver()
                ||!item.versionDigest().equals(p.source())
                ||!stamp("候补交接准备",p.binding(),item.versionDigest(),chain.proof(),p.nextBroker()).equals(p.prepared()))
            throw conflict();
        String local=new ListingHrEffectMembership(jdbc).requirePrepared(p.caseRef(),p.version(),p.binding(),p.member(row,p.prepared()));
        var receipt=jdbc.queryForList("""
                SELECT prepare_digest FROM listing_hr_vacant_receipt
                WHERE case_ref=? AND version_no=? AND binding_digest=? AND recipient_broker=? AND effect_digest IS NULL
                """,String.class,p.caseRef().toString(),p.version(),p.binding(),p.nextBroker());
        if(!receipt.equals(List.of(local)))throw conflict();
    }
    /** 不将原协作/草稿管理权移交；只识别已作为本候补原件的确切历史。 */
    List<String> retainedOrigins(Target t,Mode mode){
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"""
             SELECT intake_origin FROM listing_signing_waitlist_entry WHERE original_actor=? AND original_store=?
               AND company_id=? AND intake_mode=? AND CHAR_LENGTH(intake_digest)=64 ORDER BY waitlist_id /* HR_PAGE */
             """,String.class,t.source().outgoing(),t.originalStore(),t.source().company(),mode.name());
        if(mode==Mode.SINGLE){
            // 只把实际触发此队列递补、已独审终止且无原主位的确切签约草稿移出待办。
            var released=com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"""
                    SELECT DISTINCT d.draft_id FROM listing_signing_waitlist_entry e
                    JOIN listing_signing_cancellation c ON c.cancellation_id=e.promotion_trigger_id AND c.listing_id=e.listing_id
                    JOIN listing_signing_registration r ON r.signing_id=c.signing_id AND r.initial_hold_id=c.released_hold_id
                        AND r.registration_revision=c.revision_after AND r.status='CANCELLED'
                    JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=e.listing_id
                        AND d.actor_user_id=r.actor_user_id AND d.actor_user_id=e.original_actor AND d.broker_id=e.original_broker
                    JOIN listing_signing_single_submission_day_store_origin o ON o.signing_id=r.signing_id AND o.draft_id=d.draft_id
                        AND o.hold_id=r.initial_hold_id AND o.listing_id=d.listing_id AND o.listing_version=d.listing_version
                        AND o.actor_user_id=d.actor_user_id AND o.broker_id=d.broker_id AND o.command_id=r.request_id
                        AND o.company_id=r.registered_company_id AND o.declaration_digest=LOWER(HEX(r.request_hash))
                        AND o.current_store_org_id=e.original_store AND o.company_id=e.company_id AND o.verified_at_epoch>0
                        AND CHAR_LENGTH(o.receipt_digest)=64
                    WHERE e.original_actor=? AND e.original_store=? AND e.company_id=? AND CHAR_LENGTH(e.intake_digest)=64
                      AND c.actor_user_id<>d.actor_user_id AND c.revision_after=c.revision_before+1
                      AND NOT EXISTS(SELECT 1 FROM listing_signing_primary_hold h WHERE h.signing_id=r.signing_id) ORDER BY d.draft_id /* HR_PAGE */
                    """,String.class,t.source().outgoing(),t.originalStore(),t.source().company());
            var all=new ArrayList<>(rows);all.addAll(released);rows=all;
        }
        if(rows.stream().anyMatch(r->!uuid(r).toString().equals(r)))throw unavailable();
        return rows.stream().distinct().toList();
    }
    ListingHrEffectMembership.Member step(HrHandoffListingVacantRpc.Order order,Candidate expected,long nextBroker,String domainPrepared){
        return stepPage(order.target(),order.effect(),order.activation(),expected,nextBroker,domainPrepared);
    }
    ListingHrEffectMembership.Member stepPage(Target t,Effect mode,UserSeal activation,Candidate expected,long nextBroker,String domainPrepared){
        ListingHrEffectMembership.writable();
        if((mode==Effect.EFFECTIVE)!=(activation!=null))throw conflict();
        var row=expected.row();
        if(!jdbc.queryForList("SELECT id FROM listing_info WHERE id=? FOR UPDATE",Long.class,row.listing()).equals(List.of(row.listing())))throw conflict();
        var current=one(jdbc.query(ListingSigningWaitlist.ENTRY+" WHERE waitlist_id=? AND listing_id=? FOR UPDATE",
                ListingSigningWaitlist::row,row.id().toString(),row.listing()));
        var chain=chain(current,true);
        if(!row.equals(current)||!item(t,current,chain).equals(expected.item())||!chain.proof().equals(expected.predecessor())
                ||!chain.holder().equals(expected.current())||nextBroker<=0||nextBroker==expected.current().broker())throw conflict();
        String prepared=stamp("候补交接准备",t.binding(),expected.item().versionDigest(),chain.proof(),nextBroker);
        var member=new ListingHrEffectMembership.Member(KIND,row.listing(),row.id(),prepared);
        if(chain.pending()!=null&&(!belongs(t,chain.pending())||chain.pending().nextBroker()!=nextBroker
                ||chain.pending().next()!=t.source().receiver()||!prepared.equals(chain.pending().prepared())))throw conflict();
        if(mode==Effect.PREPARED_NO_EFFECT){
            if(chain.pending()==null)expectOne(jdbc.update("""
                INSERT INTO listing_hr_waitlist_handler(waitlist_id,listing_id,case_ref,version_no,target_digest,previous_actor,
                   previous_broker,next_actor,next_broker,original_store,predecessor,source_digest,prepared_id)
                  VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,row.id().toString(),row.listing(),t.source().caseRef().toString(),t.version(),t.binding(),
                       chain.holder().actor(),chain.holder().broker(),t.source().receiver(),nextBroker,row.store(),chain.proof(),
                       expected.item().versionDigest(),prepared));
            return member;
        }
        if(chain.pending()==null||activation==null||domainPrepared==null
                ||!domainPrepared.equals(new ListingHrEffectMembership(jdbc).requirePrepared(t.source().caseRef(),t.version(),t.binding(),member)))
            throw conflict();
        String effect=stamp("候补交接生效",prepared,activation.request(),activation.previousStep());
        // 只追加当前经办证明；原候补会员表、已确认动作和时钟不写。
        expectOne(jdbc.update("""
            UPDATE listing_hr_waitlist_handler SET effect_id=? WHERE waitlist_id=? AND case_ref=? AND version_no=?
               AND target_digest=? AND prepared_id=? AND predecessor=? AND effect_id IS NULL
            """,effect,row.id().toString(),t.source().caseRef().toString(),t.version(),t.binding(),prepared,chain.proof()));
        return new ListingHrEffectMembership.Member(KIND,row.listing(),row.id(),effect);
    }
    private static boolean belongs(Target t,Edge e){return t.source().caseRef().equals(e.caseRef())&&t.version()==e.version()&&t.binding().equals(e.binding());}
    private static Item item(Target t,Entry row,Chain chain){
        String opaque=stamp("候补原单引用",HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore()),row.id());
        return new Item(opaque,stamp("候补确切冻结责任",opaque,row.id(),row.listing(),row.cycle(),row.sequence(),row.company(),row.store(),row.intakeDigest(),
                row.buyer(),row.seller(),row.stage(),row.version(),row.promotion(),row.promoted(),row.expires(),row.confirmed(),
                row.confirmer(),chain.holder().actor(),chain.holder().broker(),chain.proof()));
    }
}
