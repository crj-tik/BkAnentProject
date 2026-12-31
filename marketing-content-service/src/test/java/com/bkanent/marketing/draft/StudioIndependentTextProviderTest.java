package com.bkanent.marketing.draft;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rpc.StudioIndependentTextRpcService;
import com.bkanent.common.rag.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import static com.bkanent.common.rpc.StudioIndependentTextRpcService.*;
import static org.junit.jupiter.api.Assertions.*;

/** 使用原迁移建库和原办理入口；独立可重复使用的短期合成身份，不发送任何外部消息。 */
public class StudioIndependentTextProviderTest{
    private static final String KEY="unit-auth",KID="unit-marketing",POLICY="b".repeat(64),USER="71";
    private byte[] secret;private KeyPair signer;private JdbcTemplate db;private TransactionTemplate tx;
    private IndependentTextReviewController review;private StudioIndependentTextProvider provider;private StudioIndependentTextReceiptController receipts;
    private String work,sha,path;private Map<String,Long> ids=Map.of("COMPANY",41L,"DEPARTMENT",42L);private long epoch=1;
    private static String id(){return UUID.randomUUID().toString();}
    private static String nonce(){return Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));}
    private static byte[] utf(String s){return s.getBytes(StandardCharsets.UTF_8);}
    @BeforeEach void setup()throws Exception{secret=utf(id());init(Path.of(".."),USER,null,KID,secret);}
    private void init(Path repo,String actor,Map<String,PublicKey> authority,String kid,byte[] mac)throws Exception{
        init(repo,actor,authority,kid,mac,true);
    }
    private void init(Path repo,String actor,Map<String,PublicKey> authority,String kid,byte[] mac,boolean seedOriginal)throws Exception{
        signer=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+id()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        db=new JdbcTemplate(ds);var manager=new DataSourceTransactionManager(ds);tx=new TransactionTemplate(manager);
        for(var suffix:List.of("draft","review","department_application","department_enqueue")){
            String ddl=Files.readString(repo.resolve("sql/migrations/20261216_marketing_independent_text_"+suffix+".sql"))
                .replaceAll("(?m)^--.*$","").replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci","");
            for(var sql:ddl.split(";"))if(!sql.isBlank())db.execute(sql);
        }
        review=new IndependentTextReviewController(db);receipts=new StudioIndependentTextReceiptController(db);
        provider=new StudioIndependentTextProvider(db,manager,review,new IndependentTextDepartmentApplicationController(db),receipts,
            authority==null?Map.of(KEY,signer.getPublic()):authority,kid,mac);
        if(!seedOriginal)return;
        var cmd=id();var body=utf("{\"title\":\"隔离原稿\",\"text\":\"合成正文\"}");
        var saved=direct(actor,WRITE,"PUT",IndependentTextDraftController.PATH+cmd,body,()->new IndependentTextDraftController(db).create(cmd,body).data());
        work=saved.workId().toString();sha=saved.contentSha256();path=IndependentTextDraftController.PATH+work+"/reviews/1/"+sha;
    }
    public static GraphProbe graphProbe(Path repo,Map<String,PublicKey> authority,String macId,byte[] mac,long actor,long company,long department,long epoch)throws Exception{
        if(actor<=0||company<=0||department<=0||epoch<=0)throw new IllegalArgumentException("合成身份无效");
        var t=new StudioIndependentTextProviderTest();t.ids=Map.of("COMPANY",company,"DEPARTMENT",department);t.epoch=epoch;
        t.init(repo,Long.toString(actor),Map.copyOf(authority),macId,mac);return new GraphProbe(t,Long.toString(actor));
    }
    /** 浏览器必须从原保存入口建立稿件；只预置合成部门目标，不预置稿件、审核或申请。 */
    public static GraphProbe browserProbe(Path repo,Map<String,PublicKey> authority,String macId,byte[] mac,
            long actor,long company,long department,long epoch)throws Exception{
        if(actor<=0||company<=0||department<=0||epoch<=0)throw new IllegalArgumentException("合成身份无效");
        var t=new StudioIndependentTextProviderTest();t.ids=Map.of("COMPANY",company,"DEPARTMENT",department);t.epoch=epoch;
        t.init(repo,Long.toString(actor),Map.copyOf(authority),macId,mac,false);
        t.enableTarget(Long.toString(actor));return new GraphProbe(t,Long.toString(actor));
    }
    public static final class GraphProbe{
        private final StudioIndependentTextProviderTest t;private final String actor;
        private GraphProbe(StudioIndependentTextProviderTest t,String actor){this.t=t;this.actor=actor;}
        public StudioIndependentTextRpcService provider(){return t.provider;}
        public String targetId(){return t.work+":"+t.sha;}
        public long version(){return 1L;}
        public String approve(String reviewId){return t.approve(actor,reviewId);}
        public void enableTarget(){t.enableTarget(actor);}
        public org.springframework.test.web.servlet.MockMvc originalMvc(Map<String,String> keys){
            // 原控制器仍从同一签入校验和数据库事务办理，浏览器没有额外写入特权。
            var props=new com.bkanent.marketing.config.MarketingAuthorizationProperties();props.setEnabled(true);props.setAuthorityPublicKeys(keys);
            var tm=new org.springframework.jdbc.datasource.DataSourceTransactionManager(t.db.getDataSource());
            var draft=transactional(new IndependentTextDraftController(t.db),tm);
            var review=transactional(t.review,tm);
            var application=transactional(new IndependentTextDepartmentApplicationController(t.db),tm);
            var read=transactional(t.receipts,tm);
            return org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(draft,review,application,read)
                .setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new com.bkanent.marketing.security.MarketingAuthorizationIngressFilter(props)).build();
        }
        private static Object transactional(Object controller,org.springframework.transaction.PlatformTransactionManager tm){
            var factory=new org.springframework.aop.framework.ProxyFactory(controller);factory.setProxyTargetClass(true);
            factory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(tm,
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));return factory.getProxy();
        }
        public Map<String,Integer> counts(){
            return Map.of("originals",t.count("draft"),"reviews",t.count("review"),"decisions",t.count("review_decision"),
                "applications",t.count("department_application"),"enqueues",t.count("department_enqueue"));
        }
    }
    private void enableTarget(String actor){
        var target=id();db.update("INSERT INTO marketing_independent_text_department_target VALUES(?,?,?,1,1)",target,ids.get("COMPANY"),ids.get("DEPARTMENT"));
        db.update("INSERT INTO marketing_independent_text_department_grant VALUES (?,?,1,2,?,1)",target,Long.parseLong(actor),epoch);
    }
    private String approve(String actor,String reviewId){
        var cmd=id();var body=utf("{\"decision\":\"APPROVE\"}");
        return direct(actor,"marketing.draft.review.own","PUT",path+"/packets/"+reviewId+"/decisions/"+cmd,body,()->
            review.decide(work,"1",sha,reviewId,cmd,body).getBody().data().decisionId().toString());
    }
    private int count(String tbl){return db.queryForObject("SELECT COUNT(*) FROM marketing_independent_text_"+tbl,Integer.class);}
    record Bound(Command c,Delegation d){}
    private Bound grant(Action action,String actor){return grant(action,actor,id(),id(),id());}
    private Bound grant(Action action,String actor,String wk,String run,String session){
        long n=Instant.now().getEpochSecond();var op=action.permissions();var ingress=auth(AGENT,actor,op,id(),null,null,"c".repeat(64),nonce(),n);
        var c=new Command(id(),wk,run,session,action,work+":"+sha,1,EMPTY,AuthzCanonicalHash.signedResponseHash(ingress));
        var b=new ExecutionBinding(AGENT,actor,c.runId(),c.sessionId(),op,ingress.context().requestHash(),c.digest(),POLICY,id(),nonce(),n,n+30,AuthzContract.ALGORITHM);
        var current=auth(AGENT,actor,op,b.requestId(),c.runId(),c.sessionId(),AuthzCanonicalHash.executionBindingRequestHash(ingress,b),b.nonce(),n);
        var g=StudioScopedAction.issue(c,ingress,b,current,Instant.ofEpochSecond(n),n+30,KEY,signer.getPrivate(),null,"0".repeat(64));
        return new Bound(c,new Delegation(ingress,b,current,g.issuerProof()));
    }
    private AuthzResponse auth(String audience,String actor,List<String> ops,String rid,String run,String session,String hash,String nonce,long n){
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(actor,1,epoch,false,AuthzOperationPolicy.requiredPermissions(ops),null,ids,AuthzContract.ALGORITHM,KEY,null),signer.getPrivate());
        String ph=AuthzCanonicalHash.snapshotHash(snap);var ctx=AuthzSignature.sign(new AuthorizationContext(actor,1,epoch,ph,AuthzOperationPolicy.contextOperations(ops),audience,rid,run,session,POLICY,
            hash,nonce,n,n+30,n+60,ids,AuthzContract.ALGORITHM,KEY,null),signer.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(actor,1,epoch,AuthorizationStatus.ACTIVE,ph,n,n+30,nonce,AuthzContract.ALGORITHM,KEY,null),signer.getPrivate());
        return new AuthzResponse(snap,ctx,fresh);
    }
    private <T>T direct(String actor,String op,String method,String p,byte[] body,Supplier<T> block){
        long n=Instant.now().getEpochSecond();var b=new RequestBinding("gateway",DOMAIN,method,p,p,List.of(),id(),null,null,AuthzCanonicalHash.bodyHash(body),POLICY,nonce(),n,n+30);
        String token="synthetic-unit";var a=auth(DOMAIN,actor,List.of(op),b.requestId(),null,null,AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),n);
        try(var scope=AuthzRequestScope.verifyAndOpen(a,b,token,DOMAIN,method,p,null,body,Map.of(KEY,signer.getPublic()),Instant.now())){return tx.execute(s->block.get());}
    }
    private Fact execute(Bound b){
        var c=b.c();var d=b.d();var actor=d.bound().context().actorId();
        var env=StudioIndependentTextRpcService.sign(KID,secret,DOMAIN,AGENT,RagOperation.SUBMIT,c.requestId(),actor,c.digest(),d.deadline());
        var reply=provider.execute(c,d,env);
        verify(reply.proof(),KID,secret,AGENT,DOMAIN,RagOperation.SUBMIT,c.requestId(),actor,reply.fact().digest(c.digest()),env.expiresAtEpochSecond());
        return reply.fact();
    }
    private Fact read(Bound b,Fact f){
        var c=b.c();var a=b.d().ingress();var actor=a.context().actorId();
        var r=new Read(id(),actor,c.workId(),c.runId(),c.sessionId(),c.action(),c.targetId(),1,f.receiptId(),AuthzCanonicalHash.signedResponseHash(a));
        var e=StudioIndependentTextRpcService.sign(KID,secret,DOMAIN,AGENT,RagOperation.READ,r.requestId(),actor,r.digest(),AuthzDeadlines.effectiveDeadline(a.context(),a.snapshot(),a.freshness()));
        var reply=provider.read(r,a,e);
        verify(reply.proof(),KID,secret,AGENT,DOMAIN,RagOperation.READ,r.requestId(),actor,reply.fact().digest(r.digest()),e.expiresAtEpochSecond());return reply.fact();
    }
    @Test void exactOriginalAndApprovalAndLiveDepartmentGrantNeverEnqueue(){
        var s=grant(Action.MARKETING_INDEPENDENT_TEXT_SUBMIT,USER);var submitted=execute(s);
        assertEquals("SUBMITTED",submitted.status());assertEquals(submitted,execute(s));
        assertEquals(submitted,execute(grant(s.c().action(),USER,s.c().workId(),s.c().runId(),s.c().sessionId())));
        assertEquals(submitted,read(s,submitted));
        assertEquals(1,count("review"));assertEquals(0,count("review_decision"));var rid=submitted.receiptId();var rp=path+"/receipts/submissions/"+rid;
        assertEquals(rid,direct(USER,WRITE,"GET",rp,new byte[0],()->receipts.review(work,"1",sha,rid).getBody().data().reviewId().toString()));
        assertThrows(AuthzException.class,()->direct("72",WRITE,"GET",rp,new byte[0],()->receipts.review(work,"1",sha,rid)));
        var a=grant(Action.MARKETING_DEPARTMENT_APPLICATION,USER);assertThrows(AuthzException.class,()->execute(a));approve(USER,rid);
        assertThrows(AuthzException.class,()->execute(a));enableTarget(USER);var accepted=execute(a);
        assertEquals("ACCEPTED",accepted.status());assertEquals(accepted,execute(a));assertEquals(accepted,read(a,accepted));
        var aid=accepted.receiptId();var ap=path+"/receipts/department-applications/"+aid;
        assertEquals(aid,direct(USER,PUBLISH,"GET",ap,new byte[0],()->receipts.department(work,"1",sha,aid).getBody().data().applicationId().toString()));
        db.update("UPDATE marketing_independent_text_department_grant SET active=0,grant_version=3");
        assertThrows(AuthzException.class,()->read(a,accepted));assertThrows(AuthzException.class,()->execute(a));
        assertThrows(AuthzException.class,()->direct(USER,PUBLISH,"GET",ap,new byte[0],()->receipts.department(work,"1",sha,aid)));
        assertEquals(1,count("department_application"));assertEquals(0,count("department_enqueue"));
    }
    @Test void wrongRunWrongOriginalRoleAndUnissuedCommandsRemainRejected(){
        var a=grant(Action.MARKETING_INDEPENDENT_TEXT_SUBMIT,USER);var c=a.c();var d=a.d();
        assertThrows(AuthzException.class,()->execute(grant(c.action(),"72")));
        assertThrows(AuthzException.class,()->execute(new Bound(new Command(c.requestId(),c.workId(),id(),c.sessionId(),c.action(),c.targetId(),1,EMPTY,c.authHash()),d)));
        assertThrows(AuthzException.class,()->execute(new Bound(new Command(c.requestId(),c.workId(),c.runId(),c.sessionId(),c.action(),c.targetId(),2,EMPTY,c.authHash()),d)));
        assertThrows(AuthzException.class,()->execute(new Bound(c,new Delegation(d.ingress(),d.execution(),d.bound()))));
        assertThrows(AuthzException.class,()->execute(new Bound(new Command(c.requestId(),c.workId(),c.runId(),c.sessionId(),Action.MARKETING_DEPARTMENT_APPLICATION,c.targetId(),1,EMPTY,c.authHash()),d)));
        assertEquals(0,count("review"));var f=execute(a);var r=f.receiptId();
        assertThrows(AuthzException.class,()->read(grant(c.action(),USER),f));
        assertThrows(AuthzException.class,()->direct(USER,"marketing.draft.review.own","GET",path+"/receipts/submissions/"+r,new byte[0],()->receipts.review(work,"1",sha,r)));
    }
    @Test void browserFixtureStartsEmptyAndRequiresOriginalHumanDecision()throws Exception{
        var probe=browserProbe(Path.of(".."),Map.of(KEY,signer.getPublic()),KID,secret,Long.parseLong(USER),41,42,1);
        assertEquals(Map.of("originals",0,"reviews",0,"decisions",0,"applications",0,"enqueues",0),probe.counts());
        var mvc=probe.originalMvc(Map.of(KEY,com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(signer.getPublic())));
        var draft=browserRequest(mvc,USER,WRITE,"PUT",IndependentTextDraftController.PATH+id(),utf("{\"title\":\"合成标题\",\"text\":\"合成正文\"}"),200);
        String root=IndependentTextDraftController.PATH+draft.path("workId").asText()+"/reviews/1/"+draft.path("contentSha256").asText();
        var sent=browserRequest(mvc,USER,WRITE,"PUT",root+"/submissions/"+id(),utf("{}"),200);
        String packet=root+"/packets/"+sent.path("reviewId").asText();
        var decision=packet+"/decisions/"+id();var approve=utf("{\"decision\":\"APPROVE\"}");String reviewOp="marketing.draft.review.own";
        browserRequest(mvc,"72",reviewOp,"GET",packet,new byte[0],403);browserRequest(mvc,"72",reviewOp,"PUT",decision,approve,403);
        assertEquals(0,probe.counts().get("decisions"));
        browserRequest(mvc,USER,reviewOp,"GET",packet,new byte[0],200);
        assertEquals("APPROVE",browserRequest(mvc,USER,reviewOp,"PUT",decision,approve,200).path("outcome").asText());
        assertEquals(Map.of("originals",1,"reviews",1,"decisions",1,"applications",0,"enqueues",0),probe.counts());
    }
    private com.fasterxml.jackson.databind.JsonNode browserRequest(org.springframework.test.web.servlet.MockMvc mvc,String actor,String op,String method,
            String path,byte[] body,int expected)throws Exception{
        long n=Instant.now().getEpochSecond();String token="synthetic-browser-unit";
        var b=new RequestBinding("gateway",DOMAIN,method,path,path,List.of(),id(),null,null,AuthzCanonicalHash.bodyHash(body),POLICY,nonce(),n,n+30);
        var a=auth(DOMAIN,actor,List.of(op),b.requestId(),null,null,AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),n);
        var h=new org.springframework.http.HttpHeaders();h.set("Authorization","Bearer "+token);h.set(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(b));
        h.set(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(a));
        var req=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(method),path)
            .contentType("application/json").content(body).headers(h);
        var result=mvc.perform(req).andReturn().getResponse();assertEquals(expected,result.getStatus(),"原浏览器入口状态不符");
        return expected==200?new com.fasterxml.jackson.databind.ObjectMapper().readTree(result.getContentAsByteArray()).path("data"):null;
    }
    @Test void originalMvcRequiresSignedExactReceiptAndNeverReturnsText()throws Exception{
        var props=new com.bkanent.marketing.config.MarketingAuthorizationProperties();props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(KEY,com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(signer.getPublic())));
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(receipts)
            .addFilters(new com.bkanent.marketing.security.MarketingAuthorizationIngressFilter(props)).build();
        String rid=execute(grant(Action.MARKETING_INDEPENDENT_TEXT_SUBMIT,USER)).receiptId(),p=path+"/receipts/submissions/"+rid;
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(p)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        long n=Instant.now().getEpochSecond();String token="synthetic-http";
        var b=new RequestBinding("gateway",DOMAIN,"GET",p,p,List.of(),id(),null,null,AuthzCanonicalHash.bodyHash(new byte[0]),POLICY,nonce(),n,n+30);
        var a=auth(DOMAIN,USER,List.of(WRITE),b.requestId(),null,null,AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),n);
        var h=new org.springframework.http.HttpHeaders();h.set("Authorization","Bearer "+token);h.set(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(b));h.set(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(a));
        var result=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(p).headers(h)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control","no-store")).andReturn().getResponse();
        var data=new com.fasterxml.jackson.databind.ObjectMapper().readTree(result.getContentAsString()).path("data");
        assertEquals(rid,data.path("reviewId").asText());assertEquals(work,data.path("workId").asText());assertEquals("SUBMITTED",data.path("outcome").asText());assertFalse(data.has("title"));assertFalse(data.has("text"));
        var wrong=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/receipts/submissions/"+id()).headers(h)).andReturn().getResponse().getStatus();
        assertTrue(wrong>=400&&wrong<500);
    }
}
