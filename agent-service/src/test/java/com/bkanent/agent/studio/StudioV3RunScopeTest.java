package com.bkanent.agent.studio;

import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.ToolLoopState;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真实原 MVC /messages 和 MySQL 模式 H2 原工作、运行、消息、回执；不发领域业务写。 */
class StudioV3RunScopeTest {
    static final String OWNER="isolated-a",BASE="/agent/studio/v3/conversations/";

    MockMvc http(StudioV3IngressFixture f){return MockMvcBuilders.standaloneSetup(new StudioConversationCommandController(f.identity,f.ingress))
            .setControllerAdvice(new StudioExceptionHandler()).build();}
    String conversation(StudioV3IngressFixture f){return (String)f.conversations.create(OWNER,Map.of("requestId","new-conversation")).get("conversationId");}
    Map<String,Object> send(StudioV3IngressFixture f,MockMvc http,String cid,Map<String,Object> body){
        try{return f.json.object(f.json.read(http.perform(post(BASE+cid+"/messages").contentType("application/json").content(f.json.write(body)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).get("data"));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    Map<String,Object> newRun(StudioV3IngressFixture f,MockMvc http,String cid,Map<String,Object> body){
        return f.db.transaction(()->{
            var receipt=send(f,http,cid,body);
            // 正式调用点是 UPDATE 原 /messages receipt 后；这里用真实原 HTTP + 同事务模拟安装该钩子，
            // 中央合入钩子后这一步为同结果幂等复核，绝不会创建第二个标志。
            StudioV3RunScope.record(f.db,f.json,OWNER,cid,(String)body.get("requestId"),receipt);return receipt;
        });
    }
    ToolLoopState state(StudioV3IngressFixture f,Map<String,Object> receipt){
        String work=(String)receipt.get("workId"),run=(String)receipt.get("runId"),session=(String)f.db.work(OWNER,work,false).get("session_id");
        var s=new ToolLoopState();s.userId=OWNER;s.runId=run;s.sessionId=session;
        s.request=new SupervisorTaskRequest(session,OWNER,run,"trace","原工作",Map.of("workId",work),"studio",true);return s;
    }
    int markers(StudioV3IngressFixture f){return f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_command WHERE kind='V3_RUN_SCOPE'",Integer.class);}

    @Test void actualMessagesReceiptPersistsOneScopeAndHistoricalReceiptCanRecoverWithoutMarker()throws Exception{
        var f=new StudioV3IngressFixture();var http=http(f);var scope=new StudioV3RunScope(f.db,f.json);String cid=conversation(f);
        f.choose("NEW_WORK",null);var b=Map.<String,Object>of("requestId","one","content","查找房源");
        var r=newRun(f,http,cid,b);var s=state(f,r);assertEquals(1,markers(f));assertTrue(scope.isV3Run(s));
        assertEquals(r,newRun(f,http,cid,b));assertEquals(1,markers(f));assertEquals(1,f.issued.get());
        // 模拟前一候选部署前没有 scope marker 的真实原回执，不需旧客户端重传，不会另开工作。
        f.jdbc.update("DELETE FROM studio_command WHERE kind='V3_RUN_SCOPE'");assertEquals(0,markers(f));assertTrue(scope.isV3Run(s));
        assertEquals(1,f.issued.get());
        f.db.transaction(()->{StudioV3RunScope.record(f.db,f.json,OWNER,cid,"one",r);return null;});assertEquals(1,markers(f));
        // 单纯修改现有回执不能变成通用执行：重要证据丢失明确不可核实。
        f.jdbc.update("UPDATE studio_v3_receipt SET result_json=NULL WHERE owner_id=? AND conversation_id=? AND request_id=?",OWNER,cid,"one");
        assertThrows(StudioException.class,()->scope.isV3Run(s));
    }

    @Test void oldV2RunsAndTheirPrefixAndHintStayOldEvenAfterMigrationAndV3Wait()throws Exception{
        var f=new StudioV3IngressFixture(true);var http=http(f);var scope=new StudioV3RunScope(f.db,f.json);
        var old=Map.<String,Object>of("workId","old-own","runId","old-run");var s=state(f,old);
        s.request=new SupervisorTaskRequest(s.sessionId,OWNER,s.runId,"trace","原工作",Map.of("workId","old-own","studioV3",true),"studio",true);
        assertFalse(scope.isV3Run(s));
        // 原 V2 /works 新运行请求号可带常规文本；仅前缀与已迁入会话绝不成为 V3 的来源。
        when(f.workflows.queryStatus(anyString(),anyString())).thenReturn(new SupervisorAsyncWorkflowStatusResponse("s","r","a","COMPLETED",null,null,"t"));
        var direct=f.workspaces.submit(OWNER,"old-own",Map.of("requestId","v3-"+"a".repeat(64),"mode","NEW","message","旧入口查找房源","expectedContextRevision",1));
        var ds=state(f,Map.of("workId","old-own","runId",direct.get("runId")));assertFalse(scope.isV3Run(ds));
        assertEquals(0,markers(f));
        // 开关已启用后，由真实旧 /works 入口直接建工也不生成 V3 link 或 scope。
        var unlinked=f.workspaces.create(OWNER,Map.of("requestId","plain-v2","goal","原独立工作"));
        String v2Work=(String)unlinked.get("workId");var v2=f.workspaces.submit(OWNER,v2Work,Map.of("requestId","plain-run","mode","NEW","message","原工作查找房源","expectedContextRevision",1));
        assertFalse(scope.isV3Run(state(f,Map.of("workId",v2Work,"runId",v2.get("runId")))));
        // 原 WAIT_INPUT 沿用真实已存在 Run。本测试使用同一原 V2 运行并由 V3 接收补充。
        String run=ds.runId,session=ds.sessionId;
        f.choose("WAIT_INPUT","W1");
        when(f.queries.findWorkflow(run,OWNER)).thenReturn(Optional.of(new SupervisorWorkflowView(session,run,"trace","WAITING_USER_INPUT",null,List.of(),List.of(),null,null,null,null)));
        when(f.orchestration.originalRequest(run)).thenReturn(new SupervisorTaskRequest(session,OWNER,run,"trace","原目标",Map.of("contextRevision",1,"workId","old-own","userId",OWNER),"studio",true));
        var wait=newRun(f,http,"legacy:old-own",Map.of("requestId","wait-old","content","预算三百万","targetWorkId","old-own"));
        assertEquals("WAIT_INPUT",wait.get("intent"));assertEquals(run,wait.get("runId"));assertFalse(scope.isV3Run(ds));assertEquals(0,markers(f));
    }

    @Test void sameWorkNewV3RunHasIndependentScopeAndWaitRetainsOriginal()throws Exception{
        var f=new StudioV3IngressFixture(true);var http=http(f);var scope=new StudioV3RunScope(f.db,f.json);
        when(f.workflows.queryStatus(anyString(),anyString())).thenReturn(new SupervisorAsyncWorkflowStatusResponse("s","r","a","COMPLETED",null,null,"t"));
        f.choose("NEW_RUN","W1");var a=newRun(f,http,"legacy:old-own",Map.of("requestId","new-round","content","基于原工作再查一次房源","targetWorkId","old-own"));
        assertEquals("NEW_RUN",a.get("intent"));assertEquals("old-own",a.get("workId"));var s=state(f,a);
        assertTrue(scope.isV3Run(s));assertFalse(scope.isV3Run(state(f,Map.of("workId","old-own","runId","old-run"))));
        assertEquals(1,markers(f));
        f.choose("WAIT_INPUT","W1");String run=s.runId,session=s.sessionId;
        when(f.queries.findWorkflow(run,OWNER)).thenReturn(Optional.of(new SupervisorWorkflowView(session,run,"trace","WAITING_USER_INPUT",null,List.of(),List.of(),null,null,null,null)));
        when(f.orchestration.originalRequest(run)).thenReturn(new SupervisorTaskRequest(session,OWNER,run,"trace","原目标",Map.of("contextRevision",1,"workId","old-own","userId",OWNER),"studio",true));
        var wait=newRun(f,http,"legacy:old-own",Map.of("requestId","wait-new","content","确认预算三万元","targetWorkId","old-own"));
        assertEquals(run,wait.get("runId"));assertTrue(scope.isV3Run(s));assertEquals(1,markers(f));
        // 原本人补充完成后，调度的真实结束状态才允许同工作开启新 Run。
        when(f.queries.findWorkflow(run,OWNER)).thenReturn(Optional.of(new SupervisorWorkflowView(session,run,"trace","COMPLETED",null,List.of(),List.of(),null,null,null,null)));
        f.choose("CONTINUE_WORK","W1");var b=newRun(f,http,"legacy:old-own",Map.of("requestId","second-round","content","继续核对结果","targetWorkId","old-own"));
        assertEquals("CONTINUE_WORK",b.get("intent"));assertNotEquals(run,b.get("runId"));assertTrue(scope.isV3Run(state(f,b)));assertTrue(scope.isV3Run(s));assertEquals(2,markers(f));
    }

    @Test void markerCannotComeFromClientHintOrAnUnrelatedRunAndDatabaseErrorStopsScopeInspection()throws Exception{
        var f=new StudioV3IngressFixture();var http=http(f);var scope=new StudioV3RunScope(f.db,f.json);String cid=conversation(f);
        f.choose("NEW_WORK",null);var r=newRun(f,http,cid,Map.of("requestId","create","content","查找房源"));var s=state(f,r);
        s.request=new SupervisorTaskRequest(s.sessionId,OWNER,s.runId,"trace","其他",Map.of("workId","foreign-work"),"studio",true);
        assertThrows(StudioException.class,()->scope.isV3Run(s));
        var other=new ToolLoopState();other.userId="isolated-b";other.sessionId=s.sessionId;other.runId=s.runId;other.request=s.request;
        assertFalse(scope.isV3Run(other)); // 另一用户的真源不是本用户 V3 来源；外层身份校验继续独立拒绝。
        assertThrows(StudioException.class,()->StudioV3RunScope.record(f.db,f.json,OWNER,cid,"create",r));
        f.jdbc.update("DELETE FROM studio_command WHERE kind='V3_RUN_SCOPE'");
        f.jdbc.update("UPDATE studio_v3_receipt SET result_json=NULL WHERE owner_id=? AND conversation_id=? AND request_id=?",OWNER,cid,"create");
        assertThrows(StudioException.class,()->scope.isV3Run(state(f,r))); // 首条新版原运行证据缺失，绝不按旧工具继续。
        var broken=mock(StudioRepository.class);when(broken.queryForList(anyString(),any(),any(),any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("unavailable"));
        var unavailable=new StudioV3RunScope(broken,f.json);
        assertThrows(StudioException.class,()->unavailable.isV3Run(state(f,r)));
        f.jdbc.execute("DROP TABLE studio_v3_work_link");
        assertThrows(StudioException.class,()->scope.isV3Run(state(f,r)));
    }
}
