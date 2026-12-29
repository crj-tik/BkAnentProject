package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.sales.SalesReportFacts.RefundRef;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;

/** 成交事实产生独立的双侧佣金；确认是业绩确认，不是支付或银行到账。 */
@Service
public final class ListingCommissionService {
    public static final String READ="listing.commission.read.own",CONFIRM="listing.commission.confirm.own",
            ISSUE="listing.commission.issue.own",REVIEW="listing.commission.issue.review.store";
    private static final String PENDING="PENDING_BROKER_CONFIRMATION",DISPUTED="PENDING_ISSUE_REVIEW",CONFIRMED="CONFIRMED",UNKNOWN="SOURCE_UNKNOWN";
    private static final String VOIDED_UNCONFIRMED="VOIDED_UNCONFIRMED";
    // 判定只依同笔成交的正式独立作废确认；发起提案、普通下架或后来复挂牌不代表已作废。
    private static final String VOID_FACT="""
        FROM listing_transfer_void_confirmation v
        JOIN listing_transfer_void_request p ON p.proposal_id=v.proposal_id AND p.completion_id=v.completion_id
          AND p.proposer_user_id=v.proposer_user_id
        JOIN listing_transfer_completion c ON c.completion_id=v.completion_id
        WHERE v.completion_id=?
        """;

    static boolean completionVoided(JdbcTemplate jdbc,String completionRef) {
        return readVoidFact(jdbc,completionRef,false);
    }

    static boolean completionVoidedLocked(JdbcTemplate jdbc,String completionRef) {
        // 调用方须先持原房源行锁，与正式作废沿用同一串行事实边界；当前读避免旧快照。
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        return readVoidFact(jdbc,completionRef,true);
    }

    static void lockListingFact(JdbcTemplate jdbc,long listing) {
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var rows=jdbc.query("SELECT id FROM listing_info WHERE id=? FOR UPDATE",(r,n)->r.getLong(1),listing);
        if(rows.size()!=1)throw conflict();
    }

    private record VoidFact(String id,long proposer,long reviewer,long proposedAt,long completedAt,long confirmedAt) {}
    private static boolean readVoidFact(JdbcTemplate jdbc,String completionRef,boolean lock) {
        var rows=jdbc.query("SELECT v.confirmation_id,v.proposer_user_id,v.reviewer_user_id,p.proposed_ms,c.confirmed_ms,v.confirmed_ms "
                +VOID_FACT+(lock?" FOR UPDATE":""),(r,n)->new VoidFact(r.getString(1),r.getLong(2),r.getLong(3),
                r.getLong(4),r.getLong(5),r.getLong(6)),completionRef);
        if(rows.isEmpty())return false;
        if(rows.size()!=1)throw conflict();
        var fact=rows.get(0);
        if(fact.id()==null||fact.proposer()<=0||fact.reviewer()<=0||fact.proposer()==fact.reviewer()
                ||fact.confirmedAt()<fact.proposedAt()||fact.confirmedAt()<fact.completedAt())throw conflict();
        return true;
    }
    private static final ZoneId BEIJING=ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate monthlySnapshot;
    private final ListingCommissionTerms terms;
    private final ObjectProvider<ListingCommissionAuthority> authority;
    private final ObjectProvider<ListingCommissionManagerAuthority> managerAuthority;
    private byte[] cursorSecret=randomBytes(32);
    @org.springframework.beans.factory.annotation.Value("${listing.commission.cursor-key:}")
    void cursorKey(String configured) {
        if(configured!=null&&!configured.isBlank()){
            var bytes=Base64.getDecoder().decode(configured);
            if(bytes.length!=32)throw new IllegalArgumentException("Commission cursor key must be 32 bytes");
            cursorSecret=bytes;
        }
    }

    public ListingCommissionService(JdbcTemplate jdbc,PlatformTransactionManager manager,ListingCommissionTerms terms,
                                    ObjectProvider<ListingCommissionAuthority> authority,ObjectProvider<ListingCommissionManagerAuthority> managerAuthority) {
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.terms=terms;this.authority=authority;this.managerAuthority=managerAuthority;
        monthlySnapshot=new TransactionTemplate(manager);
        monthlySnapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        monthlySnapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);monthlySnapshot.setReadOnly(true);
    }

    private static final String COMPLETION_JOIN="""
        FROM listing_transfer_completion c
        JOIN listing_signing_approval a ON a.approval_id=c.approval_id AND a.listing_id=c.listing_id
          AND a.signing_id=c.signing_id AND a.hold_id=c.hold_id AND a.revision_after=c.signing_revision
        JOIN listing_signing_registration r ON r.signing_id=c.signing_id AND r.initial_hold_id=c.hold_id
        JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=c.listing_id
        JOIN listing_transfer_submission s ON s.submission_id=c.submission_id AND s.listing_id=c.listing_id
          AND s.signing_id=c.signing_id AND s.approval_id=c.approval_id AND s.hold_id=c.hold_id
          AND s.signing_revision=c.signing_revision AND s.evidence_revision=c.evidence_revision
          AND s.content_digest=c.content_digest AND s.reported_transfer_ms=c.transferred_ms
          AND s.submitted_ms>=a.approved_ms AND c.confirmed_ms>=s.submitted_ms
          AND c.confirmed_ms>=c.transferred_ms AND c.transferred_ms>0
        """;
    private record Completion(String id,String signing,long listing,String approval,String hold,long revision,long factsRevision,
                              Long company,long completed,long confirmed) {}

    /** 仅从原真实办结事务调用；任何旧完成重放不得事后补费率或重复生成。 */
    public void recordCompletion(long listing,String signing,String completionId) {
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var rows=jdbc.query("""
            SELECT c.completion_id,c.signing_id,c.listing_id,c.approval_id,c.hold_id,c.signing_revision,a.facts_revision,
                   r.registered_company_id,c.transferred_ms,c.confirmed_ms
            """+COMPLETION_JOIN+"""
            JOIN listing_signing_primary_hold h ON h.listing_id=c.listing_id AND h.signing_id=c.signing_id AND h.hold_id=c.hold_id
            WHERE c.listing_id=? AND c.signing_id=? AND c.completion_id=? AND r.status='APPROVED'
            AND r.registration_revision=c.signing_revision
            """,(r,n)->new Completion(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5),
                r.getLong(6),r.getLong(7),r.getObject(8,Long.class),r.getLong(9),r.getLong(10)),listing,signing,completionId);
        if(rows.size()!=1)throw conflict();
        var c=rows.get(0);
        jdbc.queryForObject("SELECT completion_id FROM listing_transfer_completion WHERE completion_id=? FOR UPDATE",String.class,completionId);
        var previous=jdbc.queryForList("SELECT outcome FROM listing_commission_generation WHERE completion_id=?",String.class,completionId);
        if(!previous.isEmpty())return;
        var frozen=terms.forCompletion(listing,signing,c.approval(),c.hold(),c.revision()).filter(f->valid(c,f));
        long generated=System.currentTimeMillis();
        if(frozen.isPresent()&&authority.getIfAvailable()!=null) {
            var f=frozen.get();authority.getIfAvailable().beforeGeneration(f.companyId(),f.buyerActor(),f.sellerActor());
        }
        jdbc.update("INSERT INTO listing_commission_generation(completion_id,signing_id,listing_id,outcome,generated_ms) VALUES(?,?,?,?,?)",
                completionId,signing,listing,frozen.isPresent()?"GENERATED":UNKNOWN,generated);
        if(frozen.isEmpty())return;
        var f=frozen.get();
        writeSide(c,f,"BUYER",f.buyerActor(),f.buyerBroker(),f.buyerStoreOrg(),f.buyerStoreBusiness(),f.buyerRateBps(),generated);
        writeSide(c,f,"SELLER",f.sellerActor(),f.sellerBroker(),f.sellerStoreOrg(),f.sellerStoreBusiness(),f.sellerRateBps(),generated);
    }

    private static boolean valid(Completion c,ListingCommissionTerms.Frozen f) {
        return c.signing().equals(f.signingId())&&c.listing()==f.listingId()&&c.company()!=null&&c.company()==f.companyId()
                &&c.factsRevision()==f.factsRevision()&&f.termsVersion()>0&&f.policyVersion()>0&&f.policyId()!=null
                &&f.policyId().length()<=96&&validHash(f.termsHash())&&f.baseAmountYuan()!=null&&f.baseAmountYuan().signum()>0
                &&f.baseAmountYuan().scale()<=2&&f.baseAmountYuan().precision()<=20
                &&positive(f.buyerActor(),f.buyerBroker(),f.buyerStoreOrg(),f.buyerStoreBusiness(),
                           f.sellerActor(),f.sellerBroker(),f.sellerStoreOrg(),f.sellerStoreBusiness())
                &&f.buyerRateBps()>=0&&f.buyerRateBps()<=10000&&f.sellerRateBps()>=0&&f.sellerRateBps()<=10000;
    }
    private void writeSide(Completion c,ListingCommissionTerms.Frozen f,String side,long actor,long broker,long storeOrg,long storeBusiness,int rate,long generated) {
        String id=UUID.randomUUID().toString(),month=month(c.completed());
        BigDecimal base=f.baseAmountYuan().setScale(2),amount=base.multiply(BigDecimal.valueOf(rate)).movePointLeft(4).setScale(2,RoundingMode.HALF_UP);
        String digest=digest("commission-data:v1",id,c.id(),c.signing(),c.listing(),side,c.company(),actor,broker,storeOrg,storeBusiness,
                f.termsVersion(),f.factsRevision(),f.policyId(),f.policyVersion(),rate,base.toPlainString(),amount.toPlainString(),
                f.termsHash(),c.completed(),month,generated);
        int changed=jdbc.update("""
                INSERT INTO listing_commission_side(commission_id,completion_id,signing_id,listing_id,fee_side,company_id,
                  actor_user_id,broker_id,store_org_id,store_business_id,terms_version,facts_revision,policy_id,policy_version,
                  rate_bps,base_amount_yuan,amount_yuan,terms_hash,data_hash,completed_ms,performance_month,generated_ms,version_no,status)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?)
                """,id,c.id(),c.signing(),c.listing(),side,c.company(),actor,broker,storeOrg,storeBusiness,f.termsVersion(),
                f.factsRevision(),f.policyId(),f.policyVersion(),rate,base,amount,f.termsHash(),digest,c.completed(),month,generated,PENDING);
        if(changed!=1)throw conflict();
        // 原交易已正式交接时，同侧经办继承由中央有效证明确认，原归因及金额不动。
        var bridge=authority.getIfAvailable();
        if(bridge!=null)bridge.afterGeneration(new ListingCommissionAuthority.Target(id,c.listing(),c.signing(),c.id(),side,
                f.companyId(),actor,broker,storeOrg,1,digest));
    }

    public record Confirm(String requestId,Long expectedVersion,String commissionDataHash,Boolean confirmDecision) {}
    public record Issue(String requestId,Long expectedVersion,String commissionDataHash,String reason) {}
    public record Receipt(String kind,String commissionId,long reviewedVersion,long resultingVersion,String decisionId,
                          String status,String commissionDataHash,String operatorUserId,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant decidedAt,String reason) {}
    public record Item(String kind,String commissionId,Long version,String dealId,String listingId,Long termsVersion,
                       String policyId,Long policyVersion,String feeSide,String completionRef,long completionVersion,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant completedAt,String performanceMonth,
                       String amountYuan,String currency,String unit,Integer rateBps,String baseDealAmountYuan,
                       String attributedBrokerUserId,String attributedStoreId,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant generatedAt,String commissionDataHash,
                       String status,boolean completionVoided,String currentHandlerUserId,String currentHandlerBrokerId,boolean canConfirm,boolean canIssue,
                       boolean canReviewIssue,List<Receipt> actions) {}
    public record Page(List<Item> items,String nextBefore) {}
    /** 旧本人月汇总字段表示已知侧小计，当前改为确认净额；未知侧仍单独标识，不能冒充全量。 */
    public record Month(String performanceMonth,String confirmedAmountYuan,String grossConfirmedAmountYuan,
                        String confirmedRefundAmountYuan,String netConfirmedAmountYuan,long confirmedSideCount,long pendingSideCount,
                        long issueSideCount,long unknownSideCount,long voidedUnconfirmedSideCount,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant asOf) {}
    private record Scope(long actor,long broker,long company) {}
    private record Row(String id,String completion,String signing,long listing,String side,long company,long actor,long broker,long storeOrg,long storeBusiness,
                       long terms,long facts,String policy,long policyVersion,int rate,BigDecimal base,BigDecimal amount,
                       String termsHash,String hash,long completed,String month,long generated,long version,String status) {
        ListingCommissionAuthority.Target target(){return new ListingCommissionAuthority.Target(id,listing,signing,completion,side,company,actor,broker,storeOrg,version,hash);}
        String expectedHash(){return digest("commission-data:v1",id,completion,signing,listing,side,company,actor,broker,storeOrg,storeBusiness,
                terms,facts,policy,policyVersion,rate,base.setScale(2).toPlainString(),amount.setScale(2).toPlainString(),termsHash,completed,month,generated);}
    }
    private static final String SELECT="SELECT commission_id,completion_id,signing_id,listing_id,fee_side,company_id,actor_user_id,broker_id,store_org_id,store_business_id,terms_version,facts_revision,policy_id,policy_version,rate_bps,base_amount_yuan,amount_yuan,terms_hash,data_hash,completed_ms,performance_month,generated_ms,version_no,status FROM listing_commission_side";
    private static Row map(java.sql.ResultSet r,int n)throws java.sql.SQLException {
        return new Row(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getString(5),r.getLong(6),r.getLong(7),
                r.getLong(8),r.getLong(9),r.getLong(10),r.getLong(11),r.getLong(12),r.getString(13),r.getLong(14),r.getInt(15),
                r.getBigDecimal(16),r.getBigDecimal(17),r.getString(18),r.getString(19),r.getLong(20),r.getString(21),
                r.getLong(22),r.getLong(23),r.getString(24));
    }
    private Row load(UUID id,boolean lock) {
        if(id==null)throw invalid();
        var rows=jdbc.query(SELECT+" WHERE commission_id=?"+(lock?" FOR UPDATE":""),ListingCommissionService::map,id.toString());
        if(rows.size()!=1)throw denied();
        var row=rows.get(0);
        if(!row.hash().equals(row.expectedHash()))throw conflict();
        return row;
    }
    // HR 清单必须复用同一不可变事实摘要校验，不可只校验摘要字符串长相。
    static ListingCommissionAuthority.Target verifyHandoffTarget(JdbcTemplate jdbc,UUID id) {
        var rows=jdbc.query(SELECT+" WHERE commission_id=?",ListingCommissionService::map,id.toString());
        if(rows.size()!=1||!rows.get(0).hash().equals(rows.get(0).expectedHash()))throw conflict();
        return rows.get(0).target();
    }
    /** 退款只能关联已经实际正式过户且由侧经纪独立确认的原佣金；原归属、费率、金额只读。 */
    public record RefundOrigin(ListingCommissionAuthority.Target target,long storeBusiness,BigDecimal amountYuan,long completedMs,
                               String performanceMonth,String commissionConfirmationId,long confirmedMs,boolean voided) {}
    RefundOrigin refundOrigin(UUID id,boolean locked){
        var row=load(id,locked);
        if(!CONFIRMED.equals(row.status()))throw conflict();
        var source=jdbc.query("""
            SELECT c.completion_id,c.signing_id,c.listing_id,c.approval_id,c.hold_id,c.signing_revision,a.facts_revision,
                   r.registered_company_id,c.transferred_ms,c.confirmed_ms
            """+COMPLETION_JOIN+"""
            WHERE c.listing_id=? AND c.signing_id=? AND c.completion_id=?
            """,(r,n)->new Completion(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5),
                r.getLong(6),r.getLong(7),r.getObject(8,Long.class),r.getLong(9),r.getLong(10)),row.listing(),row.signing(),row.completion());
        if(source.size()!=1||!Objects.equals(source.get(0).company(),row.company())||source.get(0).completed()!=row.completed())throw conflict();
        var c=source.get(0);
        var f=terms.forCompletion(c.listing(),c.signing(),c.approval(),c.hold(),c.revision()).filter(t->valid(c,t)).orElseThrow(ListingCommissionService::conflict);
        boolean buyer="BUYER".equals(row.side());
        if(row.terms()!=f.termsVersion()||row.facts()!=f.factsRevision()||!row.termsHash().equals(f.termsHash())
          ||row.actor()!=(buyer?f.buyerActor():f.sellerActor())||row.broker()!=(buyer?f.buyerBroker():f.sellerBroker())
          ||row.storeOrg()!=(buyer?f.buyerStoreOrg():f.sellerStoreOrg())||row.storeBusiness()!=(buyer?f.buyerStoreBusiness():f.sellerStoreBusiness())
          ||row.rate()!=(buyer?f.buyerRateBps():f.sellerRateBps())||row.base().compareTo(f.baseAmountYuan())!=0
          ||row.amount().compareTo(row.base().multiply(BigDecimal.valueOf(row.rate())).movePointLeft(4).setScale(2,RoundingMode.HALF_UP))!=0
          ||!row.month().equals(month(row.completed())))throw conflict();
        var proof=jdbc.query("""
            SELECT decision_id,decided_ms FROM listing_commission_action WHERE commission_id=? AND company_id=?
              AND kind='COMMISSION_CONFIRMED' AND reviewed_version=? AND resulting_version=? AND data_hash=?
              AND resulting_status='CONFIRMED' AND actor_user_id>0
            """,(r,n)->new ReportConfirmation(r.getString(1),r.getLong(2)),row.id(),row.company(),row.version()-1,row.version(),row.hash());
        var generation=jdbc.queryForList("SELECT outcome FROM listing_commission_generation WHERE completion_id=? AND signing_id=? AND listing_id=?",String.class,row.completion(),row.signing(),row.listing());
        if(proof.size()!=1||proof.get(0).decidedAt()<row.generated()||proof.get(0).decidedAt()<row.completed()||!generation.equals(List.of("GENERATED")))throw conflict();
        return new RefundOrigin(row.target(),row.storeBusiness(),row.amount().setScale(2),row.completed(),row.month(),
            proof.get(0).decisionId(),proof.get(0).decidedAt(),locked?completionVoidedLocked(jdbc,row.completion()):completionVoided(jdbc,row.completion()));
    }
    /** 报告/事件读取同一原侧的不可变金额、归属及原确认动作；不触发当前经办授权。 */
    static RefundOrigin refundReportOrigin(JdbcTemplate jdbc,String commissionId){
        var rows=jdbc.query(SELECT+" WHERE commission_id=?",ListingCommissionService::map,commissionId);
        if(rows.size()!=1)throw conflict();var row=rows.get(0);
        if(!CONFIRMED.equals(row.status())||!row.hash().equals(row.expectedHash())||!row.month().equals(month(row.completed()))
           ||row.amount().compareTo(row.base().multiply(BigDecimal.valueOf(row.rate())).movePointLeft(4).setScale(2,RoundingMode.HALF_UP))!=0)throw conflict();
        if(jdbc.queryForObject("SELECT COUNT(*) "+COMPLETION_JOIN+" WHERE c.listing_id=? AND c.signing_id=? AND c.completion_id=? AND r.registered_company_id=? AND c.transferred_ms=?",
                Integer.class,row.listing(),row.signing(),row.completion(),row.company(),row.completed())!=1)throw conflict();
        var proof=jdbc.query("""
            SELECT decision_id,decided_ms FROM listing_commission_action WHERE commission_id=? AND company_id=?
              AND kind='COMMISSION_CONFIRMED' AND reviewed_version=? AND resulting_version=? AND data_hash=? AND resulting_status='CONFIRMED' AND actor_user_id>0
            """,(r,n)->new ReportConfirmation(r.getString(1),r.getLong(2)),row.id(),row.company(),row.version()-1,row.version(),row.hash());
        if(proof.size()!=1||proof.get(0).decidedAt()<row.generated()||proof.get(0).decidedAt()<row.completed())throw conflict();
        return new RefundOrigin(row.target(),row.storeBusiness(),row.amount().setScale(2),row.completed(),row.month(),proof.get(0).decisionId(),proof.get(0).decidedAt(),
            completionVoided(jdbc,row.completion()));
    }
    ListingCommissionAuthority.Handler refundHandler(RefundOrigin origin,boolean write){
        var row=load(UUID.fromString(origin.target().commissionId()),write);
        if(!row.target().equals(origin.target())||!CONFIRMED.equals(row.status()))throw conflict();
        var bridge=authority.getIfAvailable();
        return bridge==null?current(row,false):bridge.currentRefundHandler(row.target(),write);
    }
    /** 经营事实仅取原冻结侧和实际独立确认账，不执行当前经办交接权，也不读取原件。 */
    record ReportSide(String side,long actor,long broker,long storeOrg,long storeBusiness,long terms,long facts,
                      String termsHash,String status,String id,long version,String dataHash,String confirmedAmount,Long confirmedAt,String confirmationRef) {}
    private record ReportConfirmation(String decisionId,long decidedAt) {}
    static List<ReportSide> confirmedReportSides(JdbcTemplate jdbc,String completion,String signing,long listing,long company,long completed,boolean voided) {
        var outcome=jdbc.queryForList("SELECT outcome FROM listing_commission_generation WHERE completion_id=? AND signing_id=? AND listing_id=?",
                String.class,completion,signing,listing);
        var rows=jdbc.query(SELECT+" WHERE completion_id=? ORDER BY fee_side",ListingCommissionService::map,completion);
        if(outcome.size()>1||rows.size()>2)throw conflict();
        if(outcome.isEmpty()||UNKNOWN.equals(outcome.get(0))){
            if(!rows.isEmpty())throw conflict();
            return List.of();
        }
        if(!"GENERATED".equals(outcome.get(0))||rows.size()!=2||rows.stream().map(Row::side).distinct().count()!=2)throw conflict();
        var result=new ArrayList<ReportSide>();
        for(var r:rows) {
            if(!r.hash().equals(r.expectedHash())||!r.signing().equals(signing)||r.listing()!=listing||r.company()!=company
                    ||r.completed()!=completed)throw conflict();
            String status=r.status();String amount=null;Long confirmedAt=null;String confirmationRef=null;
            if(CONFIRMED.equals(r.status())){
                var receipt=confirmedReceipt(jdbc,r);
                confirmedAt=receipt.decidedAt();confirmationRef=receipt.decisionId();amount=r.amount().setScale(2).toPlainString();
            }else if(!PENDING.equals(status)&&!DISPUTED.equals(status))throw conflict();
            else if(voided)status=VOIDED_UNCONFIRMED;
            result.add(new ReportSide(r.side(),r.actor(),r.broker(),r.storeOrg(),r.storeBusiness(),r.terms(),r.facts(),
                    r.termsHash(),status,r.id(),r.version(),r.hash(),amount,confirmedAt,confirmationRef));
        }
        return List.copyOf(result);
    }

    private static ReportConfirmation confirmedReceipt(JdbcTemplate jdbc,Row r) {
        var receipt=jdbc.query("""
            SELECT decision_id,decided_ms FROM listing_commission_action
            WHERE commission_id=? AND company_id=? AND kind='COMMISSION_CONFIRMED' AND reviewed_version=?
               AND resulting_version=? AND data_hash=? AND resulting_status='CONFIRMED' AND actor_user_id>0
            """,(rs,n)->new ReportConfirmation(rs.getString(1),rs.getLong(2)),r.id(),r.company(),r.version()-1,r.version(),r.hash());
        if(receipt.size()!=1||receipt.get(0).decidedAt()<r.generated()||receipt.get(0).decidedAt()<r.completed())throw conflict();
        return receipt.get(0);
    }

    /** 经营投影/本人小计同一真实退款账源：仅原已确认侧的最终确认动作，不读取退款原件。 */
    static List<RefundRef> reportRefundRefs(JdbcTemplate jdbc,String id,String dataHash,long version,BigDecimal gross,long confirmedAt) {
        var refunds=ListingCommissionRefundService.confirmedRefunds(jdbc,id,dataHash,version).stream()
                .map(r->new RefundRef(r.refundId(),r.confirmationId(),r.refundVersion(),r.amountYuan().setScale(2).toPlainString(),r.confirmedMs()))
                .sorted(Comparator.comparing(RefundRef::confirmationRef)).toList();
        if(refunds.stream().anyMatch(r->r.confirmedAtMs()<confirmedAt)
                ||refunds.stream().map(RefundRef::refundId).distinct().count()!=refunds.size()
                ||refunds.stream().map(RefundRef::confirmationRef).distinct().count()!=refunds.size()
                ||refundTotal(refunds).compareTo(gross)>0)throw conflict();
        return refunds;
    }
    private static BigDecimal refundTotal(List<RefundRef> refunds){
        return refunds.stream().map(r->new BigDecimal(r.amountYuan())).reduce(BigDecimal.ZERO.setScale(2),BigDecimal::add);
    }

    private static Scope scope(String operation,boolean brokerRequired) {
        AuthzRequestScope.requireOperation(operation);
        long actor=AuthzRequestScope.actorId();Long company=AuthzRequestScope.businessIdentity("COMPANY"),broker=AuthzRequestScope.businessIdentity("BROKER");
        if(actor<=0||company==null||company<=0||(brokerRequired&&(broker==null||broker<=0)))throw denied();
        return new Scope(actor,broker==null?0:broker,company);
    }
    private boolean original(Row r,Scope s){return r.company()==s.company()&&r.actor()==s.actor()&&r.broker()==s.broker();}
    private ListingCommissionAuthority.Handler current(Row r) {return current(r,false);}
    private ListingCommissionAuthority.Handler current(Row r,boolean write) {
        var bridge=authority.getIfAvailable();
        if(bridge!=null)return bridge.currentHandler(r.target(),write);
        // 真实已有外部交接责任时不把旧办理人当作当前办理人。
        if(Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM listing_hr_commission_handler WHERE commission_id=?)
              OR EXISTS(SELECT 1 FROM listing_hr_commission_origin_handler WHERE commission_id=?)
              OR EXISTS(SELECT 1 FROM listing_hr_signing_followup WHERE signing_id=?)
              OR EXISTS(SELECT 1 FROM listing_hr_returned_signing_handler WHERE signing_id=?)
              OR EXISTS(SELECT 1 FROM listing_hr_transfer_handler WHERE signing_id=?)
              OR EXISTS(SELECT 1 FROM listing_hr_scope_reservation WHERE actor_id=? AND company_id=? AND original_store=?)
            """,Boolean.class,r.id(),r.id(),r.signing(),r.signing(),r.signing(),r.actor(),r.company(),r.storeOrg())))return null;
        return new ListingCommissionAuthority.Handler(r.actor(),r.broker());
    }
    private boolean currentOwn(Row r,Scope s,ListingCommissionAuthority.Handler h) {
        return h!=null&&r.company()==s.company()&&h.actor()==s.actor()&&h.broker()==s.broker();
    }
    private boolean review(Row r,Scope s,ListingCommissionAuthority.Handler h) {
        if(h==null||s.company()!=r.company()||s.actor()==h.actor()||!AuthzRequestScope.hasOperation(REVIEW))return false;
        var bridge=managerAuthority.getIfAvailable();
        return bridge!=null&&bridge.canReview(r.target(),h);
    }
    private boolean canUse(String operation){return AuthzRequestScope.hasOperation(operation);}
    private Item view(Row r,Scope s,boolean history) {
        var h=current(r);boolean own=currentOwn(r,s,h),reviewer=review(r,s,h);
        return view(r,s,history,h,own,reviewer);
    }
    private Item view(Row r,Scope s,boolean history,ListingCommissionAuthority.Handler h,boolean own,boolean reviewer) {
        if(!r.hash().equals(r.expectedHash()))throw conflict();
        if(!original(r,s)&&!own&&!reviewer)throw denied();
        boolean voided=completionVoided(jdbc,r.completion());
        // 原确认回执、金额、归属和原生成/异议流水不改；只投影正式作废后未确认侧的停办现态。
        String effective=voided&&!CONFIRMED.equals(r.status())?VOIDED_UNCONFIRMED:r.status();
        return new Item(CONFIRMED.equals(r.status())?"COMMISSION_CONFIRMED":"COMMISSION_GENERATED",r.id(),r.version(),r.signing(),
                Long.toString(r.listing()),r.terms(),r.policy(),r.policyVersion(),r.side(),r.completion(),1,Instant.ofEpochMilli(r.completed()),r.month(),
                r.amount().toPlainString(),"CNY","YUAN",r.rate(),r.base().toPlainString(),Long.toString(r.actor()),Long.toString(r.storeBusiness()),
                Instant.ofEpochMilli(r.generated()),r.hash(),effective,voided,h==null?null:Long.toString(h.actor()),h==null?null:Long.toString(h.broker()),
                !voided&&own&&PENDING.equals(r.status())&&canUse(CONFIRM),!voided&&own&&PENDING.equals(r.status())&&canUse(ISSUE),
                !voided&&reviewer&&DISPUTED.equals(r.status()),history?actions(r.id()):List.of());
    }
    public Item detail(UUID id) {
        if(!canUse(READ)&&!canUse(REVIEW))throw denied();
        var s=scope(canUse(READ)?READ:REVIEW,false);
        var row=load(id,false);var out=view(row,s,true);scope(canUse(READ)?READ:REVIEW,false);return out;
    }

    public Receipt confirm(UUID id,Confirm in) {
        if(in==null||!Boolean.TRUE.equals(in.confirmDecision()))throw invalid();
        return act(id,in.requestId(),in.expectedVersion(),in.commissionDataHash(),null,CONFIRM,"COMMISSION_CONFIRMED",PENDING,CONFIRMED);
    }
    public Receipt issue(UUID id,Issue in) {
        if(in==null)throw invalid();
        return act(id,in.requestId(),in.expectedVersion(),in.commissionDataHash(),reason(in.reason()),ISSUE,"COMMISSION_ISSUE_RECORDED",PENDING,DISPUTED);
    }
    public Receipt reviewIssue(UUID id,Issue in) {
        if(in==null)throw invalid();
        return act(id,in.requestId(),in.expectedVersion(),in.commissionDataHash(),reason(in.reason()),REVIEW,"COMMISSION_ISSUE_REVIEWED",DISPUTED,PENDING);
    }
    private Receipt act(UUID id,String requestId,Long version,String dataHash,String reason,String operation,String kind,String from,String to) {
        var s=scope(operation,!REVIEW.equals(operation));
        if(id==null||requestId==null||!requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,95}")
                ||version==null||version<1||version==Long.MAX_VALUE||!validHash(dataHash))throw invalid();
        String requestHash=digest("commission-action:v1",id,requestId,version,dataHash,kind,reason==null?"":reason,s.actor(),s.company());
        // 经理跨服务签入必须在写锁外；入锁后重验精确同侧当前经办、版本与签名时限。
        var before=load(id,false);
        var beforeHandler=current(before);
        var manager=managerAuthority.getIfAvailable();
        ListingCommissionManagerAuthority.Prepared prepared=null;
        if(REVIEW.equals(operation)){
            if(manager==null||beforeHandler==null||before.company()!=s.company()||s.actor()==beforeHandler.actor())throw denied();
            prepared=manager.prepare(before.target(),beforeHandler);
            if(prepared==null)throw denied();
        }
        var managerProof=prepared;
        return Objects.requireNonNull(tx.execute(st->{
            // 与真实过户作废事务共用原房源行，先锁房源再锁佣金侧；两个动作不能互相越过。
            lockListingFact(jdbc,before.listing());
            var row=load(id,true);
            if(row.listing()!=before.listing()||!row.completion().equals(before.completion()))throw conflict();
            var handler=current(row,false);
            if(REVIEW.equals(operation)) {
                if(!before.equals(row)||!Objects.equals(beforeHandler,handler))throw conflict();
                manager.requireCurrent(managerProof,row.target(),handler);
            } else if(!currentOwn(row,s,handler))throw denied();
            // 同一现有键先核当前授权再读原回执；停办后仍可读真实原动作，不进入HR或佣金写入。
            var old=jdbc.query("""
                    SELECT kind,commission_id,reviewed_version,resulting_version,decision_id,resulting_status,data_hash,actor_user_id,decided_ms,reason,request_hash
                    FROM listing_commission_action WHERE actor_user_id=? AND request_id=?
                    """,(r,n)->{if(!requestHash.equals(r.getString(11)))throw conflict();return receipt(r,n);},s.actor(),requestId);
            if(!old.isEmpty()){scope(operation,!REVIEW.equals(operation));return old.get(0);}
            // 先在同一房源锁内取得正式作废的当前读，后才允许任何新确认、异议或核对写入。
            if(completionVoidedLocked(jdbc,row.completion()))throw conflict();
            if(!row.status().equals(from)||row.version()!=version||!row.hash().equals(dataHash))throw conflict();
            var writeHandler=current(row,true);
            if(!Objects.equals(handler,writeHandler))throw denied();
            if(REVIEW.equals(operation))manager.requireCurrent(managerProof,row.target(),writeHandler);
            long now=System.currentTimeMillis();String decisionId=UUID.randomUUID().toString();
            try {
                jdbc.update("""
                    INSERT INTO listing_commission_action(decision_id,commission_id,actor_user_id,company_id,request_id,request_hash,
                       kind,reviewed_version,resulting_version,data_hash,resulting_status,reason,decided_ms)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,decisionId,row.id(),s.actor(),s.company(),requestId,requestHash,kind,version,version+1,dataHash,to,reason,now);
            } catch(org.springframework.dao.DuplicateKeyException conflict){throw conflict();}
            if(jdbc.update("UPDATE listing_commission_side SET version_no=?,status=? WHERE commission_id=? AND version_no=? AND status=? AND data_hash=?",
                    version+1,to,row.id(),version,from,dataHash)!=1)throw conflict();
            if(CONFIRMED.equals(to))emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind.COMMISSION_CONFIRMED,row.signing(),decisionId,now);
            scope(operation,!REVIEW.equals(operation));
            if(REVIEW.equals(operation))manager.requireCurrent(managerProof,row.target(),handler);
            if(!Objects.equals(handler,current(load(id,false),false)))throw denied();
            return new Receipt(kind,row.id(),version,version+1,decisionId,to,dataHash,Long.toString(s.actor()),Instant.ofEpochMilli(now),reason);
        }));
    }
    private static Receipt receipt(java.sql.ResultSet r,int n)throws java.sql.SQLException {
        return new Receipt(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getString(5),r.getString(6),r.getString(7),
                Long.toString(r.getLong(8)),Instant.ofEpochMilli(r.getLong(9)),r.getString(10));
    }
    private List<Receipt> actions(String id) {
        return jdbc.query("""
            SELECT kind,commission_id,reviewed_version,resulting_version,decision_id,resulting_status,data_hash,actor_user_id,decided_ms,reason
            FROM listing_commission_action WHERE commission_id=? ORDER BY resulting_version
            """,ListingCommissionService::receipt,id);
    }

    private record UnknownCompletion(String id,String signing,long listing,String side,long completed,boolean verifiedSingle) {}
    private List<UnknownCompletion> unknowns(Scope s,long start,long end,Cursor before,Integer limit) {
        // 不为旧单推测费率；双经纪仅按正式消费的协作侧别，普通旧单只显示原经办一次。
        var hits=jdbc.query("""
            SELECT c.completion_id,c.signing_id,c.listing_id,
              CASE WHEN co.collaboration_id IS NULL THEN NULL WHEN co.buyer_user_id=? AND co.buyer_broker_id=? THEN 'BUYER' ELSE 'SELLER' END,
              c.transferred_ms,CASE WHEN z.signing_id IS NOT NULL AND cr.collaboration_id IS NULL THEN TRUE ELSE FALSE END,
              z.declaration_digest,r.request_hash,d.actor_user_id,d.broker_id
            """+COMPLETION_JOIN+"""
            LEFT JOIN listing_signing_single_submission_day_store_origin z ON z.signing_id=r.signing_id
              AND z.draft_id=d.draft_id AND z.hold_id=r.initial_hold_id AND z.listing_id=c.listing_id
              AND z.actor_user_id=r.actor_user_id AND z.company_id=r.registered_company_id AND z.broker_id>0
              AND z.command_id=r.request_id
              AND z.verified_at_epoch>0 AND z.current_membership_id>0 AND z.current_store_org_id>0 AND z.current_mapping_version>0
            LEFT JOIN listing_signing_collaboration_registration cr ON cr.signing_id=r.signing_id
            LEFT JOIN listing_signing_collaboration co ON co.collaboration_id=cr.collaboration_id AND co.listing_id=c.listing_id
              AND co.company_id=r.registered_company_id AND co.seller_user_id=d.actor_user_id AND co.seller_broker_id=d.broker_id
            WHERE r.registered_company_id=? AND c.transferred_ms>=? AND c.transferred_ms<?
              AND NOT EXISTS(SELECT 1 FROM listing_commission_side z WHERE z.completion_id=c.completion_id)
              AND (cr.collaboration_id IS NULL AND r.actor_user_id=? AND
                    (z.signing_id IS NOT NULL AND z.broker_id=? OR z.signing_id IS NULL AND r.actor_user_id=d.actor_user_id AND d.broker_id=?)
                   OR co.collaboration_id IS NOT NULL AND (co.buyer_user_id=? AND co.buyer_broker_id=?
                        OR co.seller_user_id=? AND co.seller_broker_id=?))
            """+(before==null?"":" AND (c.transferred_ms<? OR (c.transferred_ms=? AND c.completion_id<=?))")
            +" ORDER BY c.transferred_ms DESC,c.completion_id DESC"+(limit==null?"":" LIMIT ?"),
            (r,n)->{
                boolean dayMatched=r.getBoolean(6)&&r.getBytes(8)!=null&&HexFormat.of().formatHex(r.getBytes(8)).equals(r.getString(7));
                if(r.getString(4)==null&&!dayMatched&&(r.getLong(9)!=s.actor()||r.getLong(10)!=s.broker()))return null;
                return new UnknownCompletion(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getLong(5),dayMatched);
            },unknownArgs(s,start,end,before,limit));
        var out=new ArrayList<UnknownCompletion>();
        for(var u:hits) {
            if(u==null)continue;
            if(u.verifiedSingle()) {
                out.add(new UnknownCompletion(u.id(),u.signing(),u.listing(),"BUYER",u.completed(),true));
                out.add(new UnknownCompletion(u.id(),u.signing(),u.listing(),"SELLER",u.completed(),true));
            } else out.add(u);
        }
        return out;
    }
    private static Object[] unknownArgs(Scope s,long start,long end,Cursor before,Integer limit){
        var args=new ArrayList<Object>(List.of(s.actor(),s.broker(),s.company(),start,end,s.actor(),s.broker(),s.broker(),
                s.actor(),s.broker(),s.actor(),s.broker()));
        if(before!=null)args.addAll(List.of(before.ms(),before.ms(),before.completion()));
        if(limit!=null)args.add(limit);
        return args.toArray();
    }
    private Item unknown(UnknownCompletion u,Scope s) {
        return new Item("COMMISSION_SOURCE_UNKNOWN",null,null,u.signing(),Long.toString(u.listing()),null,null,null,u.side(),u.id(),1,
                Instant.ofEpochMilli(u.completed()),month(u.completed()),null,null,null,null,null,Long.toString(s.actor()),null,
                null,null,UNKNOWN,completionVoided(jdbc,u.id()),null,null,false,false,false,List.of());
    }
    private record Bounds(long start,long end){}
    private static Bounds bounds(String raw) {
        if(raw==null)return new Bounds(0,Long.MAX_VALUE);
        try {
            if(!raw.matches("[0-9]{4}-(0[1-9]|1[0-2])"))throw invalid();
            var m=YearMonth.parse(raw);
            return new Bounds(m.atDay(1).atStartOfDay(BEIJING).toInstant().toEpochMilli(),
                    m.plusMonths(1).atDay(1).atStartOfDay(BEIJING).toInstant().toEpochMilli());
        } catch(java.time.DateTimeException failure){throw invalid();}
    }
    private static String month(long ms){return YearMonth.from(Instant.ofEpochMilli(ms).atZone(BEIJING)).toString();}
    private record Cursor(long ms,String completion,String side) {
        Cursor{if(ms<=0||!Set.of("BUYER","SELLER","UNKNOWN").contains(side))throw invalid();
            try{if(!UUID.fromString(completion).toString().equals(completion))throw invalid();}catch(IllegalArgumentException e){throw invalid();}}
    }
    private static Cursor cursor(Row r){return new Cursor(r.completed(),r.completion(),r.side());}
    private static Cursor cursor(UnknownCompletion u){return new Cursor(u.completed(),u.id(),Objects.toString(u.side(),"UNKNOWN"));}
    private static final Comparator<Cursor> ORDER=Comparator.comparingLong(Cursor::ms).thenComparing(Cursor::completion)
            .thenComparing(Cursor::side).reversed();
    private record Candidate(Cursor cursor,Row row,UnknownCompletion unknown){}
    private static byte[] randomBytes(int size){var b=new byte[size];new java.security.SecureRandom().nextBytes(b);return b;}
    private String token(Cursor c,Scope s,String m,String mode) {
        try{
            byte[] nonce=randomBytes(12);
            var cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,new javax.crypto.spec.SecretKeySpec(cursorSecret,"AES"),
                    new javax.crypto.spec.GCMParameterSpec(128,nonce));
            cipher.updateAAD((s.actor()+":"+s.broker()+":"+s.company()+":"+Objects.toString(m,"*")+":"+mode).getBytes(StandardCharsets.UTF_8));
            byte[] encrypted=cipher.doFinal((c.ms()+":"+c.completion()+":"+c.side()).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(java.nio.ByteBuffer.allocate(nonce.length+encrypted.length).put(nonce).put(encrypted).array());
        }catch(java.security.GeneralSecurityException e){throw new IllegalStateException(e);}
    }
    private Cursor decode(String token,Scope s,String m,String mode){
        if(token==null)return null;
        try{
            if(token.length()>256||!token.matches("[A-Za-z0-9_-]+"))throw invalid();
            byte[] bytes=Base64.getUrlDecoder().decode(token);
            if(bytes.length<29)throw invalid();
            var cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE,new javax.crypto.spec.SecretKeySpec(cursorSecret,"AES"),
                    new javax.crypto.spec.GCMParameterSpec(128,Arrays.copyOf(bytes,12)));
            cipher.updateAAD((s.actor()+":"+s.broker()+":"+s.company()+":"+Objects.toString(m,"*")+":"+mode).getBytes(StandardCharsets.UTF_8));
            String[] parts=new String(cipher.doFinal(Arrays.copyOfRange(bytes,12,bytes.length)),StandardCharsets.UTF_8).split(":",-1);
            if(parts.length!=3)throw invalid();
            return new Cursor(Long.parseLong(parts[0]),parts[1],parts[2]);
        }catch(java.security.GeneralSecurityException|IllegalArgumentException e){throw invalid();}
    }
    private static String seek(Cursor before){
        return before==null?"":" AND (completed_ms<? OR (completed_ms=? AND (completion_id<? OR (completion_id=? AND fee_side<?))))";
    }
    private static void seekArgs(List<Object> args,Cursor c){
        if(c!=null)args.addAll(List.of(c.ms(),c.ms(),c.completion(),c.completion(),c.side()));
    }
    private static void pageLimit(int limit){if(limit<1||limit>50)throw invalid();}
    public Page mine(int limit,String before,String month) {
        pageLimit(limit);
        var s=scope(READ,true);var b=bounds(month);var anchor=decode(before,s,month,"own");
        // 本人候选按原侧或本侧正式交接边先筛，分页有界；权限失效的候选不返回原件。
        int batch=Math.min(100,Math.max(20,limit+1));
        var args=new ArrayList<Object>(List.of(s.company(),b.start(),b.end(),s.actor(),s.broker(),s.actor(),s.broker(),s.actor(),s.broker()));
        seekArgs(args,anchor);args.add(batch+1);
        var rows=jdbc.query(SELECT+" "+"""
             WHERE company_id=? AND completed_ms>=? AND completed_ms<?
             AND (actor_user_id=? AND broker_id=? OR EXISTS(SELECT 1 FROM listing_hr_commission_handler h
                 WHERE h.commission_id=listing_commission_side.commission_id AND h.next_actor=? AND h.next_broker=? AND h.effect_id IS NOT NULL)
                 OR EXISTS(SELECT 1 FROM listing_hr_commission_origin_handler origin
                 WHERE origin.commission_id=listing_commission_side.commission_id AND origin.next_actor=? AND origin.next_broker=?))
             """+seek(anchor)+" ORDER BY completed_ms DESC,completion_id DESC,fee_side DESC LIMIT ?",ListingCommissionService::map,args.toArray());
        var hits=new ArrayList<Candidate>();
        for(var r:rows)hits.add(new Candidate(cursor(r),r,null));
        for(var u:unknowns(s,b.start(),b.end(),anchor,batch+2)) {
            var c=cursor(u);
            if(anchor==null||ORDER.compare(c,anchor)>0)hits.add(new Candidate(c,null,u));
        }
        hits.sort(Comparator.comparing(Candidate::cursor,ORDER));
        var items=new ArrayList<Item>();Cursor last=null;int scanned=0;
        for(var hit:hits) {
            if(scanned>=batch||items.size()>=limit)break;
            scanned++;last=hit.cursor();
            if(hit.row()!=null){
                var r=hit.row(); // 同一有界候选仅核一次权威经办。
                var h=current(r);boolean own=currentOwn(r,s,h);
                if(original(r,s)||own)items.add(view(r,s,false,h,own,false));
            }else items.add(unknown(hit.unknown(),s));
        }
        scope(READ,true);
        return new Page(List.copyOf(items),scanned<hits.size()&&last!=null?token(last,s,month,"own"):null);
    }
    public Page issues(int limit,String before,String month) {
        pageLimit(limit);
        var s=scope(REVIEW,false);var b=bounds(month);var anchor=decode(before,s,month,"issue");
        // 每次最多十个管理员真实 Auth proof；不透露未获权候选的任何标识。
        int batch=Math.min(limit,10);
        var args=new ArrayList<Object>(List.of(s.company(),DISPUTED,b.start(),b.end()));
        seekArgs(args,anchor);args.add(batch+1);
        var rows=jdbc.query(SELECT+" WHERE company_id=? AND status=? AND completed_ms>=? AND completed_ms<?"
                +" AND NOT EXISTS(SELECT 1 FROM listing_transfer_void_confirmation v WHERE v.completion_id=listing_commission_side.completion_id)"
                +seek(anchor)+" ORDER BY completed_ms DESC,completion_id DESC,fee_side DESC LIMIT ?",ListingCommissionService::map,args.toArray());
        var items=new ArrayList<Item>();Cursor last=null;
        for(var r:rows.stream().limit(batch).toList()){
            var h=current(r);
            if(review(r,s,h)){
                var item=view(r,s,false,h,currentOwn(r,s,h),true);
                // 候选查询之后也可能作废；读回现态后不再列入待核队列。
                if(!item.completionVoided())items.add(item);
            }
            last=cursor(r);
        }
        scope(REVIEW,false);return new Page(List.copyOf(items),rows.size()>batch&&last!=null?token(last,s,month,"issue"):null);
    }
    public Month month(String raw) {
        var s=scope(READ,true);if(raw==null)throw invalid();var b=bounds(raw);
        return Objects.requireNonNull(monthlySnapshot.execute(st->{
            var rows=jdbc.query(SELECT+" WHERE company_id=? AND actor_user_id=? AND broker_id=? AND performance_month=?",
                    ListingCommissionService::map,s.company(),s.actor(),s.broker(),raw);
            BigDecimal gross=BigDecimal.ZERO.setScale(2),refund=BigDecimal.ZERO.setScale(2);long confirmed=0,pending=0,issues=0,voidedUnconfirmed=0;
            var voidedRefs=new HashSet<>(jdbc.queryForList("""
                    SELECT DISTINCT cs.completion_id FROM listing_commission_side cs
                    JOIN listing_transfer_void_confirmation v ON v.completion_id=cs.completion_id
                    WHERE cs.company_id=? AND cs.actor_user_id=? AND cs.broker_id=? AND cs.performance_month=?
                    """,String.class,s.company(),s.actor(),s.broker(),raw));
            for(var r:rows) {
                if(!r.hash().equals(r.expectedHash()))throw conflict();
                switch(r.status()) {
                    case CONFIRMED -> {
                        var receipt=confirmedReceipt(jdbc,r);
                        gross=gross.add(r.amount());refund=refund.add(refundTotal(reportRefundRefs(jdbc,r.id(),r.hash(),r.version(),r.amount(),receipt.decidedAt())));confirmed++;
                    }
                    case PENDING -> {if(voidedRefs.contains(r.completion()))voidedUnconfirmed++;else pending++;}
                    case DISPUTED -> {if(voidedRefs.contains(r.completion()))voidedUnconfirmed++;else issues++;}
                    default -> throw conflict();
                }
            }
            long unknown=unknowns(s,b.start(),b.end(),null,null).size();
            scope(READ,true);
            String net=gross.subtract(refund).setScale(2).toPlainString();
            return new Month(raw,net,gross.setScale(2).toPlainString(),refund.setScale(2).toPlainString(),net,
                    confirmed,pending,issues,unknown,voidedUnconfirmed,Instant.now());
        }));
    }

    private static boolean positive(long... values){for(long v:values)if(v<=0)return false;return true;}
    private static boolean validHash(String v){return v!=null&&v.matches("[a-f0-9]{64}");}
    private static String reason(String value){if(value==null||value.isBlank()||value.length()>4000)throw invalid();return value.strip();}
    private static String digest(Object... fields){
        try{
            var d=MessageDigest.getInstance("SHA-256");
            for(Object field:fields){byte[] bytes=String.valueOf(field).getBytes(StandardCharsets.UTF_8);
                d.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());d.update(bytes);}
            return HexFormat.of().formatHex(d.digest());
        }catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private ListingSalesEventOutbox salesEvents;
    @org.springframework.beans.factory.annotation.Autowired
    void bindSalesEvents(ListingSalesEventOutbox value){salesEvents=value;}
    private void emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind kind,String signing,String fact,long recorded){
        if(salesEvents!=null)salesEvents.append(kind,signing,fact,recorded);
    }
}
