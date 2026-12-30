package com.bkanent.interview.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.common.authz.*;
import com.bkanent.common.interview.StudioInterview;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.interview.config.*;
import com.bkanent.interview.mapper.*;
import com.bkanent.interview.runtime.*;
import com.bkanent.interview.security.InterviewAuthorizationFilter;
import com.bkanent.interview.tool.InterviewTools;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import static com.bkanent.common.interview.StudioInterview.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** 原 InterviewTools/MyBatis/H2 + Gateway 真核签、原 MANAGE 短票及原题目确认入口；仅外部模型和平台签发受控。 */
public class StudioInterviewDomainContractTest {
    public static final String AUTH="interview-test-authority", AGENT_KEY="agent-test-key", SOURCE="interview-test-source";
    public final ObjectMapper json=new ObjectMapper();
    public KeyPair authority,agent,source;
    public JdbcTemplate jdbc;public StudioInterviewRpcProvider rpc;public MockMvc mvc;
    public InterviewSessionMapper sessions;public InterviewAuthorizationProperties properties;
    public final List<String> operations=List.of(INITIATE,READ);
    @BeforeEach public void setup() throws Exception {
        var gen=KeyPairGenerator.getInstance("Ed25519");authority=gen.generateKeyPair();agent=gen.generateKeyPair();source=gen.generateKeyPair();
        var ds=new DriverManagerDataSource("jdbc:h2:mem:ordinary-studio-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE","sa","");
        jdbc=new JdbcTemplate(ds);var tx=new JdbcTransactionManager(ds);
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory",".")).toAbsolutePath();
        if(!Files.isDirectory(root.resolve("sql/migrations")))root=Path.of("..").toAbsolutePath();
        var dir=root.resolve("sql/migrations");
        String schema=Files.readString(dir.resolve("20260929_interview_subagent.sql"));
        for(String table:List.of("interview_case","interview_prep_card","interview_question","interview_session"))table(schema,table);
        jdbc.execute("ALTER TABLE interview_case ADD COLUMN created_by_user_id BIGINT");
        jdbc.execute("ALTER TABLE interview_session ADD COLUMN created_by_user_id BIGINT");
        table(Files.readString(dir.resolve("20261026_interview_participant_authorization.sql")),"interview_participant");
        table(Files.readString(dir.resolve("20261026_interview_participant_ticket.sql")),"interview_participant_ticket");
        jdbc.execute("ALTER TABLE interview_participant_ticket ADD COLUMN revoked_by_user_id BIGINT");
        jdbc.execute("ALTER TABLE interview_participant_ticket ADD COLUMN revoked_by_permission_revision BIGINT");
        jdbc.execute("ALTER TABLE interview_participant_ticket ADD COLUMN revoked_operation VARCHAR(80)");
        jdbc.execute(Files.readString(dir.resolve("20261230_interview_studio_v3_receipts.sql")));
        var config=new MybatisConfiguration();config.setMapUnderscoreToCamelCase(true);
        var factory=new MybatisSqlSessionFactoryBean();factory.setConfiguration(config);factory.setDataSource(ds);
        var global=new com.baomidou.mybatisplus.core.config.GlobalConfig();global.setDbConfig(new com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig());
        global.setMetaObjectHandler(new InterviewMetaObjectHandler());factory.setGlobalConfig(global);
        var mapper=new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        for(var m:List.of(InterviewCaseMapper.class,InterviewQuestionMapper.class,InterviewSessionMapper.class,InterviewPrepCardMapper.class,
                  InterviewParticipantMapper.class,InterviewParticipantTicketMapper.class))config.addMapper(m);
        sessions=mapper.getMapper(InterviewSessionMapper.class);var cases=mapper.getMapper(InterviewCaseMapper.class);
        var questions=mapper.getMapper(InterviewQuestionMapper.class);var boundary=new InterviewTradeBoundary(cases);
        var people=new InterviewParticipantService(mapper.getMapper(InterviewParticipantMapper.class));
        ReflectionTestUtils.setField(people,"sessionMapper",sessions);ReflectionTestUtils.setField(people,"tradeBoundary",boundary);
        properties=new InterviewAuthorizationProperties();properties.setEnabled(true);
        properties.setAuthorityPublicKeys(Map.of(AUTH,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var auth=new InterviewAuthorizationService(properties,sessions,people);
        var state=new InterviewSessionStateMachine(sessions);
        ReflectionTestUtils.setField(auth,"tradeBoundary",boundary);ReflectionTestUtils.setField(state,"tradeBoundary",boundary);
        var prep=new InterviewPrepService(cases,mapper.getMapper(InterviewPrepCardMapper.class),questions,sessions,people,auth,new InterviewRuntimeProperties(),state);
        var tools=new InterviewTools(prep,auth,sessions,questions,mock(InterviewAssetMapper.class),cases,
                mock(InterviewDirectorCommandMapper.class),state,mock(InterviewReportService.class),mock(InterviewAssetService.class));
        rpc=new StudioInterviewRpcProvider(jdbc,tx,tools,auth,sessions,cases,questions,json,Map.of(AUTH,authority.getPublic()),
                Map.of(AGENT_KEY,agent.getPublic()),SOURCE,source.getPrivate());
        var controller=new InterviewController(mock(InterviewRuntimeService.class),state,sessions,prep,mock(InterviewDirectorCommandMapper.class),
                mock(InterviewReportService.class),people,properties,auth,new InterviewParticipantTicketService(mapper.getMapper(InterviewParticipantTicketMapper.class),properties,auth));
        mvc=MockMvcBuilders.standaloneSetup(controller).addFilters(new InterviewAuthorizationFilter(properties)).build();
    }
    private void table(String schema,String name){
        var m=Pattern.compile("(?s)CREATE TABLE IF NOT EXISTS "+name+" \\((.*?)\\) ENGINE=InnoDB").matcher(schema);
        assertTrue(m.find(),name);
        jdbc.execute("CREATE TABLE "+name+" ("+m.group(1).replaceAll(",\\s*(?:UNIQUE )?KEY [^(]+\\(([^)]*)\\)","")
            .replaceAll(" CHARACTER SET ascii COLLATE ascii_bin","").replaceAll(" ON UPDATE CURRENT_TIMESTAMP","")+")");
    }
    public static String nonce(){return Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));}
    public AuthzResponse auth(String actor,List<String> ops,String run,String session){
        long now=Instant.now().getEpochSecond();String nonce=nonce(),hash="e".repeat(64);var ids=Map.of("COMPANY",101L,"BROKER",41L);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(actor,3,1,false,ops,null,ids,AuthzContract.ALGORITHM,AUTH,null),authority.getPrivate());
        var ph=AuthzCanonicalHash.snapshotHash(snap);
        var ctx=AuthzSignature.sign(new AuthorizationContext(actor,3,1,ph,ops,AGENT,UUID.randomUUID().toString(),run,session,hash,hash,nonce,
            now,now+60,now+300,ids,AuthzContract.ALGORITHM,AUTH,null),authority.getPrivate());
        return new AuthzResponse(snap,ctx,AuthzSignature.sign(new AuthzFreshness(actor,3,1,AuthorizationStatus.ACTIVE,ph,now,now+30,nonce,
                AuthzContract.ALGORITHM,AUTH,null),authority.getPrivate()));
    }
    public Proof proof(String purpose,String digest,AuthzResponse auth){
        long now=Instant.now().getEpochSecond();
        return sign(AGENT,INTERVIEW,purpose,UUID.randomUUID().toString(),auth.context().actorId(),requestHash(purpose,digest,auth),now,
            Math.min(now+20,auth.freshness().notAfterEpochSecond()),AGENT_KEY,agent.getPrivate());
    }
    public Fact apply(Command command,String actor,List<String> ops){
        var auth=auth(actor,ops,command.run(),command.workSession());var p=proof("apply",command.digest(),auth);var reply=rpc.apply(command,auth,p);
        verify(reply.proof(),INTERVIEW,AGENT,"apply-reply",p.id(),actor,replyHash(p,reply.fact().digest()),Map.of(SOURCE,source.getPublic()),Instant.now());
        return reply.fact();
    }
    public Fact receipt(Command command,String actor,List<String> ops){
        var q=command.lookup();var auth=auth(actor,ops,null,null);var p=proof("receipt",q.digest(),auth);var reply=rpc.receipt(q,auth,p);
        verify(reply.proof(),INTERVIEW,AGENT,"receipt-reply",p.id(),actor,replyHash(p,reply.fact()==null?"absent":reply.fact().digest()),Map.of(SOURCE,source.getPublic()),Instant.now());
        return reply.fact();
    }
    public Command prepare(String key,String objective){
        return new Command(key,"work-a","run-a","studio-a",Action.PREPARE,null,null,new Spec("STORE_MANAGER","店长",objective,"active",30),
            List.of(new Question("发生了哪些变化？","事实",null,true),new Question("哪些环节尚未解决？","复盘",null,true)));
    }
    public Command start(String key,long sid,long version){return new Command(key,"work-b","run-b","studio-b",Action.START,sid,version,null,List.of());}
    public int count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
    public JsonNode http(String method,String path,Map<String,?> body,String actor,List<String> ops,String ticket) throws Exception{
        byte[] bytes=body==null?new byte[0]:json.writeValueAsBytes(body);String hash=AuthzCanonicalHash.bodyHash(bytes);long n=Instant.now().getEpochSecond();
        String nonce=nonce(),token="synthetic-gateway-user-session";var bind=new RequestBinding("gateway",INTERVIEW,method,path,path,List.of(),
            UUID.randomUUID().toString(),null,null,hash,hash,nonce,n,n+60);
        var ids=Map.of("BROKER",41L,"COMPANY",101L);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(actor,3,1,false,ops,null,ids,AuthzContract.ALGORITHM,AUTH,null),authority.getPrivate());
        String ph=AuthzCanonicalHash.snapshotHash(snap);
        var ctx=AuthzSignature.sign(new AuthorizationContext(actor,3,1,ph,ops,INTERVIEW,bind.requestId(),null,null,hash,
            AuthzCanonicalHash.resolveRequestHash(token,bind),nonce,n,n+60,n+300,ids,AuthzContract.ALGORITHM,AUTH,null),authority.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(actor,3,1,AuthorizationStatus.ACTIVE,ph,n,n+30,nonce,AuthzContract.ALGORITHM,AUTH,null),authority.getPrivate());
        var request=(method.equals("GET")?get(path):post(path)).content(bytes).contentType("application/json").header("Authorization","Bearer "+token)
            .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(new AuthzResponse(snap,ctx,fresh)))
            .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(bind));
        if(ticket!=null)request.header("X-Ticket",ticket);
        return json.readTree(mvc.perform(request).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }
    public String confirmHuman(long sid) throws Exception{
        String path="/interviews/"+sid;
        String ticket=http("POST",path+"/credentials",Map.of("purpose","MANAGE"),"123",operations,null).path("data").path("credential").asText();
        assertFalse(ticket.isBlank());var sheet=http("GET",path+"/questions",null,"123",operations,ticket);
        assertTrue(sheet.path("success").asBoolean());var q=sheet.path("data").path("questions");assertEquals(2,q.size());assertFalse(q.get(0).path("confirmed").asBoolean());
        assertFalse(http("GET",path+"/questions",null,"456",operations,ticket).path("success").asBoolean());
        assertFalse(http("POST",path+"/questions/confirm",Map.of("questionIds",List.of(q.get(0).path("questionId").asText())),"456",operations,ticket).path("success").asBoolean());
        var confirmed=http("POST",path+"/questions/confirm",Map.of("questionIds",List.of(q.get(0).path("questionId").asText())),"123",operations,ticket);
        assertTrue(confirmed.path("success").asBoolean(),confirmed.toString());assertEquals(1,confirmed.path("data").path("confirmedCount").asInt());
        return ticket;
    }
    @Test void ordinaryPrepareReplayAndIndependentHumanConfirmationThenActualStart() throws Exception{
        var a=prepare("a","合成门店经营目标甲");var b=prepare("b","合成门店经营目标乙");
        Fact one=apply(a,"123",operations),two=apply(b,"123",operations);
        assertEquals(Phase.PREPARED,one.phase());assertNotEquals(one.sessionId(),two.sessionId());
        assertEquals(one,apply(a,"123",operations));assertEquals(one,receipt(a,"123",operations));
        assertEquals(2,count("interview_case"));assertEquals(2,count("interview_session"));assertEquals(4,count("interview_question"));
        assertEquals("DRAFT",sessions.selectById(one.sessionId()).getStatus());
        var pending=start("start-a",one.sessionId(),0);
        assertEquals(Phase.AWAITING_CONFIRMATION,apply(pending,"123",operations).phase());
        assertNull(sessions.selectById(one.sessionId()).getStartedAt());assertEquals(0,count("interview_participant_ticket"));
        confirmHuman(one.sessionId());
        // 已选 DRAFT 版本同键不再跨版本写；原本人确认为 v1 后启动当前原场次。
        assertEquals(Phase.AWAITING_CONFIRMATION,apply(pending,"123",operations).phase());
        assertThrows(AuthzException.class,()->apply(start("wrong-version",one.sessionId(),0),"123",operations));
        var current=start("start-a-v1",one.sessionId(),1);Fact started=apply(current,"123",operations);
        assertEquals(Phase.STARTED,started.phase());assertEquals(2,started.originalVersion());assertNotNull(sessions.selectById(one.sessionId()).getStartedAt());
        assertEquals(started,apply(current,"123",operations));assertEquals(started,receipt(current,"123",List.of(READ)));
        assertEquals(Phase.STARTED,receipt(pending,"123",operations).phase());
        // 第二场仍未确认，不能因第一场成功就将整批视为全部成功。
        assertEquals("DRAFT",sessions.selectById(two.sessionId()).getStatus());assertNull(sessions.selectById(two.sessionId()).getStartedAt());
        assertEquals(one,receipt(a,"123",operations));assertEquals(2,count("interview_case"));
        assertEquals(4,count("interview_question"));assertEquals(4,count("interview_studio_v3_receipt"));
    }
    @Test void wrongActorPermissionAndMutatedRequestNeverWrite() {
        var a=prepare("a","合成原目标");var f=apply(a,"123",operations);
        assertThrows(AuthzException.class,()->apply(prepare("a","不同目的"),"123",operations));
        assertThrows(AuthzException.class,()->apply(start("b",f.sessionId(),0),"456",operations));
        assertThrows(AuthzException.class,()->apply(prepare("c","撤权不能开台"),"123",List.of(READ)));
        assertNull(receipt(a,"456",operations));assertThrows(AuthzException.class,()->receipt(a,"123",List.of(INITIATE)));
        var sel=new Selection(f.sessionId(),0L);var foreign=auth("456",operations,null,null);
        assertThrows(AuthzException.class,()->rpc.resolve(sel,foreign,proof("resolve",sel.digest(),foreign)));
        var legitimate=auth("123",operations,null,null);var signed=proof("resolve",sel.digest(),legitimate);
        assertEquals(f.sessionId(),rpc.resolve(sel,legitimate,signed).session().sessionId());
        assertThrows(AuthzException.class,()->rpc.resolve(new Selection(f.sessionId(),5L),legitimate,signed));
        assertThrows(AuthzException.class,()->rpc.apply(a,legitimate,proof("apply",a.digest(),legitimate)));
        assertEquals(1,count("interview_case"));assertEquals(2,count("interview_question"));assertEquals(1,count("interview_studio_v3_receipt"));
    }
    @Test void originalWorkbenchStartReflectedOnPendingSameObject() throws Exception{
        var a=prepare("a","真实工作台同场测试");var f=apply(a,"123",operations);var pending=start("b",f.sessionId(),0);
        assertEquals(Phase.AWAITING_CONFIRMATION,apply(pending,"123",operations).phase());
        String ticket=confirmHuman(f.sessionId());
        assertTrue(http("POST","/interviews/"+f.sessionId()+"/start",null,"123",operations,ticket).path("success").asBoolean());
        assertEquals(Phase.STARTED,receipt(pending,"123",operations).phase());
        assertEquals(1,count("interview_session"));assertEquals(2,count("interview_question"));
    }
    @Test void newInitiateSameWorkBecomesStartedOnlyAfterOriginalManualStart() throws Exception{
        var a=prepare("initiate","发起原普通目标");
        var cmd=new Command(a.key(),a.work(),a.run(),a.workSession(),Action.PREPARE_START,null,null,a.spec(),a.questions());
        var f=apply(cmd,"123",operations);
        assertEquals(Phase.AWAITING_CONFIRMATION,f.phase());assertEquals(f,receipt(cmd,"123",operations));
        assertEquals(f,apply(cmd,"123",operations));assertEquals(1,count("interview_case"));
        String ticket=confirmHuman(f.sessionId());
        assertEquals(Phase.AWAITING_CONFIRMATION,receipt(cmd,"123",operations).phase());
        assertTrue(http("POST","/interviews/"+f.sessionId()+"/start",null,"123",operations,ticket).path("success").asBoolean());
        var started=receipt(cmd,"123",operations);assertEquals(Phase.STARTED,started.phase());assertEquals(2,started.originalVersion());
        assertEquals(f.sessionId(),started.sessionId());assertEquals(f.caseId(),started.caseId());
        assertEquals(1,count("interview_case"));assertEquals(2,count("interview_question"));
    }
    @Test void simultaneousIdenticalOpenOnlyOneOriginalCase() throws Exception{
        var a=prepare("same","幂等并发原目标");
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try{var one=pool.submit(()->apply(a,"123",operations));var two=pool.submit(()->apply(a,"123",operations));
            assertEquals(one.get(),two.get());assertEquals(1,count("interview_case"));assertEquals(1,count("interview_session"));
            assertEquals(2,count("interview_question"));assertEquals(1,count("interview_studio_v3_receipt"));
        }finally{pool.shutdownNow();}
    }
}
