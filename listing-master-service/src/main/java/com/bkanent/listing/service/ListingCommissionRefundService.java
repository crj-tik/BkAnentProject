package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.Mode;
import com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.Target;
import com.bkanent.common.sales.SalesBusinessEvent;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
public final class ListingCommissionRefundService {
    public static final String READ="listing.commission.refund.read.own",REQUEST="listing.commission.refund.request.own",
        REGISTER="listing.commission.refund.register.own",STORE_READ="listing.commission.refund.read.store",
        REVIEW="listing.commission.refund.review.store";
    private static final String PENDING="PENDING_STORE_MANAGER", APPROVED="APPROVED", REJECTED="REJECTED",
        CONFIRMED="CONFIRMED";
    private static final BigDecimal ZERO=new BigDecimal("0.00");
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;
    private final ListingCommissionService commissions;
    private final ObjectProvider<ListingCommissionRefundAuthority> authorities;
    private final ListingSalesEventOutbox outbox;
    private final ObjectProvider<ListingCommissionRefundVerification> verification;
    private byte[] cursorSecret=random(32);
    @Value("${listing.commission.cursor-key:}")
    void cursorKey(String key){if(key!=null&&!key.isBlank()){byte[] bytes=Base64.getDecoder().decode(key);if(bytes.length!=32)throw new IllegalArgumentException("退款游标密钥须32字节");cursorSecret=bytes;}}
    public ListingCommissionRefundService(JdbcTemplate jdbc,PlatformTransactionManager manager,ListingCommissionService commissions,
            ObjectProvider<ListingCommissionRefundAuthority> authority,ListingSalesEventOutbox outbox,ObjectProvider<ListingCommissionRefundVerification> verification){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.commissions=commissions;this.authorities=authority;this.outbox=Objects.requireNonNull(outbox);this.verification=verification;
    }
    public record Request(String requestId,long expectedCommissionVersion,String commissionDataHash,String dealId,String feeSide,String requestedAmountYuan,String reason){}
    public record Decision(String requestId,long expectedVersion,String refundRequestHash,String decision,String reason){}
    public record Registration(String requestId,long expectedVersion,String refundApprovalId,long expectedCommissionVersion,String amountYuan,Instant refundedAt,String evidenceRef){}
    public record Receipt(String kind,String refundRequestId,String refundId,String decisionId,long reviewedVersion,long resultingVersion,
                          String factHash,String status,String operatorUserId,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant decidedAt){}
    public record ConfirmedRefund(String refundId,String refundRequestId,String confirmationId,long refundVersion,BigDecimal amountYuan,long confirmedMs){}
    public record Item(String refundRequestId,String commissionId,String dealId,String listingId,String feeSide,long version,String status,
          long commissionVersion,String commissionDataHash,String originalAmountYuan,String requestedAmountYuan,String refundRequestHash,String reason,
          String requestedByUserId,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant requestedAt,String approvalId,String approvedByUserId,
          @com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant approvedAt,String decisionReason,String decisionScope,
          String refundId,String actualAmountYuan,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant refundedAt,
          @com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant registeredAt,String registeredByUserId,String evidenceRef,String refundDataHash,
          String confirmationId,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant confirmedAt,
          String verificationStatus,String verificationId,String verificationSource,String verificationSourceKind,String verificationRequestHash,String verificationReceiptHash,String verificationAuditHash,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant verifiedAt,
          String confirmedRefundAmountYuan,String refundableAmountYuan,String reservedAmountYuan,String netAmountYuan,
          String performanceMonth,boolean completionVoided,String currentHandlerUserId,String currentHandlerBrokerId,
          boolean canApprove,boolean canRecord,List<Receipt> actions){}
    public record Page(List<Item> items,String nextBefore){}
    public record Account(String commissionId,String dealId,String feeSide,long commissionVersion,String commissionDataHash,
          String amountYuan,String confirmedRefundAmountYuan,String refundableAmountYuan,String reservedAmountYuan,String netAmountYuan,
          String performanceMonth,boolean completionVoided,boolean canRequest,List<Item> items,String nextBefore){}
    private record Row(String id,String commission,long commissionVersion,String commissionHash,String deal,long listing,long company,String side,
                       BigDecimal amount,String reason,long actor,long broker,long requested,String hash,long version,String status,
                       String approval,Long reviewer,Long reviewed,String decisionReason,String scope,String proof){}
    private record Actual(String id,String request,String commission,String approval,BigDecimal amount,long refunded,long registered,long actor,long broker,
                          String evidence,String hash,String month,String confirmation,Long confirmed,Verified v){}
    private record Verified(String id,String kind,String source,String requestHash,String receiptHash,long verified,long until,String audit){}
    private record Fact(Row row,Actual actual){}
    private record Action(String command,Receipt receipt){}
    private record Balance(BigDecimal confirmed,BigDecimal reserved){BigDecimal available(BigDecimal original){return original.subtract(confirmed).subtract(reserved);}}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static String digest(Object... v){return AuthzCanonicalHash.bodyHash(Arrays.stream(v).map(x->Objects.toString(x,"")).map(s->s.length()+":"+s).collect(java.util.stream.Collectors.joining()).getBytes(StandardCharsets.UTF_8));}
    private static String uuid(){return UUID.randomUUID().toString();}
    private static void id(String id){try{if(id==null||!UUID.fromString(id).toString().equals(id))throw invalid();}catch(IllegalArgumentException e){throw invalid();}}
    private static void hash(String v){if(v==null||!v.matches("[a-f0-9]{64}"))throw invalid();}
    private static void command(String v){if(v==null||!v.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,95}"))throw invalid();}
    private static void version(long v){if(v<1||v==Long.MAX_VALUE)throw invalid();}
    private static String reason(String v){if(v==null||v.isBlank()||v.length()>500)throw invalid();return v;}
    private static BigDecimal amount(String v){
        if(v==null||!v.matches("(0|[1-9][0-9]{0,17})\\.[0-9]{2}"))throw invalid();
        var n=new BigDecimal(v);if(n.signum()<=0)throw invalid();return n;
    }
    private static String money(BigDecimal n){return n.setScale(2,RoundingMode.UNNECESSARY).toPlainString();}
    private static String str(Long n){return n==null?null:n.toString();}
    private static Instant instant(Long n){return n==null?null:Instant.ofEpochMilli(n);}
    private static String requestHash(Row r){return digest("listing-refund-request:v1",r.id,r.commission,r.commissionVersion,r.commissionHash,r.deal,
        r.listing,r.company,r.side,money(r.amount),r.reason,r.actor,r.broker,r.requested);}
    private static String actualHash(Actual a){return digest("listing-actual-refund:v1",a.id,a.request,a.commission,a.approval,money(a.amount),a.refunded,
        a.registered,a.actor,a.broker,a.evidence,a.month);}
    private static Row row(java.sql.ResultSet r,int n)throws java.sql.SQLException{
        var result=new Row(r.getString("refund_request_id"),r.getString("commission_id"),r.getLong("commission_version"),r.getString("commission_data_hash"),
          r.getString("deal_id"),r.getLong("listing_id"),r.getLong("company_id"),r.getString("fee_side"),r.getBigDecimal("requested_amount_yuan"),
          r.getString("reason"),r.getLong("requested_by"),r.getLong("requested_broker"),r.getLong("requested_ms"),r.getString("request_data_hash"),
          r.getLong("version_no"),r.getString("status"),r.getString("approval_id"),r.getObject("approved_by",Long.class),r.getObject("approved_ms",Long.class),
          r.getString("decision_reason"),r.getString("decision_scope"),r.getString("approval_proof_hash"));
        if(!requestHash(result).equals(result.hash)||result.amount.signum()<=0)throw conflict();
        return result;
    }
    private static Actual actual(java.sql.ResultSet r,int n)throws java.sql.SQLException{
        var a=new Actual(r.getString("refund_id"),r.getString("refund_request_id"),r.getString("commission_id"),r.getString("approval_id"),
          r.getBigDecimal("amount_yuan"),r.getLong("refunded_ms"),r.getLong("registered_ms"),r.getLong("registered_by"),r.getLong("registered_broker"),
          r.getString("evidence_ref"),r.getString("refund_data_hash"),r.getString("performance_month"),r.getString("confirmation_id"),
          r.getObject("confirmed_ms",Long.class),new Verified(r.getString("verification_id"),r.getString("verification_source_kind"),r.getString("verification_source"),
          r.getString("verification_request_hash"),r.getString("verification_receipt_hash"),r.getLong("verification_verified_ms"),r.getLong("verification_valid_until_ms"),r.getString("verification_audit_hash")));
        if(!actualHash(a).equals(a.hash)||a.amount.signum()<=0||a.refunded>a.registered)throw conflict();return a;
    }
    private static List<Receipt> actions(JdbcTemplate jdbc,String request){
        return jdbc.query("""
            SELECT kind,refund_request_id,refund_id,decision_id,reviewed_version,resulting_version,fact_hash,result_status,operator_user_id,decided_ms
             FROM listing_commission_refund_action WHERE refund_request_id=? ORDER BY resulting_version
            """,(r,n)->new Receipt(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6),
                r.getString(7),r.getString(8),Long.toString(r.getLong(9)),Instant.ofEpochMilli(r.getLong(10))),request);
    }
    private static void requireAction(JdbcTemplate jdbc,Receipt receipt,String command){
        if(jdbc.queryForObject("SELECT COUNT(*) FROM listing_commission_refund_action WHERE decision_id=? AND command_hash=?",Integer.class,receipt.decisionId,command)!=1)throw conflict();
    }
    private static Fact validated(JdbcTemplate jdbc,Row r,boolean lock){
        var actuals=jdbc.query("SELECT * FROM listing_commission_refund_actual WHERE refund_request_id=?"+(lock?" FOR UPDATE":""),ListingCommissionRefundService::actual,r.id);
        if(actuals.size()>1)throw conflict();var a=actuals.isEmpty()?null:actuals.get(0);
        var acts=actions(jdbc,r.id);if(acts.size()!=r.version||acts.isEmpty())throw conflict();
        for(int i=0;i<acts.size();i++)if(acts.get(i).reviewedVersion()!=i||acts.get(i).resultingVersion()!=i+1)throw conflict();
        var first=acts.get(0);
        if(!"REFUND_REQUESTED".equals(first.kind)||!first.factHash.equals(r.hash)||!first.status.equals(PENDING)||first.refundId!=null||!first.operatorUserId.equals(Long.toString(r.actor))||first.decidedAt.toEpochMilli()!=r.requested)throw conflict();
        requireAction(jdbc,first,digest("refund-request-command:v1",r.commission,r.commissionVersion,r.commissionHash,r.deal,r.side,money(r.amount),r.reason));
        if(r.version==1){if(!PENDING.equals(r.status)||r.approval!=null||r.reviewer!=null||r.reviewed!=null||a!=null)throw conflict();return new Fact(r,a);}
        var reviewed=acts.get(1);boolean denied=REJECTED.equals(r.status);
        if(r.approval==null||r.reviewer==null||r.reviewed==null||r.reviewed<r.requested||r.reviewer==r.actor||r.proof==null
          ||!"STORE".equals(r.scope)||!reviewed.decisionId.equals(r.approval)||!reviewed.factHash.equals(r.hash)
          ||!reviewed.operatorUserId.equals(r.reviewer.toString())||reviewed.decidedAt.toEpochMilli()!=r.reviewed
          ||!(denied?"REFUND_REJECTED":"REFUND_APPROVED").equals(reviewed.kind)||!(denied?REJECTED:APPROVED).equals(reviewed.status))throw conflict();
        requireAction(jdbc,reviewed,digest("refund-decision-command:v1",false,r.id,1,r.hash,denied?"REJECT":"APPROVE",r.decisionReason));
        if(r.version==2){if(!(denied||APPROVED.equals(r.status))||a!=null)throw conflict();return new Fact(r,a);}
        if(a==null||!r.commission.equals(a.commission)||!r.id.equals(a.request)||!r.approval.equals(a.approval)||a.amount.compareTo(r.amount)>0||a.refunded<r.reviewed||a.registered<r.reviewed)throw conflict();
        var reg=acts.get(2);
        if(r.version!=3||!CONFIRMED.equals(r.status)||a.confirmed==null||a.confirmation==null||a.confirmed<a.registered||
            !"ACTUAL_REFUND_CONFIRMED".equals(reg.kind)||!CONFIRMED.equals(reg.status)||!a.id.equals(reg.refundId)||!a.hash.equals(reg.factHash)
            ||!a.confirmation.equals(reg.decisionId)||!reg.operatorUserId.equals(Long.toString(a.actor))||reg.decidedAt.toEpochMilli()!=a.confirmed)throw conflict();
        String command=digest("refund-register-command:v1",r.id,2,r.approval,r.commissionVersion,money(a.amount),a.refunded,a.evidence);
        requireAction(jdbc,reg,command);
        var q=query(r,a,command);var v=a.v;
        try{
            var kind=ListingCommissionRefundVerification.SourceKind.valueOf(v.kind);
            var proof=new ListingCommissionRefundVerification.Receipt(q,v.id,kind,v.source,"VERIFIED",v.requestHash,v.receiptHash,v.verified,v.until);
            ListingCommissionRefundVerification.require(proof,q,kind,a.registered,a.confirmed);
            if(!ListingCommissionRefundVerification.auditHash(proof).equals(v.audit))throw conflict();
        }catch(IllegalArgumentException|NullPointerException e){throw conflict();}
        return new Fact(r,a);
    }
    private static ListingCommissionRefundVerification.Query query(Row r,Actual a,String command){
        return new ListingCommissionRefundVerification.Query(r.commission,r.listing,r.deal,r.side,r.company,r.commissionVersion,r.commissionHash,
            r.id,2,r.hash,a.id,a.hash,money(a.amount),a.refunded,a.evidence,command);
    }
    private static List<Fact> facts(JdbcTemplate jdbc,String commission,boolean locked){
        var rows=jdbc.query("SELECT * FROM listing_commission_refund_request WHERE commission_id=? ORDER BY refund_request_id"+(locked?" FOR UPDATE":""),ListingCommissionRefundService::row,commission);
        return rows.stream().map(r->validated(jdbc,r,locked)).toList();
    }
    static String pendingHandoffDigest(JdbcTemplate jdbc,String commissionId,boolean lock){
        var original=ListingCommissionService.verifyHandoffTarget(jdbc,UUID.fromString(commissionId));
        var pending=facts(jdbc,commissionId,lock).stream().filter(f->!CONFIRMED.equals(f.row.status)&&!REJECTED.equals(f.row.status))
           .map(f->{
               if(!f.row.commission.equals(original.commissionId())||f.row.commissionVersion!=original.version()
                  ||!f.row.commissionHash.equals(original.commissionDataHash())||!f.row.deal.equals(original.signingId())
                  ||f.row.listing!=original.listingId()||f.row.company!=original.companyId()||!f.row.side.equals(original.feeSide()))throw conflict();
               return digest(f.row.id,f.row.version,f.row.hash,f.row.status,f.row.approval,f.row.proof,
                   f.actual==null?null:f.actual.id,f.actual==null?null:f.actual.hash);
           }).toList();
        return pending.isEmpty()?null:digest("listing-refund-pending-handoff:v1",commissionId,String.join(":",pending));
    }
    public static List<ConfirmedRefund> confirmedRefunds(JdbcTemplate jdbc,String commissionId,String commissionDataHash,long originalCommissionVersion){
        var origin=ListingCommissionService.refundReportOrigin(jdbc,commissionId);
        if(origin.target().version()!=originalCommissionVersion||!origin.target().commissionDataHash().equals(commissionDataHash))throw conflict();
        var result=new ArrayList<ConfirmedRefund>();BigDecimal total=ZERO;
        for(var f:facts(jdbc,commissionId,false)){if(!origin.voided())throw conflict();matches(origin,f);
            var r=f.row;if(r.commissionVersion!=originalCommissionVersion||!r.commissionHash.equals(commissionDataHash))throw conflict();
            if(CONFIRMED.equals(r.status)){var a=f.actual;total=total.add(a.amount);result.add(new ConfirmedRefund(a.id,r.id,a.confirmation,r.version,a.amount.setScale(2),a.confirmed));}
        }
        if(total.compareTo(origin.amountYuan())>0)throw conflict();return List.copyOf(result);
    }
    static String confirmedRefundFeeSide(JdbcTemplate jdbc,String signing,String confirmationId){
        var candidates=jdbc.query("""
            SELECT r.commission_id,r.commission_version,r.commission_data_hash,r.fee_side
              FROM listing_commission_refund_actual a JOIN listing_commission_refund_request r ON r.refund_request_id=a.refund_request_id
              JOIN listing_commission_side c ON c.commission_id=r.commission_id AND c.signing_id=r.deal_id AND c.fee_side=r.fee_side
             WHERE a.confirmation_id=? AND r.deal_id=? AND c.version_no=r.commission_version AND c.data_hash=r.commission_data_hash AND c.status='CONFIRMED'
            """,(s,n)->List.of(s.getString(1),s.getString(2),s.getString(3),s.getString(4)),confirmationId,signing);
        if(candidates.size()!=1)throw conflict();var c=candidates.get(0);
        if(confirmedRefunds(jdbc,c.get(0),c.get(2),Long.parseLong(c.get(1))).stream().filter(f->f.confirmationId.equals(confirmationId)).count()!=1)throw conflict();
        return c.get(3);
    }
    private Fact load(String id,boolean lock){
        id(id);var rows=jdbc.query("SELECT * FROM listing_commission_refund_request WHERE refund_request_id=?"+(lock?" FOR UPDATE":""),ListingCommissionRefundService::row,id);
        if(rows.size()!=1)throw denied();return validated(jdbc,rows.get(0),lock);
    }
    private static void matches(ListingCommissionService.RefundOrigin o,Fact fact){
        var t=o.target();var r=fact.row;
        if(!r.commission.equals(t.commissionId())||r.commissionVersion!=t.version()||!r.commissionHash.equals(t.commissionDataHash())
             ||!r.deal.equals(t.signingId())||r.listing!=t.listingId()||r.company!=t.companyId()||!r.side.equals(t.feeSide())
             ||r.requested<o.confirmedMs()||r.amount.compareTo(o.amountYuan())>0||fact.actual!=null&&!fact.actual.month.equals(o.performanceMonth()))throw conflict();
    }
    private Balance balance(ListingCommissionService.RefundOrigin o,boolean lock){
        BigDecimal confirmed=ZERO,reserved=ZERO;
        for(var f:facts(jdbc,o.target().commissionId(),lock)){
            matches(o,f);
            if(CONFIRMED.equals(f.row.status))confirmed=confirmed.add(f.actual.amount);
            else if(reserves(f.row.status))reserved=reserved.add(f.row.amount);
        }
        if(confirmed.add(reserved).compareTo(o.amountYuan())>0)throw conflict();
        return new Balance(confirmed,reserved);
    }
    private static byte[] random(int size){byte[] b=new byte[size];new java.security.SecureRandom().nextBytes(b);return b;}
    private String cursor(String value,boolean encrypt,Mode mode,long company,String commission){
        if(value==null)return null;
        try{
            var cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            var key=new javax.crypto.spec.SecretKeySpec(cursorSecret,"AES");
            byte[] nonce,body;
            if(encrypt){nonce=random(12);body=value.getBytes(StandardCharsets.US_ASCII);}
            else{if(value.length()>256||!value.matches("[A-Za-z0-9_-]+"))throw invalid();byte[] bytes=Base64.getUrlDecoder().decode(value);if(bytes.length!=64)throw invalid();nonce=Arrays.copyOf(bytes,12);body=Arrays.copyOfRange(bytes,12,bytes.length);}
            cipher.init(encrypt?javax.crypto.Cipher.ENCRYPT_MODE:javax.crypto.Cipher.DECRYPT_MODE,key,new javax.crypto.spec.GCMParameterSpec(128,nonce));
            cipher.updateAAD(("commission-refund-queue:v1:"+company+":"+AuthzRequestScope.actorId()+":"+mode+":"+Objects.toString(commission,"")).getBytes(StandardCharsets.US_ASCII));
            byte[] result=cipher.doFinal(body);
            if(encrypt)return Base64.getUrlEncoder().withoutPadding().encodeToString(java.nio.ByteBuffer.allocate(nonce.length+result.length).put(nonce).put(result).array());
            String id=new String(result,StandardCharsets.US_ASCII);id(id);return id;
        }catch(java.security.GeneralSecurityException|IllegalArgumentException e){throw invalid();}
    }
    private static long company(Mode mode){AuthzRequestScope.requireOperation(mode.operation());Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);if(company==null||company<=0)throw denied();return company;}
    private ListingCommissionRefundAuthority authority(){var a=authorities.getIfAvailable();if(a==null)throw unavailable();return a;}
    private record Access(ListingCommissionService.RefundOrigin origin,ListingCommissionAuthority.Handler handler,Fact fact,Target target,ListingCommissionRefundAuthority.Prepared proof){}
    private static Target target(Mode mode,ListingCommissionService.RefundOrigin origin,ListingCommissionAuthority.Handler handler,Fact f){
        var t=origin.target();var r=f==null?null:f.row;var a=f==null?null:f.actual;
        return new Target(mode,t.listingId(),t.commissionId(),t.version(),t.commissionDataHash(),t.companyId(),t.feeSide(),handler.actor(),handler.broker(),
          r==null?null:r.id,r==null?0:r.version,r==null?null:r.hash,a==null?null:a.id,a==null?null:a.hash);
    }
    private Access access(Mode mode,String commission,Fact f){
        id(commission);long company=company(mode);
        var o=commissions.refundOrigin(UUID.fromString(commission),false);if(o.target().companyId()!=company)throw denied();
        if(f!=null)matches(o,f);
        var h=commissions.refundHandler(o,false);
        if(h==null)throw denied();
        if(mode.own()&&(h.actor()!=AuthzRequestScope.actorId()||!Objects.equals(h.broker(),AuthzRequestScope.businessIdentity("BROKER"))))throw denied();
        var t=target(mode,o,h,f);var proof=authority().prepare(t);if(proof==null)throw denied();
        authority().requireCurrent(proof,t);return new Access(o,h,f,t,proof);
    }
    /** 原房、原佣金、退款流水统一串行；跨域签名必须已经在锁外取得。 */
    private Access locked(Access before){
        var t=before.target;
        ListingCommissionService.lockListingFact(jdbc,t.listingId());
        var o=commissions.refundOrigin(UUID.fromString(t.commissionId()),true);
        var h=commissions.refundHandler(o,false);
        var f=before.fact==null?null:load(before.fact.row.id,true);
        if(!o.equals(before.origin)||!Objects.equals(h,before.handler)||!Objects.equals(f,before.fact)
            ||!target(t.mode(),o,h,f).equals(t))throw conflict();
        if(f!=null)matches(o,f);
        company(t.mode());authority().requireCurrent(before.proof,t);return before;
    }
    private void writable(Access a){
        if(!Objects.equals(a.handler,commissions.refundHandler(a.origin,true)))throw denied();
        authority().requireCurrent(a.proof,a.target);
    }
    private void finalGuard(Access a){
        company(a.target.mode());authority().requireCurrent(a.proof,a.target);
        if(!Objects.equals(a.handler,commissions.refundHandler(a.origin,false)))throw denied();
    }
    // 本轮用户确认前只在隔离候选使用明确保守准入；实际业务选择收敛在此处。
    private static boolean reserves(String status){return APPROVED.equals(status);}
    private boolean eligible(ListingCommissionService.RefundOrigin o){return o.voided();} // 退款准入最终按用户确认的例外边界。
    private Action action(long actor,String request){
        var items=jdbc.query("""
          SELECT command_hash,kind,refund_request_id,refund_id,decision_id,reviewed_version,resulting_version,fact_hash,result_status,operator_user_id,decided_ms
           FROM listing_commission_refund_action WHERE operator_user_id=? AND request_id=?
          """,(r,n)->new Action(r.getString(1),new Receipt(r.getString(2),r.getString(3),r.getString(4),r.getString(5),
             r.getLong(6),r.getLong(7),r.getString(8),r.getString(9),Long.toString(r.getLong(10)),Instant.ofEpochMilli(r.getLong(11)))),actor,request);
        if(items.size()>1)throw conflict();return items.isEmpty()?null:items.get(0);
    }
    private Receipt replay(Access a,String request,String commandHash){
        var old=action(AuthzRequestScope.actorId(),request);if(old==null)return null;
        if(!old.command.equals(commandHash)||a.fact!=null&&!a.fact.row.id.equals(old.receipt.refundRequestId))throw conflict();
        var row=load(old.receipt.refundRequestId,false);matches(a.origin,row);finalGuard(a);return old.receipt;
    }
    private Receipt record(String requestId,String commandHash,String kind,String request,String actual,String decision,long previous,String factHash,String state,long now){
        long actor=AuthzRequestScope.actorId();
        if(jdbc.update("""
            INSERT INTO listing_commission_refund_action(decision_id,operator_user_id,request_id,command_hash,kind,refund_request_id,refund_id,
             reviewed_version,resulting_version,fact_hash,result_status,decided_ms) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """,decision,actor,requestId,commandHash,kind,request,actual,previous,previous+1,factHash,state,now)!=1)throw conflict();
        return new Receipt(kind,request,actual,decision,previous,previous+1,factHash,state,Long.toString(actor),Instant.ofEpochMilli(now));
    }
    public Receipt request(String commission,Request in){
        if(in==null)throw invalid();command(in.requestId);version(in.expectedCommissionVersion);hash(in.commissionDataHash);id(in.dealId);reason(in.reason);
        BigDecimal requested=amount(in.requestedAmountYuan);if(!Set.of("BUYER","SELLER").contains(in.feeSide))throw invalid();
        var access=access(Mode.REQUEST_OWN,commission,null);
        String commandHash=digest("refund-request-command:v1",commission,in.expectedCommissionVersion,in.commissionDataHash,in.dealId,in.feeSide,money(requested),in.reason);
        return tx.execute(st->{
            var a=locked(access);var o=a.origin;var t=o.target();
            var replay=replay(a,in.requestId,commandHash);if(replay!=null)return replay;
            if(!eligible(o)||t.version()!=in.expectedCommissionVersion||!t.commissionDataHash().equals(in.commissionDataHash)||!t.signingId().equals(in.dealId)||!t.feeSide().equals(in.feeSide))throw conflict();
            writable(a);var balance=balance(o,true);if(requested.compareTo(balance.available(o.amountYuan()))>0)throw conflict();
            long now=System.currentTimeMillis();String requestId=uuid();
            var row=new Row(requestId,commission,t.version(),t.commissionDataHash(),t.signingId(),t.listingId(),t.companyId(),t.feeSide(),requested,in.reason,
                a.handler.actor(),a.handler.broker(),now,"",1,PENDING,null,null,null,null,null,null);
            String hash=requestHash(row);
            if(jdbc.update("""
                INSERT INTO listing_commission_refund_request(refund_request_id,commission_id,commission_version,commission_data_hash,deal_id,listing_id,company_id,
                    fee_side,requested_amount_yuan,reason,requested_by,requested_broker,requested_ms,request_data_hash,version_no,status)
                 VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?)
                """,requestId,commission,t.version(),t.commissionDataHash(),t.signingId(),t.listingId(),t.companyId(),t.feeSide(),requested,in.reason,
                  a.handler.actor(),a.handler.broker(),now,hash,PENDING)!=1)throw conflict();
            var receipt=record(in.requestId,commandHash,"REFUND_REQUESTED",requestId,null,uuid(),0,hash,PENDING,now);finalGuard(a);return receipt;
        });
    }
    private boolean reviewer(Access a){return a.fact!=null&&PENDING.equals(a.fact.row.status)&&AuthzRequestScope.actorId()!=a.handler.actor()
        &&AuthzRequestScope.actorId()!=a.fact.row.actor&&a.proof.reviewEligible();}
    public Receipt decision(String request,Decision in){
        if(in==null)throw invalid();command(in.requestId);version(in.expectedVersion);hash(in.refundRequestHash);
        if(!Set.of("APPROVE","REJECT").contains(in.decision))throw invalid();
        boolean approve="APPROVE".equals(in.decision);
        if(!approve||in.reason!=null)reason(in.reason);
        var f=load(request,false);var access=access(Mode.REVIEW_STORE,f.row.commission,f);
        String commandHash=digest("refund-decision-command:v1",false,request,in.expectedVersion,in.refundRequestHash,in.decision,in.reason);
        return tx.execute(st->{
            var a=locked(access);var r=a.fact.row;var old=replay(a,in.requestId,commandHash);if(old!=null)return old;
            if(!eligible(a.origin)||!reviewer(a)||r.version!=in.expectedVersion||!r.hash.equals(in.refundRequestHash))throw conflict();
            writable(a);var balance=balance(a.origin,true);if(approve&&!reserves(r.status)&&r.amount.compareTo(balance.available(a.origin.amountYuan()))>0)throw conflict();
            long now=System.currentTimeMillis();String decisionId=uuid();
            String state=approve?APPROVED:REJECTED;
            if(jdbc.update("""
                UPDATE listing_commission_refund_request SET approval_id=?,approved_by=?,approved_ms=?,decision_reason=?,decision_scope=?,
                  approval_proof_hash=?,status=?,version_no=version_no+1
                  WHERE refund_request_id=? AND version_no=? AND status=?
                """,decisionId,AuthzRequestScope.actorId(),now,in.reason,"STORE",a.proof.proofHash(),state,r.id,r.version,PENDING)!=1)throw conflict();
            var receipt=record(in.requestId,commandHash,approve?"REFUND_APPROVED":"REFUND_REJECTED",r.id,null,decisionId,r.version,r.hash,state,now);finalGuard(a);return receipt;
        });
    }
    public Receipt register(String request,Registration in){
        if(in==null||in.refundedAt==null)throw invalid();command(in.requestId);version(in.expectedVersion);version(in.expectedCommissionVersion);
        id(in.refundApprovalId);BigDecimal actualAmount=amount(in.amountYuan);
        if(in.evidenceRef==null||!in.evidenceRef.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))throw invalid();
        long refunded;try{refunded=in.refundedAt.toEpochMilli();}catch(ArithmeticException e){throw invalid();}
        var f=load(request,false);var access=access(Mode.REGISTER_OWN,f.row.commission,f);
        String commandHash=digest("refund-register-command:v1",request,in.expectedVersion,in.refundApprovalId,in.expectedCommissionVersion,money(actualAmount),refunded,in.evidenceRef);
        long started=System.currentTimeMillis();var r=f.row;
        // 先检查已存在原键；任何成功重放均不再次外查。
        if(action(AuthzRequestScope.actorId(),in.requestId)!=null)return tx.execute(st->{
            var a=locked(access);var old=replay(a,in.requestId,commandHash);if(old==null)throw conflict();return old;
        });
        if(!eligible(access.origin)||!APPROVED.equals(r.status)||r.version!=in.expectedVersion||!r.approval.equals(in.refundApprovalId)
            ||r.commissionVersion!=in.expectedCommissionVersion||actualAmount.compareTo(r.amount)>0||refunded<r.reviewed||refunded>started)throw conflict();
        if(jdbc.queryForObject("SELECT COUNT(*) FROM listing_commission_refund_actual WHERE commission_id=? AND evidence_ref=?",Integer.class,r.commission,in.evidenceRef)!=0)throw conflict();
        String actualId=uuid();var candidate=new Actual(actualId,r.id,r.commission,r.approval,actualAmount,refunded,started,access.handler.actor(),access.handler.broker(),
            in.evidenceRef,"",access.origin.performanceMonth(),null,null,null);
        String dataHash=actualHash(candidate);
        var actual=new Actual(actualId,r.id,r.commission,r.approval,actualAmount,refunded,started,access.handler.actor(),access.handler.broker(),
            in.evidenceRef,dataHash,access.origin.performanceMonth(),null,null,null);
        var q=query(r,actual,commandHash);
        var port=verification.getIfAvailable();if(port==null)throw unavailable();var kind=port.sourceKind();
        final ListingCommissionRefundVerification.Receipt proof;
        try{proof=port.query(q);}catch(RuntimeException e){throw unavailable();}
        ListingCommissionRefundVerification.require(proof,q,kind,started,System.currentTimeMillis());
        return tx.execute(st->{
            var a=locked(access);var old=replay(a,in.requestId,commandHash);if(old!=null)return old;
            writable(a);balance(a.origin,true);
            if(jdbc.queryForObject("SELECT COUNT(*) FROM listing_commission_refund_actual WHERE commission_id=? AND evidence_ref=?",Integer.class,r.commission,in.evidenceRef)!=0)throw conflict();
            long now=System.currentTimeMillis();ListingCommissionRefundVerification.require(proof,q,kind,started,now);
            String confirmation=uuid();
            try{
                if(jdbc.update("""
                    INSERT INTO listing_commission_refund_actual(refund_id,refund_request_id,commission_id,approval_id,amount_yuan,refunded_ms,registered_ms,
                        registered_by,registered_broker,evidence_ref,refund_data_hash,performance_month,confirmation_id,confirmed_ms,
                        verification_id,verification_source_kind,verification_source,verification_request_hash,verification_receipt_hash,
                        verification_verified_ms,verification_valid_until_ms,verification_audit_hash)
                      VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,actualId,r.id,r.commission,r.approval,actualAmount,refunded,started,a.handler.actor(),a.handler.broker(),in.evidenceRef,dataHash,
                    a.origin.performanceMonth(),confirmation,now,proof.verificationId(),kind.name(),proof.source(),proof.requestHash(),proof.sourceReceiptHash(),
                    proof.verifiedAtMs(),proof.validUntilMs(),ListingCommissionRefundVerification.auditHash(proof))!=1)throw conflict();
            }catch(org.springframework.dao.DuplicateKeyException e){throw conflict();}
            if(jdbc.update("UPDATE listing_commission_refund_request SET version_no=version_no+1,status=? WHERE refund_request_id=? AND version_no=? AND status=?",CONFIRMED,r.id,r.version,APPROVED)!=1)throw conflict();
            var receipt=record(in.requestId,commandHash,"ACTUAL_REFUND_CONFIRMED",r.id,actualId,confirmation,r.version,dataHash,CONFIRMED,now);
            outbox.append(SalesBusinessEvent.Kind.COMMISSION_REFUNDED,a.origin.target().signingId(),confirmation,now);
            finalGuard(a);ListingCommissionRefundVerification.require(proof,q,kind,started,System.currentTimeMillis());return receipt;
        });
    }
    private Item item(Access a,boolean history){
        var r=a.fact.row;var actual=a.fact.actual;var t=a.origin.target();boolean own=a.target.mode().own();var balance=balance(a.origin,false);
        boolean approve=!own&&eligible(a.origin)&&reviewer(a)&&AuthzRequestScope.hasOperation(REVIEW);
        return new Item(r.id,r.commission,r.deal,Long.toString(r.listing),r.side,r.version,r.status,r.commissionVersion,r.commissionHash,
            money(a.origin.amountYuan()),money(r.amount),r.hash,r.reason,Long.toString(r.actor),Instant.ofEpochMilli(r.requested),REJECTED.equals(r.status)?null:r.approval,str(r.reviewer),instant(r.reviewed),
            r.decisionReason,r.scope,actual==null?null:actual.id,actual==null?null:money(actual.amount),actual==null?null:Instant.ofEpochMilli(actual.refunded),
            actual==null?null:Instant.ofEpochMilli(actual.registered),actual==null?null:Long.toString(actual.actor),actual==null?null:actual.evidence,actual==null?null:actual.hash,
            actual==null?null:actual.confirmation,actual==null?null:instant(actual.confirmed),
            actual==null?null:"VERIFIED",actual==null?null:actual.v.id,actual==null?null:actual.v.source,actual==null?null:actual.v.kind,
            actual==null?null:actual.v.requestHash,actual==null?null:actual.v.receiptHash,actual==null?null:actual.v.audit,actual==null?null:instant(actual.v.verified),
            money(balance.confirmed),money(balance.available(a.origin.amountYuan())),money(balance.reserved),money(a.origin.amountYuan().subtract(balance.confirmed)),
            a.origin.performanceMonth(),a.origin.voided(),Long.toString(a.handler.actor()),Long.toString(a.handler.broker()),
            approve,own&&eligible(a.origin)&&APPROVED.equals(r.status)&&AuthzRequestScope.hasOperation(REGISTER),history?actions(jdbc,r.id):List.of());
    }
    public Item detail(String request,Mode mode){
        if(!Set.of(Mode.READ_OWN,Mode.READ_STORE).contains(mode))throw invalid();
        var f=load(request,false);return item(access(mode,f.row.commission,f),true);
    }
    private static int limit(int n){if(n<1||n>20)throw invalid();return n;}
    public Page queue(Mode mode,int limit,String before){
        limit(limit);if(!Set.of(Mode.READ_OWN,Mode.READ_STORE).contains(mode))throw invalid();
        long company=company(mode);String seek=cursor(before,false,mode,company,null);
        var ids=jdbc.queryForList("SELECT refund_request_id FROM listing_commission_refund_request WHERE company_id=?"
          +(seek==null?"":" AND refund_request_id<?")+" ORDER BY refund_request_id DESC LIMIT "+(limit+1),String.class,seek==null?new Object[]{company}:new Object[]{company,seek});
        var items=new ArrayList<Item>();String last=null;
        for(int i=0;i<Math.min(limit,ids.size());i++){last=ids.get(i);try{items.add(detail(last,mode));}catch(AuthzException e){if(e.code()!=AuthzErrorCode.PERMISSION_DENIED)throw e;}}
        return new Page(items,ids.size()>limit?cursor(last,true,mode,company,null):null);
    }
    public Account account(String commission,int limit,String before){
        limit(limit);var a=access(Mode.READ_OWN,commission,null);var o=a.origin;var balance=balance(o,false);
        String seek=cursor(before,false,Mode.READ_OWN,o.target().companyId(),commission);
        var rows=jdbc.query("SELECT * FROM listing_commission_refund_request WHERE commission_id=?"
            +(seek==null?"":" AND refund_request_id<?")+" ORDER BY refund_request_id DESC LIMIT "+(limit+1),ListingCommissionRefundService::row,seek==null?new Object[]{commission}:new Object[]{commission,seek});
        var items=new ArrayList<Item>();String last=null;
        for(int i=0;i<Math.min(limit,rows.size());i++){var f=validated(jdbc,rows.get(i),false);matches(o,f);last=f.row.id;items.add(item(new Access(o,a.handler,f,a.target,a.proof),true));}
        var t=o.target();return new Account(t.commissionId(),t.signingId(),t.feeSide(),t.version(),t.commissionDataHash(),money(o.amountYuan()),
           money(balance.confirmed),money(balance.available(o.amountYuan())),money(balance.reserved),money(o.amountYuan().subtract(balance.confirmed)),
           o.performanceMonth(),o.voided(),eligible(o)&&balance.available(o.amountYuan()).signum()>0&&AuthzRequestScope.hasOperation(REQUEST),
           items,rows.size()>limit?cursor(last,true,Mode.READ_OWN,o.target().companyId(),commission):null);
    }
}
