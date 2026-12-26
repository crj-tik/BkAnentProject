package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Customer 的真正本库 CAS；没有全案批准后提交和普通业务可见围栏，不得把它导出为应用端。 */
final class CustomerHrResponsibilityCas {
    static final String PURPOSE="bkanent:marketing-to-customer:hr-case-effective-cas:v1";
    enum Kind { PROFILE, INQUIRY, PROJECT }
    record LocalItem(Kind kind,long id,long profile,long oldBroker,long profileIdentityRevision,String itemVersion) {
        LocalItem {
            if (kind==null || id<1 || profile<1 || oldBroker<1 || profileIdentityRevision<0 || !hash(itemVersion)
                    || kind==Kind.PROFILE && id!=profile) throw deny();
        }
    }
    record LocalCut(String sourceDigest,List<LocalItem> items) {
        LocalCut { if (!hash(sourceDigest) || items==null) throw deny(); items=List.copyOf(items); }
    }
    // 实际生命周期权威必须在同一可写 SERIALIZABLE 事务重算、已锁完整原件，缺账、分页遗漏或未知不得返回成功。
    interface LocalAuthority { LocalCut lockAndRecheck(Target exact,String expectedSourceDigest); }
    record CommitOrder(Target target,String decision,String source,String preparedReceipt,UserSeal activation,UUID nonce,
            long issued,long expires,String keyId,String signature) {
        CommitOrder {
            if (target==null || nonce==null || activation==null || !hash(decision) || !hash(source) || !hash(preparedReceipt)) throw deny();
        }
        byte[] bytes() {
            return (target.binding()+"\n"+decision+"\n"+source+"\n"+preparedReceipt+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId+"\n"
                    +new String(activation.bytes(),StandardCharsets.US_ASCII)+"\n"+activation.signature()).getBytes(StandardCharsets.US_ASCII);
        }
        void verify(Pin marketing,Pin auth,Instant now) {
            try {
                if (issued<=0 || issued>now.getEpochSecond() || expires<=now.getEpochSecond() || expires-issued>8
                        || marketing==null || auth==null || marketing.key().equals(auth.key()) || !marketing.id().equals(keyId) || signature==null ||
                        !ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),marketing.key())
                        || activation.issued()>issued || activation.recipientBroker()<1 || activation.actor()==target.source().outgoing()
                        || activation.actor()==target.source().receiver()) throw deny();
                // 历史 ACTIVATE 签名只在真实已提交同案的营销执行命令内可核；不能拿来发起新移交。
                activation.verify(Action.ACTIVATE,target,activation.request(),activation.actor(),activation.originalRequestDigest(),
                        activation.previousStep(),auth,Instant.ofEpochSecond(activation.issued()));
            } catch (IllegalArgumentException bad) { throw deny(); }
        }
    }
    record PrepareOrder(Target target,String decision,String source,UserSeal review,UUID nonce,long issued,long expires,String keyId,String signature) {
        private static final String PURPOSE="bkanent:marketing-to-customer:hr-case-prepare-cas:v1";
        PrepareOrder { if (target==null || review==null || nonce==null || !hash(decision) || !hash(source)) throw deny(); }
        byte[] bytes() { return (target.binding()+"\n"+decision+"\n"+source+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId+"\n"
                +new String(review.bytes(),StandardCharsets.US_ASCII)+"\n"+review.signature()).getBytes(StandardCharsets.US_ASCII); }
        void verify(Pin marketing,Pin auth,Instant now) {
            try {
                if (issued<=0 || issued>now.getEpochSecond() || expires<=now.getEpochSecond() || expires-issued>8 || !marketing.id().equals(keyId)
                        || signature==null || review.actor()==target.source().outgoing() || review.actor()==target.source().receiver()
                        || !HrHandoffCompletionEvidence.digest(review.action().name()+"\n"+target.binding()+"\n"+review.actor()+"\n"
                             +review.request()+"\n"+review.previousStep()).equals(decision)
                        || !ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),marketing.key())) throw deny();
                review.verify(Action.INDEPENDENT_REVIEW,target,review.request(),review.actor(),review.originalRequestDigest(),review.previousStep(),auth,now);
            } catch (IllegalArgumentException bad) { throw deny(); }
        }
    }
    private record Prepared(String target,String decision,String source,String localRows,String receipt) { }
    private final JdbcTemplate jdbc;
    private final long company;
    private final Pin marketing,auth;
    private final LocalAuthority capture;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final CustomerHrCaseBusinessFence nativeFence;
    CustomerHrResponsibilityCas(JdbcTemplate jdbc,long company,Pin marketing,Pin auth,LocalAuthority capture,Clock clock) {
        this(jdbc,company,marketing,auth,capture,clock,null);
    }
    CustomerHrResponsibilityCas(JdbcTemplate jdbc,long company,Pin marketing,Pin auth,LocalAuthority capture,Clock clock,CustomerHrCaseBusinessFence nativeFence) {
        this.nativeFence=nativeFence;
        if (company<1 || marketing==null || auth==null || marketing.key().equals(auth.key())) throw deny();
        this.jdbc=Objects.requireNonNull(jdbc); this.company=company; this.marketing=marketing; this.auth=auth;
        this.capture=Objects.requireNonNull(capture); this.clock=Objects.requireNonNull(clock);
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE); tx.setTimeout(4);
    }
    String prepare(PrepareOrder o) {
        if (o==null || o.target().source().company()!=company || TransactionSynchronizationManager.isActualTransactionActive()) throw deny();
        o.verify(marketing,auth,clock.instant());
        try { return Objects.requireNonNull(tx.execute(status->{
            var t=o.target();var adm=nativeFence==null?null:nativeFence.nativeAdmission();
            if(adm!=null){adm.start(t);adm.checkReceiver(t);}
            var prior=prepared(t);long captureStarted=System.nanoTime();
            var rows=capture.lockAndRecheck(t,o.source());
            long captureNanos=System.nanoTime()-captureStarted;
            if (rows==null || !rows.sourceDigest().equals(o.source())) throw conflict();
            if(rows.items().size()>com.bkanent.common.authz.HrHandoffJdbcPages.PAGE_SIZE)
                org.slf4j.LoggerFactory.getLogger(CustomerHrResponsibilityCas.class).info(
                        "HR_CUSTOMER_PREPARE_CAPTURE_TIMING elapsed_ms={}",captureNanos/1_000_000);
            String localRows=localRowsDigest(rows);
            var id=HrHandoffCompletionEvidence.digest("customer-prepare-no-effect:v1\n"+t.binding()+"\n"+o.decision()+"\n"+o.source()+"\n"+localRows);
            var wanted=new Prepared(t.binding(),o.decision(),o.source(),localRows,id);
            if (prior!=null && !prior.equals(wanted)) throw conflict();
            long reservationStarted=System.nanoTime();
            if (prior==null) {
                updateOne("INSERT INTO customer_hr_case_prepared(case_ref,version_no,target_digest,approved_digest,source_digest,local_rows_digest,receipt_id) VALUES(?,?,?,?,?,?,?)",
                        t.source().caseRef().toString(),t.version(),t.binding(),o.decision(),o.source(),localRows,id);
                reserveOriginal(t,rows);
            }
            if(adm!=null)adm.hold(t,id);
            requireReservations(t,rows);
            o.verify(marketing,auth,clock.instant());
            if(rows.items().size()>com.bkanent.common.authz.HrHandoffJdbcPages.PAGE_SIZE)
                org.slf4j.LoggerFactory.getLogger(CustomerHrResponsibilityCas.class).info(
                        "HR_CUSTOMER_PREPARE_TIMING capture_ms={} reservation_ms={}",captureNanos/1_000_000,(System.nanoTime()-reservationStarted)/1_000_000);
            return id;
        })); } catch (DataAccessException|TransactionException failure) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    }
    String apply(CommitOrder order) {
        if (order==null || order.target().source().company()!=company || TransactionSynchronizationManager.isActualTransactionActive()) throw deny();
        order.verify(marketing,auth,clock.instant());
        try { return Objects.requireNonNull(tx.execute(status->write(order))); }
        catch (DataAccessException|TransactionException failure) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    }
    private String write(CommitOrder o) {
        var t=o.target(); var ref=t.source().caseRef().toString(); long version=t.version();
        var adm=nativeFence==null?null:nativeFence.nativeAdmission();
        if(adm!=null)adm.start(t);
        var key=HrHandoffCompletionEvidence.digest("customer-actual-owner-cas:v1\n"+t.binding()+"\n"+o.decision()+"\n"+o.source()
                +"\n"+o.preparedReceipt()+"\n"+o.activation().recipientBroker());
        var p=prepared(t);
        if (p==null || !p.target().equals(t.binding()) || !p.decision().equals(o.decision()) || !p.source().equals(o.source())
                || !p.receipt().equals(o.preparedReceipt())) throw conflict();
        var past=jdbc.query("SELECT target_digest,decision_digest,source_digest,receipt_id FROM customer_hr_case_effect WHERE case_ref=? AND version_no=? FOR UPDATE",
                (r,n)->List.of(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),ref,version);
        if (!past.isEmpty()) {
            if (!past.equals(List.of(List.of(t.binding(),o.decision(),o.source(),key)))) throw conflict();
            o.verify(marketing,auth,clock.instant()); return key;
        }
        if(adm!=null){adm.require(t,o.preparedReceipt());adm.checkReceiver(t);}
        var cut=capture.lockAndRecheck(t,o.source());
        if (cut==null || !o.source().equals(cut.sourceDigest()) || !p.localRows().equals(localRowsDigest(cut))) throw conflict();
        requireReservations(t,cut);
        var ordered=cut.items().stream().sorted(Comparator.comparing(LocalItem::kind).thenComparingLong(LocalItem::id)).toList();
        var profiles=new HashMap<Long,LocalItem>(); var inquiries=new HashSet<Long>();
        for (var item:ordered) {
            if (item.oldBroker()==o.activation().recipientBroker()) throw conflict();
            if (item.kind()==Kind.PROFILE) {
                if (profiles.put(item.id(),item)!=null) throw conflict();
            } else if(item.kind()==Kind.INQUIRY) {
                var profile=profiles.get(item.profile());
                if (!inquiries.add(item.id()) || profile==null || profile.profileIdentityRevision()!=item.profileIdentityRevision()
                        || profile.oldBroker()!=item.oldBroker()) throw conflict();
            }
        }
        updateOne("INSERT INTO customer_hr_case_effect(case_ref,version_no,target_digest,decision_digest,source_digest,receipt_id) VALUES(?,?,?,?,?,?)",
                ref,version,t.binding(),o.decision(),o.source(),key);
        for (var item:ordered) {
            // 同一事务先写围栏后改双资源现经办。不能拿已经写入的业务字段向任一操作者提前开放。
            updateOne("INSERT INTO customer_hr_case_fence(case_ref,version_no,resource_kind,resource_id,original_owner,original_broker,next_owner,next_broker) VALUES(?,?,?,?,?,?,?,?)",
                    ref,version,item.kind().name(),item.id(),t.source().outgoing(),item.oldBroker(),t.source().receiver(),o.activation().recipientBroker());
            applyOriginalItem(jdbc,t,company,o.activation().recipientBroker(),clock,item);
        }
        o.verify(marketing,auth,clock.instant()); return key;
    }
    // 旧整域和已提交局部页共用同一原档/原询单/原楼盘CAS，原首位、原店、源身份和原期限均不改。
    static void applyOriginalItem(JdbcTemplate jdbc,Target t,long company,long nextBroker,Clock clock,LocalItem item){
        if(jdbc==null||t==null||clock==null||item==null||company!=t.source().company()||nextBroker<=0
                ||item.oldBroker()==nextBroker||!TransactionSynchronizationManager.isActualTransactionActive()
                ||TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw conflict();
        if (item.kind()==Kind.PROFILE) oneActual(jdbc,"""
                UPDATE customer_profile SET owner_user_id=?,broker_id=?,updated_at=updated_at
                WHERE id=? AND owner_user_id=? AND broker_id=? AND identity_revision=? AND deleted=0
                  AND EXISTS (SELECT 1 FROM customer_profile_original_store origin WHERE origin.profile_id=customer_profile.id
                   AND origin.company_id=? AND origin.store_org_id=? AND origin.initial_identity_revision<=customer_profile.identity_revision)
                """,t.source().receiver(),nextBroker,item.id(),t.source().outgoing(),item.oldBroker(),item.profileIdentityRevision(),company,t.originalStore());
        else if(item.kind()==Kind.INQUIRY) oneActual(jdbc,"""
                UPDATE customer_listing_inquiry SET owner_user_id=?,broker_id=?,updated_at=updated_at
                WHERE id=? AND customer_id=? AND owner_user_id=? AND broker_id=? AND deleted=0 AND status IN ('OPEN','FOLLOWING')
                  AND EXISTS (SELECT 1 FROM customer_inquiry_day_store_origin origin WHERE origin.inquiry_id=customer_listing_inquiry.id
                   AND origin.company_id=? AND origin.listing_id=customer_listing_inquiry.listing_id)
                """,t.source().receiver(),nextBroker,item.id(),item.profile(),t.source().outgoing(),item.oldBroker(),company);
        else {
            // 原首位不动；首次交接显式建立当前行，此前独立转入的关系按当前版本进行同案 CAS。
            long previous=item.profileIdentityRevision(),next=Math.addExact(previous,1);
            if(previous==1)oneActual(jdbc,"""
                INSERT INTO customer_buyer_project_current(first_inquiry_id,current_actor,current_broker,relation_version,updated_ms)
                SELECT first_inquiry_id,?,?,?,? FROM customer_buyer_project_relationship
                WHERE first_inquiry_id=? AND first_source_profile_id=? AND first_company=? AND first_store=?
                """,t.source().receiver(),nextBroker,next,clock.millis(),item.id(),item.profile(),company,t.originalStore());
            else oneActual(jdbc,"""
                UPDATE customer_buyer_project_current SET current_actor=?,current_broker=?,relation_version=?,updated_ms=?
                WHERE first_inquiry_id=? AND current_actor=? AND current_broker=? AND relation_version=?
                """,t.source().receiver(),nextBroker,next,clock.millis(),item.id(),t.source().outgoing(),item.oldBroker(),previous);
        }
    }
    private static void oneActual(JdbcTemplate jdbc,String sql,Object... args){if(jdbc.update(sql,args)!=1)throw conflict();}
    private Prepared prepared(Target t) {
        var matches=jdbc.query("SELECT target_digest,approved_digest,source_digest,local_rows_digest,receipt_id FROM customer_hr_case_prepared WHERE case_ref=? AND version_no=? FOR UPDATE",
                (r,n)->new Prepared(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)),t.source().caseRef().toString(),t.version());
        if (matches.size()>1) throw conflict();
        return matches.isEmpty()?null:matches.get(0);
    }
    private void reserveOriginal(Target target,LocalCut cut){
        var verified=new java.util.HashMap<String,CustomerHrCaseBusinessFence.ReleaseProof>();
        for(var page:reservationPages(cut)){
            var ids=page.stream().map(LocalItem::id).toList();String kind=page.get(0).kind().name();
            if(nativeFence!=null&&ascendingOriginal(page))nativeFence.releaseReservationPageIfSafe(kind,ids,verified);
            else if(nativeFence!=null)for(var item:page)nativeFence.releaseReservationIfSafe(kind,item.id(),verified);
            // 仅已锁实际原项，同种页按原项目顺序批写，逐行影响数必须为1；事务内任一失败整体回滚。
            var values=page.stream().map(item->new Object[]{kind,item.id(),target.source().caseRef().toString(),target.version()}).toList();
            int[] results=jdbc.batchUpdate("INSERT INTO customer_hr_case_reservation(resource_kind,resource_id,case_ref,version_no) VALUES(?,?,?,?)",values);
            if(results.length!=page.size()||java.util.Arrays.stream(results).anyMatch(n->n!=1))throw conflict();
        }
    }
    private void requireReservations(Target target,LocalCut cut) {
        for(var page:reservationPages(cut)){
            if(!ascendingOriginal(page)){
                // 保留项目原锁顺序；其原摘要排序不一定等同于物理ID顺序。
                for(var item:page){
                    var rows=jdbc.queryForList("SELECT version_no FROM customer_hr_case_reservation WHERE resource_kind=? AND resource_id=? AND case_ref=? FOR UPDATE",
                            Long.class,item.kind().name(),item.id(),target.source().caseRef().toString());
                    if(!rows.equals(List.of(target.version())))throw conflict();
                }
                continue;
            }
            var ids=page.stream().map(LocalItem::id).toList();
            String markers=String.join(",",java.util.Collections.nCopies(ids.size(),"?"));
            var args=new java.util.ArrayList<Object>();args.add(page.get(0).kind().name());args.addAll(ids);
            args.add(target.source().caseRef().toString());
            var rows=jdbc.query("SELECT resource_id,version_no FROM customer_hr_case_reservation WHERE resource_kind=? AND resource_id IN ("
                    +markers+") AND case_ref=? ORDER BY resource_id FOR UPDATE",(r,n)->new long[]{r.getLong(1),r.getLong(2)},args.toArray());
            if(rows.size()!=ids.size())throw conflict();
            for(int n=0;n<rows.size();n++)if(rows.get(n)[0]!=ids.get(n)||rows.get(n)[1]!=target.version())throw conflict();
        }
    }
    private static boolean ascendingOriginal(List<LocalItem> page){
        // 原档、咨询按物理ID先后已锁；项目原顺序不是同一规则，保留单项锁。
        return page.get(0).kind()!=Kind.PROJECT&&page.stream().map(LocalItem::id).toList()
                .equals(page.stream().map(LocalItem::id).distinct().sorted().toList());
    }
    private static List<List<LocalItem>> reservationPages(LocalCut cut){
        var items=cut.items();var pages=new ArrayList<List<LocalItem>>();int pageSize=com.bkanent.common.authz.HrHandoffJdbcPages.PAGE_SIZE;
        for(int off=0;off<items.size();){
            var kind=items.get(off).kind();int end=off;
            while(end<items.size()&&end-off<pageSize&&items.get(end).kind()==kind)end++;
            pages.add(items.subList(off,end));off=end;
        }
        return pages;
    }
    private static String localRowsDigest(LocalCut scope) {
        return HrHandoffCompletionEvidence.digest(String.join("\n",scope.items().stream().sorted(Comparator.comparing(LocalItem::kind).thenComparingLong(LocalItem::id))
                .map(i->i.kind().name()+":"+i.id()+":"+i.profile()+":"+i.oldBroker()+":"+i.profileIdentityRevision()+":"+i.itemVersion()).toList()));
    }
    private void updateOne(String sql,Object... args) { if (jdbc.update(sql,args)!=1) throw conflict(); }
    private static boolean hash(String s) { return s!=null && s.matches("[0-9a-f]{64}"); }
    private static AuthzException deny() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
}
