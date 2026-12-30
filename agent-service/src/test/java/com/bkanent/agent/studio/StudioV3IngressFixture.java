package com.bkanent.agent.studio;

import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.*;
import com.bkanent.agent.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.mockito.Mockito.*;

/** 仅受控测试使用：真实入口、工作服务和受管 SQL；仅模型、异步执行及认证边界为替身。 */
final class StudioV3IngressFixture {
    final ObjectMapper mapper=new ObjectMapper();
    final DriverManagerDataSource ds=new DriverManagerDataSource("jdbc:h2:mem:v3i-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;INIT=CREATE SCHEMA IF NOT EXISTS bk_agent\\;SET SCHEMA bk_agent","sa","");
    final JdbcTemplate jdbc=new JdbcTemplate(ds);
    final StudioRepository db=new StudioRepository(jdbc,new DataSourceTransactionManager(ds));
    final StudioJson json=new StudioJson(mapper); final StudioConversationService conversations=new StudioConversationService(db,json);
    final StudioIdentity identity=mock(StudioIdentity.class);final SupervisorModelTurn model=mock(SupervisorModelTurn.class);
    final SupervisorAsyncWorkflowService workflows=mock(SupervisorAsyncWorkflowService.class);
    final SupervisorWorkflowQueryService queries=mock(SupervisorWorkflowQueryService.class);
    final OrchestrationStore orchestration=mock(OrchestrationStore.class);
    final StudioWorkspaceService workspaces=new StudioWorkspaceService(db,json,workflows,queries,orchestration,mock(StudioListingReader.class));
    final AtomicReference<String> modelDecision=new AtomicReference<>("{\"intent\":\"CHAT\",\"selection\":null,\"reply\":\"隔离测试答复\"}");
    final AtomicInteger issued=new AtomicInteger();
    final StudioConversationIngress ingress;
    StudioV3IngressFixture() throws Exception {this(false);}
    StudioV3IngressFixture(boolean legacy) throws Exception {
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory",".")).toAbsolutePath();
        if(!Files.isDirectory(root.resolve("sql/migrations")))root=Path.of("..").toAbsolutePath();
        for(String file:List.of("20261015_studio_workspace.sql","20261230_studio_v3_conversations.sql","20261230_studio_v3_ingress.sql","20261230_studio_v3_notices.sql","20261230_studio_v3_anchors.sql","20261230_studio_v3_listing_read_goal.sql","20261230_studio_v3_listing_submission.sql","20261230_studio_v3_customer_goals.sql","20261230_studio_v3_interview_goals.sql")){
            new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations").resolve(file))).execute(ds);
            if(legacy && "20261015_studio_workspace.sql".equals(file)){
                for(var pair:Map.of("old-own","isolated-a","old-other","isolated-b").entrySet()){
                    String work=pair.getKey(),owner=pair.getValue();boolean mine="old-own".equals(work);
                    jdbc.update("INSERT INTO studio_work(work_id,owner_id,session_id,creation_request_id,creation_hash,title,goal,context_json,ui_json,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                        work,owner,mine?"old-session":"old-private-session","original:"+work,"a".repeat(64),mine?"迁移前的原工作":"隔离他人工作","历史目标","{}","{}",100L,100L);
                    jdbc.update("INSERT INTO studio_run(work_id,request_id,owner_id,run_id,async_workflow_id,context_revision,input_json,created_at_ms) VALUES (?,?,?,?,?,?,?,?)",work,"old-command",owner,mine?"old-run":"old-secret-run","old-async:"+work,1,"{}",101L);
                    jdbc.update("INSERT INTO studio_message(message_id,work_id,request_id,task_id,role,content,created_at_ms) VALUES (?,?,?,?,?,?,?)",mine?"old-message":"old-secret-message",work,"old-command",mine?"old-run":"old-secret-run","user",mine?"历史消息原文":"其他账号的历史",102L);
                }
            }
        }
        when(identity.owner()).thenReturn("isolated-a");
        when(model.call(anyList(),anyList())).thenAnswer(i->new AssistantMessage(modelDecision.get()));
        when(workflows.submitWorkflow(any())).thenAnswer(i->{SupervisorTaskRequest req=i.getArgument(0);int n=issued.incrementAndGet();return new SupervisorAsyncWorkflowCreateResponse(req.sessionId(),req.continueRunId()==null?"run-"+n:req.continueRunId(),"async-"+n,"ACCEPTED","trace-"+n);});
        when(workflows.queryStatus(anyString(),anyString())).thenReturn(new SupervisorAsyncWorkflowStatusResponse("s","r","a","RUNNING",null,null,"t"));
        ingress=new StudioConversationIngress(db,json,conversations,workspaces,new StudioConversationIntentGraph(model,mapper),List.of());
    }
    void choose(String intent,String label) throws Exception {
        var v=new LinkedHashMap<String,Object>();v.put("intent",intent);v.put("selection",label);v.put("reply","分类结果");modelDecision.set(mapper.writeValueAsString(v));
    }
}
