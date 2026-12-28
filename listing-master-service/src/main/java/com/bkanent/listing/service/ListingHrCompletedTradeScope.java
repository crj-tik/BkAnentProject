package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.listing.ListingCompletedTransferBasis;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只为已有同案范围核对原成交事实：不写 Listing 状态、原经办、材料、主占位或任何旧回执。 */
final class ListingHrCompletedTradeScope {
    private final JdbcTemplate jdbc;
    private final ListingHrRegisteredProperty property;
    private final HrHandoffEffectiveVisibilityRpc central;
    private final Pin listing,marketing;
    private final java.security.PrivateKey key;
    private final java.time.Clock clock;
    ListingHrCompletedTradeScope(JdbcTemplate jdbc,ListingHrRegisteredProperty property,HrHandoffEffectiveVisibilityRpc central,
            Pin listing,Pin marketing,java.security.PrivateKey key,java.time.Clock clock){
        this.jdbc=Objects.requireNonNull(jdbc);this.property=Objects.requireNonNull(property);
        this.central=central;this.listing=listing;this.marketing=marketing;this.key=key;this.clock=clock;
    }
    record Prior(long listing,UUID local,UUID caseRef,long version,String target,String sourceRef,String sourceVersion,
                 String prepared,String effect,long broker,String aggregate) {}
    record Closed(long listing,String draft,String submission,String application,String status,Item item,Prior predecessor,long author,long originalBroker) { }
    private record Completion(long listing,long version,String id,long transferred,String draft,String submission,
                              long saleVersion,long broker,String content,String sign,String transfer,String status) { }

    List<Closed> closed(Target t,boolean committed){return closed(t,committed,null,Set.of());}
    List<Closed> closedPage(Target t,List<Long> selected){return closedPageExcludingConsumed(t,selected,Set.of());}
    List<Closed> closedPageExcludingConsumed(Target t,List<Long> selected,Set<String> excludedCompletions){
        if(selected==null||selected.isEmpty()||selected.size()>HrHandoffJdbcPages.PAGE_SIZE
                ||selected.stream().anyMatch(id->id==null||id<=0)||!selected.equals(selected.stream().distinct().sorted().toList()))throw unknown();
        return closed(t,false,selected,excludedCompletions);
    }
    List<Closed> closedExcludingConsumed(Target t,boolean committed,Set<String> excludedCompletions){
        return closed(t,committed,null,excludedCompletions);
    }
    private record Raw(long listing,Long store,String completion){}
    private List<Closed> closed(Target t,boolean committed,List<Long> selected,Set<String> excludedCompletions){
        if(t==null||!TransactionSynchronizationManager.isActualTransactionActive()
                ||(!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                   &&(committed||!com.bkanent.common.authz.HrHandoffReadSnapshot.isActiveReadOnly(jdbc))))
            throw unknown();
        long actor=t.source().outgoing(),company=t.source().company(),store=t.originalStore();
        var args=new ArrayList<Object>(List.of(company,actor));
        var filter=selected==null?"":" AND l.id IN ("+String.join(",",Collections.nCopies(selected.size(),"?"))+")";
        if(selected!=null)args.addAll(selected);
        // 用真实完成行枚举，不依赖 SOLD；确认原完成时不会改挂牌状态。只有一笔真实相交证才可从未完成族中剔除历史。
        var raw=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT l.id,o.current_store_org_id,c.completion_id FROM listing_info l
            JOIN listing_transfer_completion c ON c.listing_id=l.id
            LEFT JOIN listing_registration_day_store_origin o ON o.listing_id=l.id AND o.actor_user_id=l.owner_user_id
              AND o.company_id=? AND o.broker_id=l.broker_id AND o.listing_version=0 AND o.current_membership_id>0
              AND o.current_mapping_version>0 AND o.verified_at_epoch>0 AND CHAR_LENGTH(o.receipt_digest)=64
            WHERE l.owner_user_id=?
            """+filter+" ORDER BY l.id /* HR_PAGE */",(r,n)->new Raw(r.getLong(1),r.getObject(2,Long.class),r.getString(3)),args.toArray());
        // 仅排除已逐笔核实消耗且无须再办的原成交；同房新交易的唯一检查保持不变。
        var remaining=raw.stream().filter(x->!excludedCompletions.contains(x.completion())).toList();
        if(remaining.stream().map(Raw::listing).distinct().count()!=remaining.size())throw unknown();
        var prior=leafReceiptCandidates(t,selected);var out=new ArrayList<Closed>();
        var transferred=new HashSet<Long>();
        for(var old:prior){
            if(!transferred.add(old.listing()))throw unknown();
            // 只有中央签名明确给出其它原店/其它接手人，才可从当前范围排除。普通异常不能当空。
            if(!applies(t,old))continue;
            long author=originalActor(old.listing(),company,store);
            var admitted=verifyOriginal(t,old.listing(),author,committed,old);
            out.add(admitted);
        }
        for(var candidate:remaining){
            if(candidate.store()==null||candidate.store()<=0)throw unknown();
            if(candidate.store()!=store||transferred.contains(candidate.listing()))continue;
            out.add(verifyOriginal(t,candidate.listing(),actor,committed,null));
        }
        if(out.stream().map(Closed::listing).distinct().count()!=out.size()
                ||selected!=null&&!out.stream().map(Closed::listing).sorted().toList().equals(selected))throw unknown();
        return out.stream().sorted(Comparator.comparingLong(Closed::listing)).toList();
    }
    private Closed verifyOriginal(Target t,long id,long actor,boolean committed,Prior prior){
        long company=t.source().company(),store=t.originalStore();
            // 首次过户材料及单经纪原登记必须各有本域同事务当前门店证；不能把归因日或现时部门当作原店。
            var rows=jdbc.query("""
                SELECT l.id,l.version,c.completion_id,c.transferred_ms,d.draft_id,s.submission_id,z.listing_version,l.broker_id,
                       LOWER(HEX(c.content_digest)),z.receipt_digest,fo.receipt_digest,l.status
                FROM listing_info l
                JOIN listing_signing_primary_hold h ON h.listing_id=l.id
                JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
                      AND r.actor_user_id=l.owner_user_id AND r.status='APPROVED'
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id AND d.listing_id=l.id
                      AND d.seller_profile_id=l.owner_customer_id AND d.broker_id=l.broker_id
                JOIN listing_signing_approval a ON a.signing_id=r.signing_id AND a.hold_id=h.hold_id AND a.listing_id=l.id
                      AND a.revision_after=r.registration_revision AND a.revision_before=1 AND a.revision_after=2 AND a.facts_revision=1
                      AND a.actor_user_id<>r.actor_user_id AND a.approved_ms>=r.registered_ms AND a.listing_version=d.listing_version
                JOIN listing_signing_single_submission_day_store_origin z ON z.signing_id=r.signing_id AND z.draft_id=d.draft_id
                      AND z.listing_id=l.id AND z.listing_version=d.listing_version AND z.hold_id=h.hold_id
                      AND z.actor_user_id=r.actor_user_id AND z.broker_id=d.broker_id AND z.company_id=?
                      AND z.current_store_org_id=? AND z.current_membership_id>0 AND z.current_mapping_version>0
                      AND z.verified_at_epoch>0 AND z.command_id=r.request_id AND r.registered_company_id=z.company_id
                      AND z.declaration_digest=LOWER(HEX(r.request_hash))
                JOIN listing_signing_draft_day_store_origin g ON g.draft_id=d.draft_id AND g.listing_id=l.id
                      AND g.listing_version=d.listing_version AND g.actor_user_id=d.actor_user_id AND g.broker_id=d.broker_id
                      AND g.company_id=z.company_id AND g.current_store_org_id=z.current_store_org_id
                      AND g.command_id=d.request_id AND g.verified_at_epoch>0
                JOIN listing_hr_scope_admission da ON da.kind='DRAFT' AND CAST(da.entry_id AS BINARY)=CAST(d.draft_id AS BINARY)
                      AND da.company_id=z.company_id AND da.actor_id=d.actor_user_id AND da.original_store=z.current_store_org_id
                JOIN listing_transfer_completion c ON c.listing_id=l.id AND c.signing_id=r.signing_id
                      AND c.approval_id=a.approval_id AND c.hold_id=h.hold_id AND c.signing_revision=r.registration_revision
                      AND c.actor_user_id<>r.actor_user_id
                JOIN listing_transfer_submission s ON s.submission_id=c.submission_id AND s.signing_id=r.signing_id AND s.listing_id=l.id
                      AND s.approval_id=a.approval_id AND s.hold_id=h.hold_id AND s.signing_revision=r.registration_revision
                      AND s.evidence_revision=1 AND s.evidence_revision=c.evidence_revision AND s.content_digest=c.content_digest
                      AND s.reported_transfer_ms=c.transferred_ms AND s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id
                JOIN listing_transfer_first_day_store_origin fo ON fo.submission_id=s.submission_id AND fo.listing_id=l.id
                      AND fo.signing_id=r.signing_id AND fo.approval_id=a.approval_id AND fo.hold_id=h.hold_id
                      AND fo.signing_revision=s.signing_revision AND fo.evidence_revision=s.evidence_revision
                      AND fo.material_digest=LOWER(HEX(s.content_digest)) AND fo.company_id=z.company_id
                      AND fo.actor_user_id=s.actor_user_id AND fo.broker_id=s.broker_id AND fo.current_store_org_id=z.current_store_org_id
                      AND fo.current_membership_id>0 AND fo.current_mapping_version>0 AND fo.verified_at_epoch>0 AND fo.command_id=s.request_id
                JOIN listing_hr_scope_admission ta ON ta.kind='TRANSFER' AND CAST(ta.entry_id AS BINARY)=CAST(s.submission_id AS BINARY)
                      AND ta.company_id=z.company_id AND ta.actor_id=s.actor_user_id AND ta.original_store=z.current_store_org_id
                WHERE l.id=? AND l.owner_user_id=? AND l.deleted=0 AND l.status IN ('ON_SALE','SOLD')
                   AND l.version>=a.listing_version AND s.submitted_ms>=a.approved_ms
                   AND c.confirmed_ms>=s.submitted_ms AND c.confirmed_ms>=c.transferred_ms
                   AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission x WHERE x.signing_id=r.signing_id AND x.evidence_revision>s.evidence_revision)
                   AND NOT EXISTS(SELECT 1 FROM listing_transfer_return x WHERE x.signing_id=r.signing_id AND x.submission_id=s.submission_id)
                   AND NOT EXISTS(SELECT 1 FROM listing_transfer_termination x WHERE x.signing_id=r.signing_id)
                   AND NOT EXISTS(SELECT 1 FROM listing_signing_cancellation x WHERE x.signing_id=r.signing_id)
                   AND NOT EXISTS(SELECT 1 FROM listing_signing_collaboration_registration x WHERE x.signing_id=r.signing_id)
                   -- 已作法定中央提交后的恢复才读不可变历史，不把原交易恢复有效。
                   AND (? OR NOT EXISTS(SELECT 1 FROM listing_transfer_void_confirmation x WHERE x.completion_id=c.completion_id))
                LIMIT 2
                """,(r,n)->new Completion(r.getLong(1),r.getLong(2),r.getString(3),r.getLong(4),r.getString(5),r.getString(6),
                        r.getLong(7),r.getLong(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12)),company,store,id,actor,committed);
            if(rows.size()!=1)throw unknown();
            var row=rows.get(0);
            if(!ListingHrEffectMembership.hash(row.content())||!ListingHrEffectMembership.hash(row.sign())||!ListingHrEffectMembership.hash(row.transfer()))throw unknown();
            var original=property.completedOriginalFirst(t,row.listing(),row.saleVersion(),row.broker(),actor);
            var basis=ListingCompletedTransferBasis.of(row.listing(),row.version(),row.id(),row.transferred());
            var pointer=HrHandoffStoreDraftJoin.completedListingPointer(t,row.listing(),row.version(),basis);
            String version=sourceVersion(pointer,row,original);
            if(prior!=null){
                var priorVersion=sourceVersion(prior.sourceRef(),row,original);
                var previous=parentEffect(prior);
                if(previous!=null)priorVersion=HrHandoffCompletionEvidence.digest(priorVersion+"\n"+previous);
                if(!priorVersion.equals(prior.sourceVersion()))throw unknown();
                version=HrHandoffCompletionEvidence.digest(version+"\n"+prior.effect());
            }
            return new Closed(row.listing(),row.draft(),row.submission(),original.get(0),row.status(),new Item(pointer,version),prior,actor,row.broker());
    }
    private static String sourceVersion(String pointer,Completion row,List<String> original){
        return HrHandoffCompletionEvidence.digest(String.join("\n","hr-listing-completed-trade-source:v1",pointer,
                row.content(),row.sign(),row.transfer(),String.join("\n",original)));
    }
    private long originalActor(long home,long company,long store){
        var rows=jdbc.queryForList("""
            SELECT l.owner_user_id FROM listing_info l JOIN listing_registration_day_store_origin o
              ON o.listing_id=l.id AND o.actor_user_id=l.owner_user_id AND o.broker_id=l.broker_id AND o.listing_version=0
             AND o.current_membership_id>0 AND o.current_mapping_version>0 AND o.verified_at_epoch>0 AND CHAR_LENGTH(o.receipt_digest)=64
             WHERE l.id=? AND o.company_id=? AND o.current_store_org_id=?
            """,Long.class,home,company,store);
        if(rows.size()!=1||rows.get(0)<1)throw unknown();return rows.get(0);
    }
    private static final String PRIOR_SELECT="""
            SELECT h.listing_id,h.local_ref,h.case_ref,h.version_no,h.target_digest,h.source_ref,h.source_version,h.prepared_id,h.effect_id,
                   d.recipient_broker,d.effect_digest
              FROM listing_hr_completed_trade_receipt h JOIN listing_hr_vacant_receipt d
                ON d.case_ref=h.case_ref AND d.version_no=h.version_no AND d.binding_digest=h.target_digest
            """;
    private Prior prior(java.sql.ResultSet r,int n)throws java.sql.SQLException{
        var p=new Prior(r.getLong(1),UUID.fromString(r.getString(2)),UUID.fromString(r.getString(3)),r.getLong(4),r.getString(5),r.getString(6),
            r.getString(7),r.getString(8),r.getString(9),r.getLong(10),r.getString(11));
        if(p.listing()<1||p.version()<1||p.broker()<1||!java.util.stream.Stream.of(p.target(),p.sourceRef(),p.sourceVersion(),p.prepared(),p.effect(),p.aggregate())
                .allMatch(ListingHrEffectMembership::hash))throw unknown();
        var id=UUID.nameUUIDFromBytes((p.target()+"\n"+p.listing()+"\n"+p.sourceRef()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var aggregate=new ListingHrEffectMembership(jdbc).require(p.caseRef(),p.version(),p.target(),
                new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.TRADE_COMPLETION_EVIDENCE,p.listing(),p.local(),p.effect()));
        if(!p.local().equals(id)||!p.aggregate().equals(aggregate))throw unknown();
        return p;
    }
    private List<Prior> leafReceiptCandidates(Target t,List<Long> selected){
        String selectedFilter=selected==null?"":" AND h.listing_id IN ("+String.join(",",Collections.nCopies(selected.size(),"?"))+")";
        Object[] args=selected==null?new Object[0]:selected.toArray();
        // 每个前件只允许一个已生效后件。遗漏物理域收据、未知项、过多项都不能视为无待办。
        var broken=jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM listing_hr_completed_trade_receipt h WHERE h.effect_id IS NOT NULL
              AND NOT EXISTS(SELECT 1 FROM listing_hr_vacant_receipt d WHERE d.case_ref=h.case_ref AND d.version_no=h.version_no
                 AND d.binding_digest=h.target_digest AND d.effect_digest IS NOT NULL)
            """+selectedFilter+")",Boolean.class,args);
        if(!Boolean.FALSE.equals(broken))throw unknown();
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,PRIOR_SELECT+"""
            WHERE h.effect_id IS NOT NULL AND d.effect_digest IS NOT NULL
             AND NOT EXISTS(SELECT 1 FROM listing_hr_successor_handler s WHERE s.member_kind='TRADE_COMPLETION_EVIDENCE'
                AND s.previous_effect=h.effect_id AND s.effect_id IS NOT NULL)
            """+selectedFilter+" ORDER BY h.listing_id,h.case_ref /* HR_PAGE */",this::prior,args);
        return rows;
    }
    private boolean applies(Target t,Prior p){
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,p.caseRef(),p.version(),p.target(),p.aggregate(),
                clock.instant(),listing.id(),key);
        var probe=HrHandoffEffectiveVisibilityRpc.SuccessorQuery.sign(q,t.source(),t.originalStore(),p.broker(),
                Family.LISTING_APPOINTMENTS_AND_OTHER_WORK,new Item(p.sourceRef(),p.sourceVersion()),key);
        var result=central.checkSuccessor(probe);if(result==null)throw unknown();
        result.verifySuccessor(probe,marketing,clock.instant());
        return result.applies();
    }
    private String parentEffect(Prior p){
        var rows=jdbc.queryForList("""
            SELECT previous_effect FROM listing_hr_successor_handler WHERE member_kind='TRADE_COMPLETION_EVIDENCE'
               AND member_id=? AND listing_id=? AND case_ref=? AND version_no=? AND target_digest=?
               AND effect_id=? AND source_digest=?
            """,String.class,p.local().toString(),p.listing(),p.caseRef().toString(),p.version(),p.target(),p.effect(),p.sourceVersion());
        if(rows.size()>1)throw unknown();return rows.isEmpty()?null:rows.get(0);
    }
    Closed effectiveClosed(Target t,long home){
        var rows=jdbc.query(PRIOR_SELECT+" WHERE h.case_ref=? AND h.version_no=? AND h.target_digest=? AND h.listing_id=?",
                this::prior,t.source().caseRef().toString(),t.version(),t.binding(),home);
        if(rows.size()!=1)throw unknown();var own=rows.get(0);
        // 历史回执仍在；业务来源读取不得借已被后案替换的旧责任。
        if(Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM listing_hr_successor_handler WHERE member_kind='TRADE_COMPLETION_EVIDENCE'
                    AND previous_effect=? AND effect_id IS NOT NULL)
            """,Boolean.class,own.effect())))throw unknown();
        var parent=parentEffect(own);Prior old=null;
        if(parent!=null){
            var prev=jdbc.query(PRIOR_SELECT+" WHERE h.effect_id=?",this::prior,parent);
            if(prev.size()!=1||!applies(t,prev.get(0)))throw unknown();old=prev.get(0);
        }
        var result=verifyOriginal(t,home,old==null?t.source().outgoing():originalActor(home,t.source().company(),t.originalStore()),false,old);
        if(!result.item().opaqueRef().equals(own.sourceRef())||!result.item().versionDigest().equals(own.sourceVersion()))throw unknown();
        return result;
    }
    private record Stage(String item,String version,String target,String prepare,String effect) { }
    private java.util.UUID local(Target t,Closed c){
        return java.util.UUID.nameUUIDFromBytes((t.binding()+"\n"+c.listing()+"\n"+c.item().opaqueRef())
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }
    private List<Stage> stage(Target t,Closed c,boolean lock){
        return jdbc.query("""
            SELECT source_ref,source_version,target_digest,prepared_id,effect_id FROM listing_hr_completed_trade_receipt
             WHERE local_ref=? AND listing_id=? AND case_ref=? AND version_no=?
            """+(lock?" FOR UPDATE":""),(r,n)->new Stage(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)),
                local(t,c).toString(),c.listing(),t.source().caseRef().toString(),t.version());
    }
    ListingHrEffectMembership.Member step(HrHandoffListingVacantRpc.Order order,Closed c,String prior){
        return stepPage(order.target(),order.effect(),order.activation(),order.approved(),order.source(),order.review().recipientBroker(),c,prior);
    }
    ListingHrEffectMembership.Member stepPage(Target t,Effect mode,UserSeal activation,String approved,String source,long broker,Closed c,String prior){
        ListingHrEffectMembership.writable();
        if((mode==Effect.EFFECTIVE)!=(activation!=null))throw unknown();
        var id=local(t,c);var kind=ListingHrEffectMembership.Kind.TRADE_COMPLETION_EVIDENCE;
        if(!jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",Long.class,c.listing()).equals(List.of(c.listing())))throw unknown();
        if(c.predecessor()!=null){
            var exact=verifyOriginal(t,c.listing(),c.author(),mode==Effect.EFFECTIVE,c.predecessor());
            if(!c.equals(exact)||!applies(t,c.predecessor()))throw unknown();
        }
        var rows=stage(t,c,true);
        String prep=HrHandoffCompletionEvidence.digest("listing-hr-completed-trade-prepare:v1\n"+t.binding()+"\n"+approved+"\n"
                +source+"\n"+c.item().opaqueRef()+"\n"+c.item().versionDigest());
        if(rows.size()>1||!rows.isEmpty()&&!same(t,c,rows.get(0),prep))throw unknown();
        if(mode==Effect.PREPARED_NO_EFFECT){
            if(!rows.isEmpty()&&rows.get(0).effect()!=null)throw unknown();
            if(rows.isEmpty()&&jdbc.update("""
               INSERT INTO listing_hr_completed_trade_receipt(local_ref,listing_id,case_ref,version_no,target_digest,source_ref,source_version,prepared_id)
               VALUES(?,?,?,?,?,?,?,?)
               """,id.toString(),c.listing(),t.source().caseRef().toString(),t.version(),t.binding(),c.item().opaqueRef(),c.item().versionDigest(),prep)!=1)
                throw unknown();
            if(c.predecessor()!=null)stageSuccessor(t,c,id,prep,null,broker);
            return new ListingHrEffectMembership.Member(kind,c.listing(),id,prep);
        }
        if(rows.size()!=1||prior==null||!prior.equals(new ListingHrEffectMembership(jdbc).requirePrepared(t.source().caseRef(),t.version(),
                t.binding(),new ListingHrEffectMembership.Member(kind,c.listing(),id,prep))))throw unknown();
        String effect=HrHandoffCompletionEvidence.digest("listing-hr-completed-trade-effect:v1\n"+prep+"\n"+
                activation.request()+"\n"+activation.previousStep());
        var old=rows.get(0);
        if(old.effect()!=null&&!effect.equals(old.effect()))throw unknown();
        if(old.effect()==null&&jdbc.update("""
            UPDATE listing_hr_completed_trade_receipt SET effect_id=? WHERE local_ref=? AND target_digest=? AND prepared_id=? AND effect_id IS NULL
            """,effect,id.toString(),t.binding(),prep)!=1)throw unknown();
        if(c.predecessor()!=null)stageSuccessor(t,c,id,prep,effect,activation.recipientBroker());
        return new ListingHrEffectMembership.Member(kind,c.listing(),id,effect);
    }
    private record Pending(UUID ref,long version,String target,UUID item,String source,String prepared,String effect,long receiver,long broker) {}
    private void stageSuccessor(Target t,Closed c,UUID id,String prep,String effect,long receiverBroker){
        var previous=c.predecessor();if(previous==null||receiverBroker<1||receiverBroker==previous.broker())throw unknown();
        var rows=jdbc.query("""
            SELECT case_ref,version_no,target_digest,member_id,source_digest,prepared_id,effect_id,next_actor,next_broker
              FROM listing_hr_successor_handler WHERE member_kind='TRADE_COMPLETION_EVIDENCE' AND stable_id=?
                AND previous_effect=? FOR UPDATE
            """,(r,n)->new Pending(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),UUID.fromString(r.getString(4)),
                r.getString(5),r.getString(6),r.getString(7),r.getLong(8),r.getLong(9)),Long.toString(c.listing()),previous.effect());
        if(rows.size()>1)throw unknown();
        var expected=new Pending(t.source().caseRef(),t.version(),t.binding(),id,c.item().versionDigest(),prep,null,t.source().receiver(),receiverBroker);
        var current=rows.isEmpty()?null:rows.get(0);
        if(current!=null&&!current.ref().equals(expected.ref())||current!=null&&current.version()!=expected.version()){
            if(effect!=null||current.effect()!=null)throw unknown();
            // 同笔旧准备仅凭中央明确释放才可弃置；不可清理有实际效果的老案。
            var member=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.TRADE_COMPLETION_EVIDENCE,c.listing(),current.item(),current.prepared());
            var aggregate=new ListingHrEffectMembership(jdbc).requirePrepared(current.ref(),current.version(),current.target(),member);
            var query=HrHandoffEffectiveVisibilityRpc.Query.sign(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,Domain.LISTING,
                    current.ref(),current.version(),current.target(),aggregate,clock.instant(),listing.id(),key);
            var signed=central.check(query);if(signed==null)throw unknown();signed.verify(query,marketing,clock.instant());
            if(jdbc.update("""
                DELETE FROM listing_hr_successor_handler WHERE member_kind='TRADE_COMPLETION_EVIDENCE' AND stable_id=?
                   AND case_ref=? AND version_no=? AND target_digest=? AND prepared_id=? AND effect_id IS NULL
                """,Long.toString(c.listing()),current.ref().toString(),current.version(),current.target(),current.prepared())!=1)throw unknown();
            if(jdbc.update("""
                DELETE FROM listing_hr_completed_trade_receipt WHERE local_ref=? AND case_ref=? AND version_no=?
                  AND target_digest=? AND prepared_id=? AND effect_id IS NULL
                """,current.item().toString(),current.ref().toString(),current.version(),current.target(),current.prepared())!=1)throw unknown();
            current=null;
        }
        if(current!=null&&!expected.equals(current))throw unknown();
        if(effect==null){
            if(current==null&&jdbc.update("""
                INSERT INTO listing_hr_successor_handler(member_kind,stable_id,case_ref,version_no,target_digest,member_id,listing_id,
                  original_actor,original_broker,original_store,previous_effect,previous_actor,previous_broker,next_actor,next_broker,source_digest,prepared_id)
                VALUES('TRADE_COMPLETION_EVIDENCE',?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,Long.toString(c.listing()),expected.ref().toString(),expected.version(),expected.target(),id.toString(),c.listing(),
                c.author(),c.originalBroker(),t.originalStore(),previous.effect(),t.source().outgoing(),previous.broker(),
                t.source().receiver(),receiverBroker,c.item().versionDigest(),prep)!=1)throw unknown();
            return;
        }
        if(current==null||jdbc.update("""
            UPDATE listing_hr_successor_handler SET effect_id=? WHERE member_kind='TRADE_COMPLETION_EVIDENCE' AND stable_id=?
              AND case_ref=? AND version_no=? AND target_digest=? AND previous_effect=? AND prepared_id=? AND effect_id IS NULL
            """,effect,Long.toString(c.listing()),t.source().caseRef().toString(),t.version(),t.binding(),previous.effect(),prep)!=1)throw unknown();
    }
    void requireEffective(Target t,Closed c,String domain){
        var rows=stage(t,c,false);
        if(rows.size()!=1)throw unknown();var row=rows.get(0);
        if(!same(t,c,row,row.prepare())||!ListingHrEffectMembership.hash(row.effect()))throw unknown();
        var key=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.TRADE_COMPLETION_EVIDENCE,c.listing(),local(t,c),row.effect());
        if(!domain.equals(new ListingHrEffectMembership(jdbc).require(t.source().caseRef(),t.version(),t.binding(),key)))throw unknown();
    }
    private static boolean same(Target t,Closed c,Stage row,String prep){
        return t.binding().equals(row.target())&&c.item().opaqueRef().equals(row.item())
                &&c.item().versionDigest().equals(row.version())&&ListingHrEffectMembership.hash(prep)&&prep.equals(row.prepare());
    }
    private static AuthzException unknown(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
