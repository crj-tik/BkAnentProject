package com.bkanent.listing.service;

import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.sales.SalesReportFacts;
import com.bkanent.common.sales.SalesReportFacts.Fact;
import com.bkanent.common.sales.SalesReportFacts.Side;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;

/** 只读经营真源：精确原签约及办结/作废的同一库快照，不读取私人原件或现时房源归属。 */
@Service
public final class ListingSalesFactsService {
    private static final ZoneId BEIJING=ZoneId.of("Asia/Shanghai");
    private static final String UNKNOWN="SOURCE_UNKNOWN", NOT_COMPLETED="NOT_COMPLETED";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;
    private final TransactionTemplate registration;
    private final ListingCommissionTerms terms;

    public ListingSalesFactsService(JdbcTemplate jdbc,PlatformTransactionManager manager,ListingCommissionTerms terms) {
        this.jdbc=jdbc;this.terms=terms;
        snapshot=new TransactionTemplate(manager);
        snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setReadOnly(true);
        registration=new TransactionTemplate(manager);registration.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        registration.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    private record Registration(String signing,long listing,String draft,String hold,long company,long registrar,long draftActor,long draftBroker,
            String status,long revision,long factsRevision,Long signedAt,BigDecimal price,long submittedAt,byte[] declarationHash,
            String approval,Long approvalRevision,Long approvalFacts,Long approvedAt,
            String completion,Long transferredAt,Long confirmedAt,boolean completionExact,
            String cancellation,Long cancelledAt,boolean cancellationExact,
            String termination,Long terminatedAt,boolean terminationExact,
            String voidRef,Long voidAt,boolean voidExact,
            Long singleActor,Long singleBroker,Long singleStoreOrg,Long singleStoreBusiness,String singleDeclaration,
            String singleReceipt,Long singleVerified,Long singleMembership,Long singleMapping,
            Long dualBuyer,Long dualBuyerBroker,Long dualSeller,Long dualSellerBroker) {}
    private static final String ACTUAL_SIGNED="CASE WHEN v.event_id IS NULL THEN r.signed_at_ms ELSE v.signed_at_ms END";
    private static final String SELECT="""
        SELECT r.signing_id,d.listing_id,d.draft_id,r.initial_hold_id,r.registered_company_id,r.actor_user_id,d.actor_user_id,d.broker_id,
               r.status,r.registration_revision,COALESCE(v.revision_after,1),
               CASE WHEN v.event_id IS NULL THEN r.signed_at_ms ELSE v.signed_at_ms END,
               CASE WHEN v.event_id IS NULL THEN r.declared_price_yuan ELSE v.declared_price_yuan END,
               CASE WHEN v.event_id IS NULL THEN r.registered_ms ELSE v.recorded_ms END,r.request_hash,
               a.approval_id,a.revision_after,a.facts_revision,a.approved_ms,
               c.completion_id,c.transferred_ms,c.confirmed_ms,
               CASE WHEN c.completion_id IS NOT NULL AND a.approval_id=c.approval_id AND c.listing_id=d.listing_id
                 AND c.hold_id=r.initial_hold_id AND c.signing_revision=a.revision_after AND a.facts_revision=COALESCE(v.revision_after,1)
                 AND c.evidence_revision>0 AND c.transferred_ms>0 AND c.confirmed_ms>=c.transferred_ms
                 AND s.submission_id=c.submission_id AND s.listing_id=c.listing_id AND s.signing_id=c.signing_id
                 AND s.approval_id=c.approval_id AND s.hold_id=c.hold_id AND s.signing_revision=c.signing_revision
                 AND s.evidence_revision=c.evidence_revision AND s.content_digest=c.content_digest AND s.reported_transfer_ms=c.transferred_ms
                 AND s.submitted_ms>=a.approved_ms AND c.confirmed_ms>=s.submitted_ms AND c.actor_user_id<>r.actor_user_id
                 AND c.actor_user_id<>s.actor_user_id
                 AND NOT EXISTS(SELECT 1 FROM listing_transfer_return rt WHERE rt.submission_id=c.submission_id)
                 AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission newer WHERE newer.signing_id=c.signing_id AND newer.evidence_revision>c.evidence_revision)
                 THEN TRUE ELSE FALSE END,
               k.cancellation_id,k.cancelled_ms,
               CASE WHEN k.cancellation_id IS NOT NULL AND k.listing_id=d.listing_id AND k.released_hold_id=r.initial_hold_id
                 AND k.revision_after=k.revision_before+1 AND k.revision_after=r.registration_revision
                 AND k.cancelled_ms>=r.registered_ms THEN TRUE ELSE FALSE END,
               t.termination_id,t.terminated_ms,
               CASE WHEN t.termination_id IS NOT NULL AND t.listing_id=d.listing_id AND t.released_hold_id=r.initial_hold_id
                 AND t.approval_id=a.approval_id AND t.revision_before=a.revision_after AND t.revision_after=t.revision_before+1
                 AND t.revision_after=r.registration_revision AND t.terminated_ms>=a.approved_ms THEN TRUE ELSE FALSE END,
               f.confirmation_id,f.confirmed_ms,
               CASE WHEN f.confirmation_id IS NOT NULL AND p.proposal_id=f.proposal_id AND p.completion_id=f.completion_id
                 AND p.proposer_user_id=f.proposer_user_id AND f.proposer_user_id>0 AND f.reviewer_user_id>0
                 AND f.reviewer_user_id<>f.proposer_user_id AND f.confirmed_ms>=p.proposed_ms AND f.confirmed_ms>=c.confirmed_ms
                 THEN TRUE ELSE FALSE END,
               z.actor_user_id,z.broker_id,z.attributed_store_org_id,z.attributed_store_business_id,z.declaration_digest,
               z.receipt_digest,z.verified_at_epoch,z.attributed_membership_id,z.attributed_mapping_version,
               co.buyer_user_id,co.buyer_broker_id,co.seller_user_id,co.seller_broker_id
          FROM listing_signing_registration r
          JOIN listing_signing_draft d ON d.draft_id=r.draft_id
          LEFT JOIN listing_signing_revision v ON v.signing_id=r.signing_id AND v.listing_id=d.listing_id
             AND v.hold_id=r.initial_hold_id AND v.action='RESUBMIT' AND v.revision_after=(
               SELECT MAX(x.revision_after) FROM listing_signing_revision x WHERE x.signing_id=r.signing_id
               AND x.listing_id=d.listing_id AND x.hold_id=r.initial_hold_id AND x.action='RESUBMIT' AND x.revision_after<=r.registration_revision)
          LEFT JOIN listing_signing_approval a ON a.signing_id=r.signing_id AND a.listing_id=d.listing_id AND a.hold_id=r.initial_hold_id
          LEFT JOIN listing_transfer_completion c ON c.signing_id=r.signing_id
          LEFT JOIN listing_transfer_submission s ON s.submission_id=c.submission_id
          LEFT JOIN listing_signing_cancellation k ON k.signing_id=r.signing_id
          LEFT JOIN listing_transfer_termination t ON t.signing_id=r.signing_id
          LEFT JOIN listing_transfer_void_confirmation f ON f.completion_id=c.completion_id
          LEFT JOIN listing_transfer_void_request p ON p.proposal_id=f.proposal_id
          LEFT JOIN listing_signing_collaboration_registration cr ON cr.signing_id=r.signing_id
          LEFT JOIN listing_signing_collaboration co ON co.collaboration_id=cr.collaboration_id AND cr.collaboration_version=1
               AND co.listing_id=d.listing_id AND co.company_id=r.registered_company_id
               AND co.seller_user_id=d.actor_user_id AND co.seller_broker_id=d.broker_id AND co.seller_profile_id=d.seller_profile_id
          LEFT JOIN listing_signing_single_submission_day_store_origin z ON cr.collaboration_id IS NULL
               AND z.signing_id=r.signing_id AND z.draft_id=d.draft_id AND z.hold_id=r.initial_hold_id
               AND z.listing_id=d.listing_id AND z.actor_user_id=r.actor_user_id AND z.company_id=r.registered_company_id
               AND z.command_id=r.request_id
         WHERE r.registered_company_id=?
        """;
    private static Registration row(java.sql.ResultSet r,int n)throws java.sql.SQLException{
        return new Registration(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getLong(5),
                r.getLong(6),r.getLong(7),r.getLong(8),r.getString(9),r.getLong(10),r.getLong(11),r.getObject(12,Long.class),
                r.getBigDecimal(13),r.getLong(14),r.getBytes(15),r.getString(16),r.getObject(17,Long.class),
                r.getObject(18,Long.class),r.getObject(19,Long.class),r.getString(20),r.getObject(21,Long.class),r.getObject(22,Long.class),
                r.getBoolean(23),r.getString(24),r.getObject(25,Long.class),r.getBoolean(26),r.getString(27),r.getObject(28,Long.class),r.getBoolean(29),
                r.getString(30),r.getObject(31,Long.class),r.getBoolean(32),
                r.getObject(33,Long.class),r.getObject(34,Long.class),r.getObject(35,Long.class),r.getObject(36,Long.class),
                r.getString(37),r.getString(38),r.getObject(39,Long.class),r.getObject(40,Long.class),r.getObject(41,Long.class),
                r.getObject(42,Long.class),r.getObject(43,Long.class),r.getObject(44,Long.class),r.getObject(45,Long.class));
    }
    private record Period(long start,long end){
        boolean includes(Long millis){return millis!=null&&millis>=start&&millis<end;}
        boolean unknownTime(Long millis){return millis==null||millis<=0;}
    }
    private static Period period(String month) {
        try{var m=YearMonth.parse(month);return new Period(m.atDay(1).atStartOfDay(BEIJING).toInstant().toEpochMilli(),
                m.plusMonths(1).atDay(1).atStartOfDay(BEIJING).toInstant().toEpochMilli());}
        catch(java.time.DateTimeException bad){throw new RagException(RagErrorCode.INVALID_ARGUMENT);}
    }
    // 保存业务范围而非用户凭证；后台只能读取已登记的不可变范围。
    private record Scope(SalesReportScopeReceipt.Target target,long actor,long company,Long storeOrg,Long storeBusiness,
                         List<SalesReportScopeReceipt.Member> members,String key,String binding) {
        static Scope initial(SalesReportScopeReceipt s){return new Scope(s.target(),s.target().scope()==SalesReportScopeReceipt.Scope.PERSONAL?s.actor():0,
                s.company(),s.storeOrg(),s.storeBusiness(),s.members(),SalesReportFacts.scopeKey(s),s.digest());}
    }
    public SalesReportFacts.Reply read(SalesReportScopeReceipt scope){return snapshot.execute(st->query(Scope.initial(scope)));}
    /** 复盘仅复用现行原月只读查询；不注册自动复核投影、不借用用户销售短票。 */
    public SalesReportFacts.Reply readReviewSource(com.bkanent.common.authz.ReviewListingSourceScope.Receipt receipt){
        var target=new SalesReportScopeReceipt.Target(receipt.target().month(),SalesReportScopeReceipt.Scope.STORE);
        String key=SalesReportFacts.scopeKey(target.scope(),receipt.company(),receipt.actor(),receipt.storeOrg(),receipt.storeBusiness(),List.of());
        var scope=new Scope(target,0,receipt.company(),receipt.storeOrg(),receipt.storeBusiness(),List.of(),key,receipt.digest());
        return snapshot.execute(st->query(scope));
    }

    public SalesReportFacts.Reply registerRead(SalesReportScopeReceipt receipt,Runnable verify){
        var scope=Scope.initial(receipt);
        if(scope.target().scope()==SalesReportScopeReceipt.Scope.RANKING_STORE)return snapshot.execute(st->{var r=query(scope);verify.run();return r;});
        return registration.execute(st->{
            var ref=UUID.randomUUID().toString();
            var result=query(scope);
            verify.run();
            jdbc.update("""
                INSERT INTO listing_sales_report_projection(projection_ref,scope_key,performance_month,scope_kind,company_id,owner_actor,store_org,store_business,registered_ms)
                VALUES(?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE projection_ref=projection_ref
                """,ref,scope.key(),scope.target().month(),scope.target().scope().name(),scope.company(),scope.actor(),scope.storeOrg(),scope.storeBusiness(),System.currentTimeMillis());
            var stored=jdbc.queryForObject("SELECT projection_ref FROM listing_sales_report_projection WHERE scope_key=? AND performance_month=? FOR UPDATE",String.class,scope.key(),scope.target().month());
            verify.run();
            return result.registered(stored);
        });
    }
    public SalesReportFacts.Reply refreshRegistered(String ref,String binding,Runnable verify){
        return snapshot.execute(st->{
            var rows=jdbc.query("""
                SELECT scope_key,performance_month,scope_kind,company_id,owner_actor,store_org,store_business
                FROM listing_sales_report_projection WHERE projection_ref=?
                """,(rs,n)->new Scope(new SalesReportScopeReceipt.Target(rs.getString(2),SalesReportScopeReceipt.Scope.valueOf(rs.getString(3))),
                   rs.getLong(5),rs.getLong(4),rs.getObject(6,Long.class),rs.getObject(7,Long.class),List.of(),rs.getString(1),binding),ref);
            if(rows.size()!=1)throw new RagException(RagErrorCode.FORBIDDEN);
            var scope=rows.get(0);
            if(scope.target().scope()==SalesReportScopeReceipt.Scope.RANKING_STORE||!scope.key().equals(SalesReportFacts.scopeKey(scope.target().scope(),scope.company(),scope.actor(),scope.storeOrg(),scope.storeBusiness(),scope.members())))throw inconsistent();
            var result=query(scope).registered(ref);verify.run();return result;
        });
    }
    private SalesReportFacts.Reply query(Scope scope){
        var month=scope.target().month();var p=period(month);
            var args=new ArrayList<Object>(List.of(scope.company(),p.start(),p.end(),p.start(),p.end()));
            String filter=" AND (("+ACTUAL_SIGNED+">=? AND "+ACTUAL_SIGNED+"<?)"
                    +" OR (c.transferred_ms>=? AND c.transferred_ms<?) OR "+ACTUAL_SIGNED+" IS NULL OR "+ACTUAL_SIGNED+"<=0"
                    +" OR (c.completion_id IS NOT NULL AND c.transferred_ms<=0))";
            switch(scope.target().scope()) {
                case PERSONAL -> {
                    filter+="""
                        AND (EXISTS(SELECT 1 FROM listing_commission_terms q WHERE q.signing_id=r.signing_id
                            AND (q.buyer_actor=? OR q.seller_actor=?))
                           OR (r.actor_user_id=? AND d.actor_user_id=r.actor_user_id) OR z.actor_user_id=?
                           OR co.buyer_user_id=? OR co.seller_user_id=?)
                        """;
                    for(int i=0;i<6;i++)args.add(scope.actor());
                }
                case STORE,RANKING_STORE -> {
                    filter+="""
                        AND (EXISTS(SELECT 1 FROM listing_commission_terms q WHERE q.signing_id=r.signing_id
                          AND ((q.buyer_store_org=? AND q.buyer_store_business=?) OR (q.seller_store_org=? AND q.seller_store_business=?)))
                          OR NOT EXISTS(SELECT 1 FROM listing_commission_terms q WHERE q.signing_id=r.signing_id))
                        """;
                    args.addAll(List.of(scope.storeOrg(),scope.storeBusiness(),scope.storeOrg(),scope.storeBusiness()));
                }
                case COMPANY -> { }
            }
            args.add(SalesReportFacts.MAX_FACTS+1);
            var rows=jdbc.query(SELECT+filter+" ORDER BY r.signing_id LIMIT ?",ListingSalesFactsService::row,args.toArray());
            if(rows.size()>SalesReportFacts.MAX_FACTS)throw new RagException(RagErrorCode.RESOURCE_SCOPE_TOO_LARGE);
            if(rows.stream().map(Registration::signing).distinct().count()!=rows.size())throw inconsistent();
            var facts=new ArrayList<Fact>();var reasons=new TreeSet<String>();
            unresolvedCompanyCoverage(scope,p,reasons);
            for(var r:rows){
                if(r.company()!=scope.company())throw inconsistent();
                var fact=project(scope,r,p,reasons);
                if(fact!=null)facts.add(fact);
            }
            return SalesReportFacts.complete(month,scope.key(),scope.binding(),facts,System.currentTimeMillis(),List.copyOf(reasons));
    }

    /** 未绑定历史公司的旧单不暴露明细；仅标明对应月份指标无法证明完整。 */
    private void unresolvedCompanyCoverage(Scope scope,Period period,Set<String> reasons) {
        String from="""
                FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                LEFT JOIN listing_signing_revision v ON v.signing_id=r.signing_id AND v.listing_id=d.listing_id
                   AND v.hold_id=r.initial_hold_id AND v.action='RESUBMIT' AND v.revision_after=(
                     SELECT MAX(x.revision_after) FROM listing_signing_revision x WHERE x.signing_id=r.signing_id
                     AND x.listing_id=d.listing_id AND x.hold_id=r.initial_hold_id AND x.action='RESUBMIT'
                     AND x.revision_after<=r.registration_revision)
                LEFT JOIN listing_transfer_completion c ON c.signing_id=r.signing_id
                WHERE r.registered_company_id IS NULL
                """;
        var signingArgs=new ArrayList<Object>(List.of(period.start(),period.end()));
        var completionArgs=new ArrayList<Object>(List.of(period.start(),period.end()));
        String personal="";
        if(scope.target().scope()==SalesReportScopeReceipt.Scope.PERSONAL){
            personal=" AND r.actor_user_id=? AND d.actor_user_id=r.actor_user_id";
            signingArgs.add(scope.actor());completionArgs.add(scope.actor());
        }
        boolean signing=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 "+from+" AND (("+ACTUAL_SIGNED+">=? AND "+ACTUAL_SIGNED+
                "<?) OR "+ACTUAL_SIGNED+" IS NULL OR "+ACTUAL_SIGNED+"<=0)"+personal+")",Boolean.class,signingArgs.toArray()));
        boolean completion=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 "+from+
                " AND c.completion_id IS NOT NULL AND ((c.transferred_ms>=? AND c.transferred_ms<?) OR c.transferred_ms<=0)"+
                personal+")",Boolean.class,completionArgs.toArray()));
        if(signing||completion)reasons.add("STORE_ATTRIBUTION_SOURCE_UNKNOWN");
        if(signing){reasons.add("SIGNED_COUNT_SOURCE_UNKNOWN");reasons.add("SIGNED_AMOUNT_SOURCE_UNKNOWN");}
        if(completion){reasons.add("COMPLETED_COUNT_SOURCE_UNKNOWN");reasons.add("CONFIRMED_COMMISSION_SOURCE_UNKNOWN");}
    }

    private record End(String kind,String ref,Long at){}
    private static End end(Registration r){
        int actual=(r.cancellation()!=null?1:0)+(r.termination()!=null?1:0)+(r.voidRef()!=null?1:0);
        if(actual>1)throw inconsistent();
        if(r.cancellation()!=null&&r.cancellationExact()&&"CANCELLED".equals(r.status())&&r.completion()==null)
            return new End("CANCELLED",r.cancellation(),r.cancelledAt());
        if(r.termination()!=null&&r.terminationExact()&&"CANCELLED".equals(r.status())&&r.completion()==null)
            return new End("TERMINATED",r.termination(),r.terminatedAt());
        if(r.voidRef()!=null&&r.voidExact()&&r.completionExact())return new End("VOIDED",r.voidRef(),r.voidAt());
        if(actual!=0||"CANCELLED".equals(r.status()))return new End(UNKNOWN,null,null);
        return new End("NONE",null,null);
    }
    private record Party(String side,Long actor,Long broker,Long storeOrg,Long storeBusiness,boolean known) {}
    private record Attribution(List<Party> parties,boolean complete,Optional<ListingCommissionTerms.Frozen> frozen){}
    private Attribution attribution(Registration r) {
        var frozen=terms.forReportedRegistration(r.listing(),r.signing(),r.hold(),r.company(),r.factsRevision());
        if(frozen.isPresent()){
            var f=frozen.get();
            return new Attribution(List.of(new Party("BUYER",f.buyerActor(),f.buyerBroker(),f.buyerStoreOrg(),f.buyerStoreBusiness(),true),
                    new Party("SELLER",f.sellerActor(),f.sellerBroker(),f.sellerStoreOrg(),f.sellerStoreBusiness(),true)),true,frozen);
        }
        // 历史无冻结费率时只沿原来确切提交身份和日店证。普通单经纪旧登记不凭今天归属猜成双侧。
        if(positive(r.singleActor(),r.singleBroker(),r.singleStoreOrg(),r.singleStoreBusiness(),r.singleVerified(),
                r.singleMembership(),r.singleMapping())&&r.declarationHash()!=null&&r.declarationHash().length==32&&
                HexFormat.of().formatHex(r.declarationHash()).equals(r.singleDeclaration())&&hash(r.singleReceipt())){
            var b=new Party("BUYER",r.singleActor(),r.singleBroker(),r.singleStoreOrg(),r.singleStoreBusiness(),true);
            return new Attribution(List.of(b,new Party("SELLER",b.actor(),b.broker(),b.storeOrg(),b.storeBusiness(),true)),true,frozen);
        }
        if(positive(r.dualBuyer(),r.dualBuyerBroker(),r.dualSeller(),r.dualSellerBroker())) {
            return new Attribution(List.of(new Party("BUYER",r.dualBuyer(),r.dualBuyerBroker(),null,null,false),
                    new Party("SELLER",r.dualSeller(),r.dualSellerBroker(),null,null,false)),false,frozen);
        }
        if(r.registrar()>0&&r.registrar()==r.draftActor()&&r.draftBroker()>0){
            return new Attribution(List.of(new Party(null,r.registrar(),r.draftBroker(),null,null,false)),false,frozen);
        }
        return new Attribution(List.of(),false,frozen);
    }

    /** 事件与报告共用同一个原归属证据读取；不能把当前办理人当历史贡献者。 */
    record EventBasis(long company,Long signedAt,Long previousSignedAt,Long completedAt,List<String> routingKeys){}
    EventBasis eventBasis(String signing,boolean correction,String commissionConfirmation,boolean recovery,String refundConfirmation){
        var companies=jdbc.query("SELECT registered_company_id FROM listing_signing_registration WHERE signing_id=?", (rs,n)->rs.getObject(1,Long.class),signing);
        if(companies.size()!=1)throw inconsistent();
        Long company=companies.get(0);
        if(company==null||company<=0)return null;
        var rows=jdbc.query(SELECT+" AND r.signing_id=?",ListingSalesFactsService::row,company,signing);
        if(rows.size()!=1)throw inconsistent();
        var r=rows.get(0);
        if(recovery&&(r.signedAt()==null||r.signedAt()<=0||r.signedAt()>r.submittedAt()||r.completion()!=null&&!r.completionExact()))throw inconsistent();
        var a=attribution(r);var keys=new TreeSet<String>();
        keys.add(com.bkanent.common.sales.SalesBusinessEvent.companyRoute(company));
        String commissionSide=null;
        if(commissionConfirmation!=null){
            var sides=jdbc.queryForList("""
                SELECT s.fee_side FROM listing_commission_action a JOIN listing_commission_side s ON s.commission_id=a.commission_id
                WHERE a.decision_id=? AND a.kind='COMMISSION_CONFIRMED' AND s.signing_id=? AND s.company_id=?
                AND a.company_id=s.company_id AND a.data_hash=s.data_hash AND a.resulting_version=s.version_no AND s.status='CONFIRMED'
                """,String.class,commissionConfirmation,signing,company);
            if(sides.size()!=1)throw inconsistent();commissionSide=sides.get(0);
        }
        if(refundConfirmation!=null){
            if(commissionConfirmation!=null||correction||recovery||!r.completionExact())throw inconsistent();
            commissionSide=ListingCommissionRefundService.confirmedRefundFeeSide(jdbc,signing,refundConfirmation);
            String exactSide=commissionSide;
            // 确认退款只允许可信原侧路由，禁止缺归属时广播未证实店范围。
            if(!a.complete()||exactSide==null||a.parties().stream().filter(p->exactSide.equals(p.side())&&p.known()).count()!=1)throw inconsistent();
        }
        for(var party:a.parties()){
            if(commissionSide!=null&&!commissionSide.equals(party.side()))continue;
            if(party.actor()!=null&&party.actor()>0)keys.add(com.bkanent.common.sales.SalesBusinessEvent.personalRoute(company,party.actor()));
            if(party.known())keys.add(com.bkanent.common.sales.SalesBusinessEvent.storeRoute(company,party.storeOrg(),party.storeBusiness()));
        }
        if(!a.complete())keys.add(com.bkanent.common.sales.SalesBusinessEvent.allStoresRoute(company));
        Long previous=null;
        if(correction){
            previous=jdbc.queryForObject("""
                SELECT CASE WHEN v.event_id IS NULL THEN r.signed_at_ms ELSE v.signed_at_ms END
                FROM listing_signing_registration r
                LEFT JOIN listing_signing_revision v ON v.signing_id=r.signing_id AND v.hold_id=r.initial_hold_id
                    AND v.action='RESUBMIT' AND v.revision_after=(SELECT MAX(x.revision_after) FROM listing_signing_revision x
                     WHERE x.signing_id=r.signing_id AND x.hold_id=r.initial_hold_id AND x.action='RESUBMIT' AND x.revision_after<?)
                WHERE r.signing_id=?
                """,Long.class,r.factsRevision(),signing);
        }
        return new EventBasis(company,r.signedAt(),previous,r.completionExact()?r.transferredAt():null,List.copyOf(keys));
    }

    private static boolean included(Scope scope,Party party){
        return switch(scope.target().scope()){
            case COMPANY -> true;
            case PERSONAL -> Objects.equals(party.actor(),scope.actor());
            case STORE -> party.known()&&Objects.equals(party.storeOrg(),scope.storeOrg())&&Objects.equals(party.storeBusiness(),scope.storeBusiness());
            case RANKING_STORE -> party.known()&&Objects.equals(party.storeOrg(),scope.storeOrg())&&Objects.equals(party.storeBusiness(),scope.storeBusiness())
                    &&scope.members().stream().anyMatch(m->m.userId()==party.actor()&&m.brokerId()!=null&&m.brokerId()>0);
        };
    }
    private static boolean storeScoped(Scope scope){
        return scope.target().scope()==SalesReportScopeReceipt.Scope.STORE||scope.target().scope()==SalesReportScopeReceipt.Scope.RANKING_STORE;
    }

    private Fact project(Scope scope,Registration r,Period p,Set<String> reasons) {
        if(r.listing()<=0||r.revision()<1||r.factsRevision()<1||r.factsRevision()>r.revision())throw inconsistent();
        var source=attribution(r);
        var visible=source.parties().stream().filter(side->included(scope,side)).toList();
        var end=end(r);boolean voided="VOIDED".equals(end.kind());
        boolean signedRelevant=p.includes(r.signedAt())||p.unknownTime(r.signedAt());
        boolean completedRelevant=r.completion()!=null&&(p.includes(r.transferredAt())||p.unknownTime(r.transferredAt()));
        boolean validStatus=Set.of("PENDING_REVIEW","CORRECTION_REQUIRED","APPROVED","CANCELLED").contains(r.status());
        boolean signedKnown=validStatus&&r.signedAt()!=null&&r.signedAt()>0&&r.signedAt()<=r.submittedAt()&&!UNKNOWN.equals(end.kind());
        boolean amountKnown=r.price()!=null&&r.price().signum()>0&&r.price().scale()<=2;
        boolean completionKnown=r.completion()==null||r.completionExact();
        boolean signedCounted="NONE".equals(end.kind())||UNKNOWN.equals(end.kind());
        if(storeScoped(scope)&&!source.complete()){
            // 不返回可能属于其他门店的旧未知单，仅告诉报告该指标的来源覆盖有缺口。
            reasons.add("STORE_ATTRIBUTION_SOURCE_UNKNOWN");
            if(signedRelevant&&signedCounted){reasons.add("SIGNED_COUNT_SOURCE_UNKNOWN");reasons.add("SIGNED_AMOUNT_SOURCE_UNKNOWN");}
            if(completedRelevant){if(!voided)reasons.add("COMPLETED_COUNT_SOURCE_UNKNOWN");reasons.add("CONFIRMED_COMMISSION_SOURCE_UNKNOWN");}
        }
        if(visible.isEmpty()&&scope.target().scope()!=SalesReportScopeReceipt.Scope.COMPANY)return null;
        if(scope.target().scope()==SalesReportScopeReceipt.Scope.PERSONAL&&visible.stream().anyMatch(x->!x.known()))
            reasons.add("STORE_ATTRIBUTION_SOURCE_UNKNOWN");
        if(signedRelevant&&signedCounted){
            if(!signedKnown)reasons.add("SIGNED_COUNT_SOURCE_UNKNOWN");
            if(!signedKnown||!amountKnown)reasons.add("SIGNED_AMOUNT_SOURCE_UNKNOWN");
        }
        if(completedRelevant&&!completionKnown&&!voided)reasons.add("COMPLETED_COUNT_SOURCE_UNKNOWN");

        Map<String,ListingCommissionService.ReportSide> generated=new HashMap<>();
        if(r.completion()!=null&&completionKnown){
            for(var c:ListingCommissionService.confirmedReportSides(jdbc,r.completion(),r.signing(),r.listing(),r.company(),r.transferredAt(),voided))
                if(generated.put(c.side(),c)!=null)throw inconsistent();
        }
        if(!generated.isEmpty()&&source.frozen().isEmpty())throw inconsistent();
        var out=new ArrayList<Side>();
        for(var side:source.parties()){
            var c=generated.get(side.side());
            if(c!=null){
                var f=source.frozen().orElseThrow();
                if(!side.known()||!Objects.equals(side.actor(),c.actor())||!Objects.equals(side.broker(),c.broker())||
                   !Objects.equals(side.storeOrg(),c.storeOrg())||!Objects.equals(side.storeBusiness(),c.storeBusiness())
                   ||c.terms()!=f.termsVersion()||c.facts()!=f.factsRevision()||!f.termsHash().equals(c.termsHash()))throw inconsistent();
            }
            if(!visible.contains(side))continue;
            String commission=c!=null?c.status():r.completion()==null?NOT_COMPLETED:UNKNOWN;
            if(completedRelevant&&UNKNOWN.equals(commission))reasons.add("CONFIRMED_COMMISSION_SOURCE_UNKNOWN");
            // 退款引用只投影至归属的原完成月，其他月份禁止因退款改变实际签约贡献。
            var refunds=completedRelevant&&"CONFIRMED".equals(commission)
                    ?ListingCommissionService.reportRefundRefs(jdbc,c.id(),c.dataHash(),c.version(),new BigDecimal(c.confirmedAmount()),c.confirmedAt())
                    :List.<SalesReportFacts.RefundRef>of();
            out.add(new Side(side.side(),side.actor(),side.broker(),side.storeOrg(),side.storeBusiness(),commission,
                    c==null?null:c.id(),c==null?null:c.version(),c==null?null:c.confirmedAmount(),
                    c==null?null:c.confirmedAt(),c==null?null:c.confirmationRef(),c==null?null:c.dataHash(),side.known(),refunds));
        }
        if(completedRelevant&&(source.parties().isEmpty()||!completionKnown))reasons.add("CONFIRMED_COMMISSION_SOURCE_UNKNOWN");
        return new Fact(r.signing(),r.listing(),r.revision(),r.factsRevision(),signedKnown?r.signedAt():null,
                signedKnown&&amountKnown?r.price().setScale(2).toPlainString():null,r.status(),
                end.kind(),end.ref(),end.at(),completionKnown?r.completion():null,completionKnown?r.transferredAt():null,
                voided,List.copyOf(out),source.complete(),signedKnown,completionKnown,null);
    }

    private static boolean positive(Long... values){for(Long v:values)if(v==null||v<=0)return false;return true;}
    private static boolean hash(String v){return v!=null&&v.matches("[a-f0-9]{64}");}
    private static RagException inconsistent(){return new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);}
}
