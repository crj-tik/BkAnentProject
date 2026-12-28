package com.bkanent.businessreview.experience;

import static com.bkanent.businessreview.experience.ExperienceModel.*;
import static org.junit.jupiter.api.Assertions.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** 只用隔离合成的已验 typed 事件源，真实 H2 持久账及签名 HTTP；不声称生产跨域源已接。 */
class ExperienceServiceTest {
    private static final String BASE="/platform-operations/reviews/experiences/v1";
    private static final String AUDIENCE="platform-operations-service";
    private static final Actor PERSON=new Actor(50,21),OTHER=new Actor(50,22),REVIEWER=new Actor(50,30);
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private ObjectMapper json;
    private KeyPair signer;
    private ExperienceService service;
    private FakeSource source;
    private MockMvc mvc;
    private MutableClock clock;

    private static final class MutableClock extends Clock{
        private Instant t=Instant.now();
        @Override public Instant instant(){return t;}
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return this;}
        void step(){t=t.plusSeconds(1);}
    }
    private final class FakeSource implements ExperienceSourcePort{
        final Map<String,Object> receipts=new HashMap<>();
        final Map<String,SourceState> uses=new HashMap<>();
        <T> Lease<T> get(String ref,Class<T> kind){
            Object x=receipts.get(ref);
            return new Lease<>(kind.isInstance(x)?kind.cast(x):null,kind.isInstance(x)?SourceState.AVAILABLE:SourceState.FORBIDDEN,clock.millis()+5000);
        }
        String put(Object x){String id=UUID.randomUUID().toString();receipts.put(id,x);return id;}
        @Override public Lease<Candidate> candidate(String opaque){return get(opaque,Candidate.class);}
        @Override public Lease<Turn> completedTurn(String opaque){return get(opaque,Turn.class);}
        @Override public Lease<Context> adviceContext(String opaque){return get(opaque,Context.class);}
        @Override public Lease<Risk> severeRisk(String opaque){return get(opaque,Risk.class);}
        @Override public Lease<ReviewPermit> review(String opaque){return get(opaque,ReviewPermit.class);}
        @Override public Lease<AnalysisStart> analysisStart(String opaque){return get(opaque,AnalysisStart.class);}
        @Override public Lease<AnalysisResult> analysisResult(String opaque){return get(opaque,AnalysisResult.class);}
        @Override public Lease<Boolean> current(UseRequest r){
            SourceState state=uses.getOrDefault(r.resourceRef(),SourceState.AVAILABLE);
            return new Lease<>(state==SourceState.AVAILABLE,state,clock.millis()+5000);
        }
    }
    @BeforeEach void setup()throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:experience-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        jdbc=new JdbcTemplate(ds);manager=new DataSourceTransactionManager(ds);
        String ddl=Files.readString(Path.of("../sql/migrations/20261228_platform_experience_feedback.sql")).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","");
        for(String sql:ddl.split(";(?=\\n|$)"))if(!sql.isBlank())jdbc.execute(sql);
        json=new ObjectMapper().findAndRegisterModules();clock=new MutableClock();source=new FakeSource();
        service=new ExperienceService(jdbc,json,manager,()->source,clock);
        signer=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();mvc=web(service);
    }
    private MockMvc web(ExperienceService actual){
        return MockMvcBuilders.standaloneSetup(new ExperienceController(actual)).setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new AuthzIngressFilter("/platform-operations/reviews",AUDIENCE,AuthzContract.MAX_BODY_BYTES,
                        Map.of("test-auth",ServiceIdentityCrypto.encodePublicKey(signer.getPublic())))).build();
    }
    private MockHttpServletRequestBuilder signed(Actor actor,String method,String path,Object payload,String... permissions)throws Exception{
        String token="synthetic-experience-isolated";
        byte[] bytes=payload==null?new byte[0]:json.writeValueAsBytes(payload);URI uri=URI.create(path);long now=Instant.now().getEpochSecond();
        var noise=new byte[32];new SecureRandom().nextBytes(noise);String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(noise);
        String h=AuthzCanonicalHash.bodyHash(bytes);String user=Long.toString(actor.user());
        var binding=new RequestBinding("gateway",AUDIENCE,method,uri.getPath(),uri.getPath(),AuthzWireCodec.parseQuery(uri.getRawQuery()),UUID.randomUUID().toString(),null,null,h,h,nonce,now,now+60);
        var ids=Map.of(AuthzContract.COMPANY_IDENTITY,actor.company());
        var grants=List.of(permissions);
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(user,1,1,false,grants,null,ids,AuthzContract.ALGORITHM,"test-auth",null),signer.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snapshot);
        var context=AuthzSignature.sign(new AuthorizationContext(user,1,0,hash,AuthzOperationPolicy.contextOperations(grants),AUDIENCE,binding.requestId(),null,null,h,
            AuthzCanonicalHash.resolveRequestHash(token,binding),nonce,now,now+60,now+300,ids,AuthzContract.ALGORITHM,"test-auth",null),signer.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(user,1,0,AuthorizationStatus.ACTIVE,hash,now,now+30,nonce,AuthzContract.ALGORITHM,"test-auth",null),signer.getPrivate());
        var b=request(HttpMethod.valueOf(method),uri).header("Authorization","Bearer "+token)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot,context,fresh)));
        if(bytes.length>0)b.contentType(MediaType.APPLICATION_JSON).content(bytes);
        return b;
    }
    private JsonNode allowed(MockHttpServletRequestBuilder req)throws Exception{
        var r=mvc.perform(req).andReturn().getResponse();assertEquals(200,r.getStatus(),r.getContentAsString());
        return json.readTree(r.getContentAsString()).path("data");
    }
    private int deniedHttp(MockHttpServletRequestBuilder req)throws Exception{return mvc.perform(req).andReturn().getResponse().getStatus();}
    private static String hex(String in){return AuthzCanonicalHash.bodyHash(in.getBytes(StandardCharsets.UTF_8));}
    private Candidate candidate(String stable,String version,boolean deidentified){
        return new Candidate(50,stable,"source-"+stable,version,hex(stable+version),deidentified,
            new PublicContent("合成经验"+stable,"核对正式事项",List.of("明确场景"),List.of("独立权限"),List.of("反例保留"),List.of("不代替实际审批")));
    }
    private CandidateReceipt theme(String stable){return service.ingestCandidate(source.put(candidate(stable,"one",true)));}
    private Advice advice(CandidateReceipt theme,String ref){
        String digest=jdbc.queryForObject("SELECT source_digest FROM business_experience_revision WHERE theme_id=? AND revision_no=?",String.class,theme.themeId(),theme.revision());
        return new Advice(ref,theme.themeId(),theme.revision(),digest);
    }
    private Turn turn(String session,String business,long seq,TurnKind kind,String from,Advice... advice){
        return new Turn(PERSON,session,business,"message-"+session+"-"+seq,seq,kind,advice.length==0?null:"reply-"+session+"-"+seq,from,List.of(advice));
    }
    private TurnReceipt accept(Turn t){return service.completedTurn(source.put(t));}
    private long count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    private FeedbackView vote(Actor actor,String delivery,String request,long expected,Choice choice,String reason)throws Exception{
        var row=allowed(signed(actor,"POST",BASE+"/deliveries/"+delivery+"/feedback",new FeedbackRequest(request,expected,choice,reason),FEEDBACK));
        return json.treeToValue(row,FeedbackView.class);
    }
    private boolean contains(ThemePage p,CandidateReceipt t){return p.items().stream().anyMatch(x->x.themeId().equals(t.themeId())&&x.revision()==t.revision());}
    private AnalysisView start(String job,String ref){return service.startAnalysis(source.put(new AnalysisStart(job,ref)));}
    private AnalysisView finish(AnalysisView run,Outcome outcome,List<Association> associations){
        return service.finishAnalysis(source.put(new AnalysisResult(run.jobId(),run.attempt(),run.inputHash(),outcome,associations)));
    }
    @Test void typedRealDeliveryThreeOrFourRoundsFeedbackAndActualStartCannotBeRewritten()throws Exception{
        var a=theme("loan");var b=theme("price");var c=theme("collection");
        assertEquals(a,service.ingestCandidate(source.put(candidate("loan","one",true))));
        assertThrows(AuthzException.class,()->service.ingestCandidate(source.put(candidate("raw","one",false))));
        assertThrows(AuthzException.class,()->service.completedTurn("unverified-client-message"));
        var publicPage=allowed(signed(PERSON,"GET",BASE,null,READ));
        assertEquals(3,publicPage.path("items").size());assertFalse(publicPage.toString().contains("source-loan"));
        assertEquals(0,allowed(signed(new Actor(60,21),"GET",BASE,null,READ)).path("items").size());

        var trigger=turn("alpha","buyer-1",1,TurnKind.QUESTION,null,advice(a,"a1"),advice(b,"b1"));
        var first=accept(trigger);assertNotNull(first.windowId());assertEquals(0,first.observed());assertEquals(3,first.target());
        assertEquals(first,accept(trigger));assertEquals(2,count("business_experience_delivery"));
        assertThrows(AuthzException.class,()->accept(turn("alpha","buyer-1",3,TurnKind.QUESTION,null))); // 乱序未跳过真实用户轮
        String ad=first.deliveries().get(0).deliveryId(),bd=first.deliveries().get(1).deliveryId();
        var firstVote=vote(PERSON,ad,"vote-a",0,Choice.HELPFUL,null);
        assertEquals(1,firstVote.revision());assertEquals("反馈成功",firstVote.message());
        assertEquals(firstVote,vote(PERSON,ad,"vote-a",0,Choice.HELPFUL,null));
        vote(PERSON,bd,"vote-b",0,Choice.HELPFUL,"合成另一条建议");
        var changed=vote(PERSON,ad,"vote-a-2",1,Choice.NOT_USEFUL,"不适用此情境");
        assertEquals(2,changed.revision());assertEquals(3,count("business_experience_feedback"));
        assertEquals(firstVote,vote(PERSON,ad,"vote-a",0,Choice.HELPFUL,null)); // 旧请求重放不覆盖新的改选。
        assertEquals("NOT_USEFUL",allowed(signed(PERSON,"GET",BASE+"/deliveries/"+ad+"/feedback",null,FEEDBACK)).path("choice").asText());
        assertEquals(403,deniedHttp(signed(OTHER,"POST",BASE+"/deliveries/"+ad+"/feedback",new FeedbackRequest("other",0L,Choice.HELPFUL,null),FEEDBACK)));
        assertEquals(409,deniedHttp(signed(PERSON,"POST",BASE+"/deliveries/"+ad+"/feedback",new FeedbackRequest("vote-a",0L,Choice.NOT_USEFUL,null),FEEDBACK)));
        assertFalse(contains(service.advice(source.put(new Context(PERSON,"alpha","buyer-1")),"",null,20),a));
        assertTrue(contains(service.advice(source.put(new Context(PERSON,"alpha","buyer-other")),"",null,20),a));
        assertFalse(contains(service.advice(source.put(new Context(PERSON,"different-session","buyer-1")),"",null,20),a));

        assertEquals(0,accept(turn("alpha","buyer-1",2,TurnKind.COURTESY,null)).observed());
        var different=accept(turn("beta","buyer-1",1,TurnKind.QUESTION,null,advice(a,"other-session")));
        assertNotEquals(first.windowId(),different.windowId());assertEquals(0,different.observed());
        assertEquals(1,accept(turn("alpha","buyer-1",3,TurnKind.QUESTION,null)).observed());
        assertEquals(2,accept(turn("alpha","buyer-1",4,TurnKind.QUESTION,null)).observed());
        // 第三轮首次续给两条，第四轮再给仍封窗；两个独立交付均可分别反馈。
        var third=accept(turn("alpha","buyer-1",5,TurnKind.QUESTION,null,advice(b,"b3"),advice(c,"c3")));
        assertEquals(4,third.target());assertEquals(3,third.observed());assertEquals(2,third.deliveries().size());assertNull(third.analysisJobId());
        var last=turn("alpha","buyer-1",6,TurnKind.QUESTION,null,advice(c,"c4"));
        var sealed=accept(last);assertEquals("SEALED",sealed.state());assertEquals(4,sealed.observed());assertNotNull(sealed.analysisJobId());
        assertEquals(sealed,accept(last));assertEquals(1,count("business_experience_analysis_job"));assertEquals(4,count("business_experience_question"));
        vote(PERSON,third.deliveries().get(0).deliveryId(),"late-before-start",0,Choice.HELPFUL,"入队以后仍可评");
        var started=start(sealed.analysisJobId(),"attempt-one");
        assertEquals("RUNNING",started.state());assertEquals(4,started.input().questionRefs().size());
        assertEquals(3,started.input().feedback().size());
        var selected=started.input().feedback().stream().filter(f->f.deliveryId().equals(ad)).findFirst().orElseThrow();
        assertEquals(2,selected.revision());assertEquals("不适用此情境",selected.reason());
        clock.step();vote(PERSON,ad,"after-cutoff",2,Choice.HELPFUL,"截止点以后另存");
        var failed=finish(started,Outcome.DEPENDENCY_FAILED,List.of());assertEquals("DEPENDENCY_FAILED",failed.state());assertNull(failed.input());
        var retry=start(sealed.analysisJobId(),"attempt-two");
        assertEquals(started.inputHash(),retry.inputHash());assertEquals(started.input(),retry.input());assertEquals(2,retry.attempt());
        assertThrows(AuthzException.class,()->finish(started,Outcome.LOW_RELEVANCE,List.of())); // 迟到旧执行不能覆盖
        var premature=new Association(third.deliveries().get(0).deliveryId(),retry.input().questionRefs().get(2),"不能倒推本轮",List.of(),List.of());
        assertThrows(AuthzException.class,()->finish(retry,Outcome.ANALYZED,List.of(premature)));
        var assoc=new Association(third.deliveries().get(0).deliveryId(),retry.input().questionRefs().get(3),"对应真实后续问题",List.of("合成适用条件"),List.of());
        var done=finish(retry,Outcome.ANALYZED,List.of(assoc));
        assertEquals("ANALYZED",done.state());assertNull(done.input());
        assertTrue(jdbc.queryForObject("SELECT result_json FROM business_experience_analysis_job WHERE job_id=?",String.class,done.jobId()).contains(assoc.deliveryId()));
        assertEquals(1,count("business_experience_analysis_job"));
        System.out.println("SALES33_EXPERIENCE_REAL_SIGNED_FEEDBACK_FOUR_ROUND_RETRY_CUTOFF_OK");
    }

    @Test void threeRoundsExplicitEndAndBusinessChangeNeverFabricateAnalysis(){
        var a=theme("timing");
        var first=accept(turn("short","b1",1,TurnKind.QUESTION,null,advice(a,"short1")));
        accept(turn("short","b1",2,TurnKind.QUESTION,null));accept(turn("short","b1",3,TurnKind.QUESTION,null));
        var close=accept(turn("short","b1",4,TurnKind.QUESTION,null));
        assertEquals("SEALED",close.state());assertEquals(3,close.target());assertEquals(3,close.observed());
        var run=start(close.analysisJobId(),"unrelated-analysis");
        assertEquals("LOW_RELEVANCE",finish(run,Outcome.LOW_RELEVANCE,List.of()).state());
        assertNull(jdbc.queryForObject("SELECT result_json FROM business_experience_analysis_job WHERE job_id=?",String.class,run.jobId()));
        var open=accept(turn("switch","b1",1,TurnKind.QUESTION,null,advice(a,"switch1")));
        accept(turn("switch","b1",2,TurnKind.QUESTION,null));
        assertThrows(AuthzException.class,()->accept(turn("switch","b2",3,TurnKind.QUESTION,null))); // 未取得明确切业务证据
        var next=accept(turn("switch","b2",3,TurnKind.QUESTION,"b1",advice(a,"switch2")));
        assertEquals(0,next.observed());
        assertEquals("INSUFFICIENT_SAMPLE",jdbc.queryForObject("SELECT state FROM business_experience_window WHERE window_id=?",String.class,open.windowId()));
        assertEquals("BUSINESS_SWITCH",jdbc.queryForObject("SELECT end_reason FROM business_experience_window WHERE window_id=?",String.class,open.windowId()));
        var ended=accept(turn("switch","b2",4,TurnKind.END,null));
        assertEquals("INSUFFICIENT_SAMPLE",ended.state());assertNull(ended.analysisJobId());assertEquals(1,count("business_experience_analysis_job"));
        System.out.println("SALES33_EXPERIENCE_THREE_ROUND_EXPLICIT_INSUFFICIENT_NO_FAKE_JOB_OK");
    }

    @Test void concurrentExactEventsAndFeedbackRemainSingleAndUnknownOutcomeIsNotLowRelevance()throws Exception{
        var t=theme("concurrency");var first=turn("concurrent","same",1,TurnKind.QUESTION,null,advice(t,"once"));
        String token=source.put(first);var pool=Executors.newFixedThreadPool(2);
        try{
            var go=new CountDownLatch(1);
            var a=pool.submit(()->{go.await();return service.completedTurn(token);});
            var b=pool.submit(()->{go.await();return service.completedTurn(token);});go.countDown();
            var saved=a.get(10,TimeUnit.SECONDS);assertEquals(saved,b.get(10,TimeUnit.SECONDS));
            assertEquals(1,count("business_experience_delivery"));assertEquals(1,count("business_experience_window"));
            var delivery=saved.deliveries().get(0).deliveryId();var simultaneous=new CountDownLatch(1);
            var x=pool.submit(()->{simultaneous.await();return vote(PERSON,delivery,"same-vote",0,Choice.HELPFUL,"同一意见");});
            var y=pool.submit(()->{simultaneous.await();return vote(PERSON,delivery,"same-vote",0,Choice.HELPFUL,"同一意见");});
            simultaneous.countDown();assertEquals(x.get(10,TimeUnit.SECONDS),y.get(10,TimeUnit.SECONDS));
            assertEquals(1,count("business_experience_feedback"));assertEquals(1,count("business_experience_feedback_request"));
            accept(turn("concurrent","same",2,TurnKind.QUESTION,null));accept(turn("concurrent","same",3,TurnKind.QUESTION,null));
            var last=turn("concurrent","same",4,TurnKind.QUESTION,null);String seal=source.put(last);var finish=new CountDownLatch(1);
            var u=pool.submit(()->{finish.await();return service.completedTurn(seal);});
            var v=pool.submit(()->{finish.await();return service.completedTurn(seal);});finish.countDown();
            var queued=u.get(10,TimeUnit.SECONDS);assertEquals(queued,v.get(10,TimeUnit.SECONDS));assertEquals(1,count("business_experience_analysis_job"));
            source.uses.put(queued.analysisJobId(),SourceState.UNAVAILABLE);
            var failure=start(queued.analysisJobId(),"unavailable");assertEquals("DEPENDENCY_FAILED",failure.state());assertNull(failure.inputHash());
            source.uses.put(queued.analysisJobId(),SourceState.AVAILABLE);
            var run=start(queued.analysisJobId(),"real-start");assertNotNull(run.inputHash());
            var unknown=finish(run,Outcome.UNDETERMINED,List.of());assertEquals("UNDETERMINED",unknown.state());assertNull(unknown.input());
            assertNull(jdbc.queryForObject("SELECT result_json FROM business_experience_analysis_job WHERE job_id=?",String.class,run.jobId()));
            var retry=start(queued.analysisJobId(),"unknown-retry");assertEquals(run.input(),retry.input());
            assertEquals("LOW_RELEVANCE",finish(retry,Outcome.LOW_RELEVANCE,List.of()).state());
        }finally{pool.shutdownNow();}
        System.out.println("SALES33_EXPERIENCE_CONCURRENT_REPLAY_ONE_JOB_DISTINCT_UNKNOWN_OK");
    }

    @Test void exactSeverePauseManualReviewAndUnavailableSourceNeverExposeOldContent()throws Exception{
        var a=theme("risk");var b=theme("different");
        var first=accept(turn("risk","b",1,TurnKind.QUESTION,null,advice(a,"risk-1")));
        accept(turn("risk","b",2,TurnKind.QUESTION,null));accept(turn("risk","b",3,TurnKind.QUESTION,null));
        var sealed=accept(turn("risk","b",4,TurnKind.QUESTION,null));var run=start(sealed.analysisJobId(),"review-process");
        var risk=new Risk("severe-detection",50,a.themeId(),a.revision(),"PRIVACY_SUSPECTED");
        var stopped=service.pause(source.put(risk));assertEquals(Availability.SUSPENDED,stopped.availability());
        assertEquals(stopped,service.pause(source.put(risk)));
        var same=service.ingestCandidate(source.put(candidate("risk","one",true)));
        assertEquals(Availability.SUSPENDED,same.availability());
        assertFalse(json.writeValueAsString(same).contains("content"));
        var page=allowed(signed(PERSON,"GET",BASE,null,READ));assertEquals(1,page.path("items").size());assertEquals(b.themeId(),page.at("/items/0/themeId").asText());
        var output=new Association(first.deliveries().get(0).deliveryId(),run.input().questionRefs().get(0),"曾有关联",List.of(),List.of());
        var revoked=finish(run,Outcome.ANALYZED,List.of(output));assertEquals("SOURCE_REVOKED",revoked.state());assertNull(revoked.input());
        assertNull(jdbc.queryForObject("SELECT result_json FROM business_experience_analysis_job WHERE job_id=?",String.class,run.jobId()));
        var updated=service.ingestCandidate(source.put(candidate("risk","two",true)));
        assertEquals(2,updated.revision());assertTrue(allowed(signed(PERSON,"GET",BASE,null,READ)).path("items").size()==1);
        var permit=new ReviewPermit(REVIEWER,"confirm-risk",a.themeId(),a.revision(),ReviewDecision.CONFIRM_RISK,null);
        String proof=source.put(permit);
        var review=new ReviewRequest(permit.requestId(),a.themeId(),a.revision(),permit.decision(),null,proof);
        String url=BASE+"/themes/"+a.themeId()+"/revisions/1/review";
        assertEquals(403,deniedHttp(signed(REVIEWER,"POST",url,review,READ))); // 管理员称谓不是独立治理权
        assertEquals("DISABLED",allowed(signed(REVIEWER,"POST",url,review,REVIEW)).path("availability").asText());
        var revise=new ReviewPermit(REVIEWER,"open-correction",a.themeId(),1,ReviewDecision.APPROVE_CORRECTION,2L);
        var corrected=new ReviewRequest(revise.requestId(),a.themeId(),1,revise.decision(),2L,source.put(revise));
        assertEquals("ACTIVE",allowed(signed(REVIEWER,"POST",url,corrected,REVIEW)).path("availability").asText());
        assertEquals("DISABLED",jdbc.queryForObject("SELECT availability FROM business_experience_revision WHERE theme_id=? AND revision_no=1",String.class,a.themeId()));
        var visible=allowed(signed(PERSON,"GET",BASE,null,READ));
        assertTrue(visible.path("items").toString().contains(a.themeId()));assertEquals(2,visible.path("items").size());
        service.pause(source.put(new Risk("different-risk",50,b.themeId(),1,"RULE_CONFLICT")));
        var restore=new ReviewPermit(REVIEWER,"false-positive",b.themeId(),1,ReviewDecision.RESTORE_FALSE_POSITIVE,null);
        var restoreReq=new ReviewRequest(restore.requestId(),b.themeId(),1,restore.decision(),null,source.put(restore));
        assertEquals("ACTIVE",allowed(signed(REVIEWER,"POST",BASE+"/themes/"+b.themeId()+"/revisions/1/review",restoreReq,REVIEW)).path("availability").asText());
        source.uses.put("source-different",SourceState.WITHDRAWN);assertEquals(1,allowed(signed(PERSON,"GET",BASE,null,READ)).path("items").size());
        source.uses.put("source-risk",SourceState.UNAVAILABLE);assertEquals(503,deniedHttp(signed(PERSON,"GET",BASE,null,READ)));

        // 真实签名入口有效、角色明确也不能在默认无真实来源时返回假空经验或接受假交付。
        var disabled=new ExperienceService(jdbc,json,manager,()->null,clock);
        var http=web(disabled);
        assertEquals(503,http.perform(signed(PERSON,"GET",BASE,null,READ)).andReturn().getResponse().getStatus());
        // 服务默认关闭时，已获权员工也见明确不可用；无经验权仍先拒绝。
        var defaultClosed=web((ExperienceService)null);
        assertEquals(503,defaultClosed.perform(signed(PERSON,"GET",BASE,null,READ)).andReturn().getResponse().getStatus());
        assertEquals(403,defaultClosed.perform(signed(PERSON,"GET",BASE,null,FEEDBACK)).andReturn().getResponse().getStatus());
        assertThrows(AuthzException.class,()->disabled.completedTurn("invented-claim"));
        assertTrue(count("business_experience_governance")>=4);
        System.out.println("SALES33_EXPERIENCE_SEVERE_EXACT_PAUSE_REVIEW_AND_NO_SOURCE_FAIL_CLOSED_OK");
    }
}
