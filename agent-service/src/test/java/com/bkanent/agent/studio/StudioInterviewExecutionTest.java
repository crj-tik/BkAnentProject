package com.bkanent.agent.studio;

import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.common.interview.StudioInterview.*;
import org.junit.jupiter.api.*;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实 Agent 的会话、工作、原运行关联、目标账与事件版本；业务域签名原方法见独立真实 Interview H2 回归。 */
class StudioInterviewExecutionTest {
    StudioV3IngressFixture f;StudioInterviewExecution exec;StudioInterviewTransport transport;StudioConversationEvents events;
    final String owner="123",phrase="请发起访谈：门店经营｜店长｜复盘本月带看；社区专家｜社区专家｜核实供需结构";
    String cid;
    Map<String,Fact> facts=new HashMap<>();
    @BeforeEach void setup()throws Exception{
        f=new StudioV3IngressFixture();
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory",".")).toAbsolutePath();
        if(!Files.isDirectory(root.resolve("sql/migrations")))root=Path.of("..").toAbsolutePath();
        new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/20261230_studio_v3_interview_goals.sql"))).execute(f.ds);
        transport=mock(StudioInterviewTransport.class);exec=new StudioInterviewExecution(f.db,f.json,transport);
        when(transport.read(any())).thenAnswer(i->{StudioInterviewExecution.Anchor a=i.getArgument(0);return a.commandHash()==null?null:facts.get(a.key());});
        when(transport.apply(any(),any())).thenAnswer(i->{StudioInterviewExecution.Anchor a=i.getArgument(0);Command c=i.getArgument(1);
            return facts.computeIfAbsent(a.key(),k->new Fact(c.target()==null?11+a.ordinal():c.target(),30+a.ordinal(),0,
                c.action()==Action.PREPARE?Phase.PREPARED:Phase.AWAITING_CONFIRMATION));});
        cid=(String)f.conversations.create(owner,Map.of("requestId","c")).get("conversationId");
        events=new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(exec));
        f.ingress.bindInterview(exec);f.choose("NEW_WORK",null);
    }
    private Map<String,Object> admitted(String goal,String text,List<Map<String,Object>> refs){
        var decision=new LinkedHashMap<String,Object>();decision.put("intent","NEW_WORK");decision.put("selection",null);decision.put("reply","");decision.put("goalEvidence",goal);f.modelDecision.set(f.json.write(decision));
        // 使用原 V3 受理事务冻结业务目标，而非测试绕过入口逐条登记。
        return f.ingress.submit(owner,cid,Map.of("requestId","same","content",text,"businessRefs",refs),()->{});
    }
    private ToolLoopState state(Map<String,Object> receipt,String text){
        String work=(String)receipt.get("workId");
        var state=new ToolLoopState();state.userId=owner;state.runId=(String)receipt.get("runId");
        state.sessionId=(String)f.db.work(owner,work,false).get("session_id");
        state.request=new SupervisorTaskRequest(state.sessionId,owner,state.runId,"trace",text,Map.of("workId",work),"studio",false);
        return state;
    }
    private String drafts(String title){
        return f.json.write(Map.of("drafts",List.of(
            Map.of("target",1,"questions",List.of(Map.of("content",title,"focusLabel","门店复盘","core",true))),
            Map.of("target",2,"questions",List.of(Map.of("content","观察到了什么？","focusLabel","供需","core",true))))));
    }
    private ToolContext context(ToolLoopState s){return new ToolContext(Map.of("userId",owner,"runId",s.runId,"sessionId",s.sessionId));}
    private List<Map<String,Object>> notices(){return f.json.objects(events.read(owner,cid,null,20).get("items"));}
    @Test void actualInitiateNotCompleteUntilBothOriginalObjectsStarted() {
        assertTrue(StudioInterviewExecution.eligible(StudioInterviewExecution.INITIATE,phrase,List.of(),List.of()));
        var rec=admitted(StudioInterviewExecution.INITIATE,phrase,List.of());var s=state(rec,phrase);
        assertTrue(exec.admitted(s));assertNull(exec.completion(s));assertTrue(notices().isEmpty());
        var cb=exec.capability(s).callback();
        assertThrows(StudioException.class,()->cb.call(drafts("如何复盘？"),new ToolContext(Map.of("userId","456","runId",s.runId,"sessionId",s.sessionId))));
        assertThrows(StudioException.class,()->cb.call("{\"drafts\":[],\"confirm\":true}",context(s)));
        verify(transport,never()).apply(any(),any());
        var response=cb.call(drafts("如何复盘？"),context(s));assertTrue(response.contains("awaitingOriginalConfirmation"));assertFalse(response.contains("sessionId"));
        assertNull(exec.completion(s));var initial=notices().get(0);
        assertEquals("PARTIAL",initial.get("status"));assertEquals(2,f.json.objects(initial.get("objectOutcomes")).size());
        for(var outcome:f.json.objects(initial.get("objectOutcomes"))){
            assertEquals("PENDING",outcome.get("status"));assertEquals("INTERVIEW_TARGET",f.json.object(outcome.get("ref")).get("type"));
            assertEquals("INTERVIEW_SESSION",f.json.object(outcome.get("receiptRef")).get("type"));
        }
        var ordered=facts.entrySet().stream().sorted(Comparator.comparing(e->e.getValue().sessionId())).toList();
        var first=ordered.get(0);facts.put(first.getKey(),new Fact(first.getValue().sessionId(),first.getValue().caseId(),2,Phase.STARTED));
        assertNull(exec.completion(s));var middle=notices().get(0);assertEquals("PARTIAL",middle.get("status"));assertNotEquals(initial.get("version"),middle.get("version"));
        var second=ordered.get(1);facts.put(second.getKey(),new Fact(second.getValue().sessionId(),second.getValue().caseId(),2,Phase.STARTED));
        assertTrue(exec.completion(s).contains("全部"));var done=notices().get(0);
        assertEquals("SUCCEEDED",done.get("status"));assertEquals(initial.get("eventId"),done.get("eventId"));
        assertTrue(f.json.objects(done.get("objectOutcomes")).stream().allMatch(v->"SUCCEEDED".equals(v.get("status"))));
        // 同键改变 model draft 被拒，原确认与会话目标绝不会被替换。
        assertThrows(StudioException.class,()->cb.call(drafts("不同候选题"),context(s)));
        assertEquals(2,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_interview_goal",Integer.class));
        doThrow(new StudioException(org.springframework.http.HttpStatus.FORBIDDEN,"ACTION_NOT_ALLOWED","已撤权")).when(transport).read(any());
        assertTrue(notices().isEmpty());assertNull(exec.completion(s));
    }
    @Test void genericWorkClassificationCannotReplaceHumanConfirmationForRecognizedInterview(){
        var r=f.ingress.submit(owner,cid,Map.of("requestId","ambiguous","content",phrase),()->{});
        assertEquals("CLARIFY",r.get("intent"));assertNull(r.get("workId"));
        assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_interview_goal",Integer.class));
    }
    @Test void falseIntentAndUnselectedTargetsNeverAuthorizePreparationOrStart(){
        for(String value:List.of("不要发起访谈：门店经营｜店长｜复盘","如何发起访谈","他说发起访谈：门店经营｜店长｜复盘","请发起访谈：二手正式卖方｜卖方｜已成交",
                "请发起访谈：门店经营｜店长｜复盘；门店经营｜店长｜复盘","请发起访谈：门店经营｜店长")){
            assertFalse(StudioInterviewExecution.eligible(StudioInterviewExecution.INITIATE,value,List.of(),List.of()),value);
        }
        assertFalse(StudioInterviewExecution.eligible(StudioInterviewExecution.PREPARE,phrase,List.of(),List.of()));
        assertTrue(StudioInterviewExecution.eligible(StudioInterviewExecution.PREPARE,phrase.replace("发起","准备"),List.of(),List.of()));
        assertFalse(StudioInterviewExecution.eligible(StudioInterviewExecution.START,"请启动这场访谈",List.of(),List.of()));
        var r=Map.<String,Object>of("type","interviewSession","id","77","sourceSystem","interview-governance","sourceRevision","row:1","interviewStatus","QUESTIONS_CONFIRMED");
        assertTrue(StudioInterviewExecution.eligible(StudioInterviewExecution.START,"请启动这场访谈",List.of(r),
            List.of(Map.of("type","INTERVIEW_SESSION","id","77","version",1))));
        assertFalse(StudioInterviewExecution.eligible(StudioInterviewExecution.START,"请启动这场访谈",List.of(r),
            List.of(Map.of("type","INTERVIEW_SESSION","id","77","version",0))));
        assertFalse(StudioInterviewExecution.eligible(StudioInterviewExecution.START,"不要启动这场访谈",List.of(r),
            List.of(Map.of("type","INTERVIEW_SESSION","id","77","version",1))));
    }
    @Test void preparationOnlyCanFinishWithOriginalCandidatesButNeverClaimStart(){
        var text=phrase.replace("发起","准备");var rec=admitted(StudioInterviewExecution.PREPARE,text,List.of());var s=state(rec,text);
        assertNull(exec.completion(s));exec.capability(s).callback().call(drafts("复盘什么？"),context(s));
        assertTrue(exec.completion(s).contains("未开台开始"));assertEquals("SUCCEEDED",notices().get(0).get("status"));
        assertTrue(f.json.objects(notices().get(0).get("objectOutcomes")).stream().allMatch(v->f.json.number(f.json.object(v.get("receiptRef")).get("version"))==0));
    }
}
