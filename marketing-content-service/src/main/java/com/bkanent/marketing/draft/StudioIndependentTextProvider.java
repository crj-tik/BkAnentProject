package com.bkanent.marketing.draft;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.StudioIndependentTextRpcService;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.bkanent.common.rpc.StudioIndependentTextRpcService.*;

public final class StudioIndependentTextProvider implements StudioIndependentTextRpcService{
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;
    private final IndependentTextReviewController reviews;private final IndependentTextDepartmentApplicationController applications;
    private final StudioIndependentTextReceiptController receipts;private final Map<String,PublicKey> keys;private final String kid;private final byte[] secret;
    public StudioIndependentTextProvider(JdbcTemplate db,PlatformTransactionManager tm,IndependentTextReviewController reviews,IndependentTextDepartmentApplicationController applications,
        StudioIndependentTextReceiptController receipts,Map<String,PublicKey> keys,String kid,byte[] secret){
        jdbc=db;tx=new TransactionTemplate(tm);tx.setTimeout(15);this.reviews=reviews;this.applications=applications;
        this.receipts=receipts;this.keys=Map.copyOf(keys);
        if(keys.isEmpty()||kid==null||kid.isBlank()||secret==null||secret.length<32)throw new IllegalStateException("原文受限委托未配置可信服务身份");
        this.kid=kid;this.secret=secret.clone();
    }
    public Reply execute(Command c,Delegation grant,RagAuthEnvelope envelope){
        if(c==null||grant==null||!EMPTY.equals(c.payloadHash()))throw denied();
        var original=original(c.targetId(),c.version());var op=permission(c.action());grant.verify(c,keys,Instant.now());
        var current=grant.bound();var user=current.context().actorId();
        verify(envelope,kid,secret,DOMAIN,AGENT,RagOperation.SUBMIT,c.requestId(),user,c.digest(),grant.deadline());
        var command=originalKey(user,c.workId(),c.runId(),c.sessionId(),c.action(),c.targetId(),c.version());
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(current,AGENT,keys,Instant.now())){
            return tx.execute(status->{
                AuthzRequestScope.requireOperation(op);
                var ref=IndependentTextReviewController.reference(original.work(),Long.toString(c.version()),original.sha());
                Fact fact;
                if(WRITE.equals(op)){
                    var a=reviewActor();
                    var s=reviews.submitVerified(ref,command,a).getBody().data();var o=receipts.reviewReceipt(ref,a,s.reviewId().toString(),command);
                    fact=new Fact(c.action(),c.targetId(),c.version(),o.reviewId().toString(),o.outcome());
                }else{
                    var a=departmentActor();
                    // 只认同一真实原稿已有的人工通过决定；输入不能声明审核人或目标部门。
                    var d=StudioIndependentTextReceiptController.only(jdbc.query("""
                        SELECT q.review_id,d.decision_id FROM marketing_independent_text_review q
                        JOIN marketing_independent_text_review_decision d ON d.review_id=q.review_id
                        WHERE q.work_id=? AND q.original_revision=? AND q.original_sha256=?
                        AND q.company_id=? AND q.actor_user_id=? AND d.company_id=q.company_id
                        AND d.reviewer_user_id=q.actor_user_id AND d.decision_code='APPROVE'
                        """,(rs,n)->List.of(rs.getString(1),rs.getString(2)),ref.work(),ref.revision(),ref.digest(),a.company(),a.user()));
                    var s=applications.acceptVerified(ref.work(),Long.toString(ref.revision()),ref.digest(),d.get(0),d.get(1),command,a).getBody().data();
                    var o=receipts.applicationReceipt(ref,a,s.applicationId().toString(),command);
                    fact=new Fact(c.action(),c.targetId(),c.version(),o.applicationId().toString(),o.outcome());
                }
                grant.verify(c,keys,Instant.now());return signed(fact,c.digest(),envelope);
            });
        }
    }
    public Reply read(Read r,AuthzResponse current,RagAuthEnvelope envelope){
        if(r==null||current==null||!r.actor().equals(current.context().actorId())||!r.authHash().equals(AuthzCanonicalHash.signedResponseHash(current)))throw denied();
        verify(envelope,kid,secret,DOMAIN,AGENT,RagOperation.READ,r.requestId(),r.actor(),r.digest(),AuthzDeadlines.effectiveDeadline(current.context(),current.snapshot(),current.freshness()));
        var o=original(r.target(),r.version());var ref=IndependentTextReviewController.reference(o.work(),Long.toString(r.version()),o.sha());
        var cmd=originalKey(r.actor(),r.work(),r.run(),r.session(),r.action(),r.target(),r.version());
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(current,AGENT,keys,Instant.now())){
            Fact f;
            if(WRITE.equals(permission(r.action()))){
                var s=receipts.reviewReceipt(ref,reviewActor(),r.receiptId(),cmd);f=new Fact(r.action(),r.target(),r.version(),s.reviewId().toString(),s.outcome());
            }else{
                var s=receipts.applicationReceipt(ref,departmentActor(),r.receiptId(),cmd);f=new Fact(r.action(),r.target(),r.version(),s.applicationId().toString(),s.outcome());
            }
            return signed(f,r.digest(),envelope);
        }
    }
    private Reply signed(Fact f,String digest,RagAuthEnvelope e){
        return new Reply(f,sign(kid,secret,AGENT,DOMAIN,e.operation(),e.requestId(),e.actorId(),f.digest(digest),e.expiresAtEpochSecond()));
    }
    private static AuthzException denied(){return StudioIndependentTextReceiptController.denied();}
    private static IndependentTextReviewController.Actor reviewActor(){
        var s=AuthzRequestScope.requireCurrent();Long co=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        long user=AuthzRequestScope.actorId();if(co==null||co<=0||!co.equals(s.context().companyId())||user<=0)throw denied();
        return new IndependentTextReviewController.Actor(co,user,AuthzCanonicalHash.signedResponseHash(s));
    }
    private static IndependentTextDepartmentApplicationController.Actor departmentActor(){
        var a=reviewActor();var ctx=AuthzRequestScope.requireCurrent().context();Long dep=AuthzRequestScope.businessIdentity(AuthzContract.DEPARTMENT_IDENTITY);
        if(dep==null||dep<=0||!dep.equals(ctx.departmentId())||ctx.credentialEpoch()<=0)throw denied();
        return new IndependentTextDepartmentApplicationController.Actor(a.company(),dep,a.user(),ctx.credentialEpoch(),AuthzCanonicalHash.bodyHash("{\"confirm\":true}".getBytes(StandardCharsets.UTF_8)),a.scopeHash());
    }
}
