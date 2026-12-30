package com.bkanent.agent.studio;

import com.bkanent.agent.config.AgentMetaObjectHandler;
import com.bkanent.agent.mapper.AgentWorkflowCheckpointMapper;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.orchestration.SupervisorModelTurn;
import com.bkanent.agent.service.*;
import com.bkanent.agent.workflow.DbGraphCheckpointStore;
import com.bkanent.agent.workflow.SupervisorWorkflowState;
import com.bkanent.common.agent.*;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

 /** 隔离 H2 的真实原工作/原检查点/原成果读回；不恢复或办理未结束 V3，也不切换目标环境。 */
class StudioV3AdditiveRollbackReadTest {
    @TempDir Path dir;
    private final List<Connection> liveDatabases=new ArrayList<>();
    @AfterEach void closeLiveDatabases()throws SQLException{
        for(Connection connection:liveDatabases)connection.close();
    }
    static final String ACTOR="123",OTHER="456",RUN="old-run",REQ="old-request",OLD="/agent/studio/v1",NEW="/agent/studio/v3/conversations";
    static final List<String> V3=List.of("conversations","ingress","notices","anchors","listing_read_goal","listing_submission","customer_goals","interview_goals");
    static final List<String> NEW_TABLES=List.of("studio_v3_conversation","studio_v3_work_link","studio_v3_message","studio_v3_receipt","studio_v3_notice","studio_v3_anchor","studio_v3_listing_read_goal","studio_v3_listing_submission","studio_v3_customer_goal","studio_v3_interview_goal");
    static final List<Class<?>> COMPONENTS=List.of(StudioConversationService.class,StudioConversationIntentGraph.class,StudioConversationIngress.class,
        StudioConversationEvents.class,StudioConversationController.class,StudioConversationCommandController.class,StudioConversationEventController.class,StudioV3RunScope.class);
    @Configuration(proxyBeanMethods=false)
    @Import({StudioConversationService.class,StudioConversationIntentGraph.class,StudioConversationIngress.class,StudioConversationEvents.class,
        StudioConversationController.class,StudioConversationCommandController.class,StudioConversationEventController.class,StudioV3RunScope.class})
    static class FeatureComponents{}

    record Fixture(DriverManagerDataSource ds,JdbcTemplate jdbc,ObjectMapper mapper,StudioJson json,StudioRepository db,
        StudioWorkspaceService works,StudioArtifactsService artifacts,DbGraphCheckpointStore checkpoints,
        OrchestrationStore runs,SupervisorWorkflowQueryService queries,StudioIdentity identity,StudioController legacy){}
    record Old(String work,String other,String session,String series,String version,String revision){}
    private Fixture open(Path root,boolean initial)throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:file:"+dir.resolve("agent").toAbsolutePath()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE","sa","");
        // 同一 H2 文件库在本阶段保持至少一个实体连接，避免每次 JdbcTemplate 读写后隐式关闭重开。
        // 两阶段之间仍明确 SHUTDOWN，并从真实磁盘新连接复核全部历史和新增回执，不用内存库替代。
        liveDatabases.add(ds.getConnection());
        var jdbc=new JdbcTemplate(ds);var mapper=new ObjectMapper().findAndRegisterModules();var json=new StudioJson(mapper);var db=new StudioRepository(jdbc,new DataSourceTransactionManager(ds));
        if(initial){
            for(String name:List.of("20261015_studio_workspace.sql","20260918_agent_workflow_approval_claim.sql","20261004_supervisor_orchestration.sql"))
                StudioV3ColdRecoveryTest.schema(root,ds,name);
            String bootstrap=Files.readString(root.resolve("sql/migrations/20261013_mysql_init_bootstrap.sql"));
            for(String name:List.of("agent_workflow_checkpoint","agent_event_audit")){
                int start=bootstrap.indexOf("CREATE TABLE IF NOT EXISTS "+name+" (");int end=bootstrap.indexOf(") ENGINE=",start);
                assertTrue(start>=0&&end>start);
                jdbc.execute(bootstrap.substring(start,end+1).replaceAll("(?m)^\\s+KEY [^\\n]+\\n","").replaceAll(",\\s*\\)\\s*$",")"));
            }
        }
        var cfg=new MybatisConfiguration();cfg.setMapUnderscoreToCamelCase(true);
        var factory=new MybatisSqlSessionFactoryBean();factory.setConfiguration(cfg);factory.setDataSource(ds);
        var global=new com.baomidou.mybatisplus.core.config.GlobalConfig();global.setMetaObjectHandler(new AgentMetaObjectHandler());factory.setGlobalConfig(global);
        var sessions=new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));cfg.addMapper(AgentWorkflowCheckpointMapper.class);
        var checkpoints=new DbGraphCheckpointStore(sessions.getMapper(AgentWorkflowCheckpointMapper.class),mapper);
        var auth=mock(AuthPermissionRpcService.class);
        when(auth.hasPermission(eq(123L),anyString())).thenAnswer(i->Set.of("agent.workflow.read","agent.workflow.artifact.read").contains(i.getArgument(1,String.class)));
        var perms=new AgentPermissionService(auth,mock(PermissionAuditService.class));
        var queries=new SupervisorWorkflowQueryService(checkpoints,mock(com.bkanent.agent.memory.MemoryStoreClient.class),perms,mapper);
        var runs=new OrchestrationStore(jdbc,mapper);
        var works=new StudioWorkspaceService(db,json,mock(SupervisorAsyncWorkflowService.class),queries,runs,mock(StudioListingReader.class));
        var artifacts=new StudioArtifactsService(db,json,queries,works,mock(StudioListingReader.class));
        var identity=mock(StudioIdentity.class);when(identity.owner()).thenReturn(ACTOR);when(identity.can("agent.workflow.artifact.read")).thenReturn(true);
        var commands=new StudioCommandService(db,json,works,artifacts,null);
        return new Fixture(ds,jdbc,mapper,json,db,works,artifacts,checkpoints,runs,queries,identity,new StudioController(identity,works,artifacts,null,commands));
    }
    private Old seed(Fixture f){
        var a=f.works.create(ACTOR,Map.of("requestId","old-create","goal","旧真实工作历史"));
        var b=f.works.create(OTHER,Map.of("requestId","other-create","goal","他人私有历史"));
        String w=f.json.text(a.get("workId")),other=f.json.text(b.get("workId")),s=f.json.text(a.get("sessionId"));
        var orig=new SupervisorTaskRequest(s,ACTOR,RUN,RUN,"旧用户原文",Map.of("workId",w,"contextRevision",1),"studio",true);
        f.runs.register(RUN,orig);
        f.jdbc.update("INSERT INTO studio_run(work_id,request_id,owner_id,run_id,async_workflow_id,context_revision,artifacts_synced,input_json,created_at_ms) VALUES(?,?,?,?,?,1,1,'{}',110)",w,REQ,ACTOR,RUN,"old-async");
        f.jdbc.update("INSERT INTO studio_message(message_id,work_id,request_id,task_id,role,content,created_at_ms) VALUES('old-user',?,?,?,'user','旧用户原文',111)",w,REQ,RUN);
        f.works.recordReceipt(ACTOR,w,"old-command","a".repeat(64),"RUN","ACCEPTED",Map.of("run",Map.of("runId",RUN,"sessionId",s)));
        var artifact=f.artifacts.create(ACTOR,w,RUN,"old-artifact","marketing.draft","旧原成果",Map.of("body","旧原成果正文"),List.of(),1,"AGENT");
        var pending=new ApprovalRequest("old-pending",RUN,s,"TOOL_CALL","TOOL_BATCH","b".repeat(64),3,"旧原待审批","原待决策保留",Map.of(),
                "ExecuteTool","Complete","Complete",0,0,RUN);
        f.checkpoints.save(new SupervisorWorkflowState(s,RUN,RUN,ACTOR,"旧用户原文",WorkflowStatus.WAITING_USER_APPROVAL,"listing-agent",
                Map.of(),List.of(),List.of("old-artifact"),null,pending,null,null));
        f.jdbc.update("INSERT INTO agent_workflow_approval_claim(approval_id,task_id,session_id,approval_version,decision_status,result_json) VALUES('old-prior',?,?,2,'APPROVED','{\"fixed\":true}')",RUN,s);
        return new Old(w,other,s,f.json.text(artifact.get("seriesId")),f.json.text(artifact.get("version")),f.json.text(artifact.get("revisionId")));
    }
    private JsonNode oldRows(Fixture f,Old o){
        var m=new TreeMap<String,Object>();
        for(String table:List.of("studio_work","studio_command","studio_run","studio_message","studio_artifact_series"))
            m.put(table,f.jdbc.queryForList("SELECT * FROM "+table+" WHERE work_id IN (?,?) ORDER BY 1,2",o.work(),o.other()));
        m.put("studio_artifact_revision",f.jdbc.queryForList("SELECT * FROM studio_artifact_revision WHERE series_id=? ORDER BY version_no",o.series()));
        m.put("agent_orchestration_run",f.jdbc.queryForList("SELECT * FROM agent_orchestration_run WHERE run_id=?",RUN));
        m.put("agent_workflow_checkpoint",f.jdbc.queryForList("SELECT * FROM agent_workflow_checkpoint WHERE task_id=? ORDER BY checkpoint_version",RUN));
        m.put("agent_workflow_approval_claim",f.jdbc.queryForList("SELECT * FROM agent_workflow_approval_claim WHERE task_id=? ORDER BY id",RUN));
        return f.mapper.valueToTree(m);
    }
    private void migrate(Path root,Fixture f)throws Exception{
        int required=0;
        for(String part:V3){
            String name="20261230_studio_v3_"+part+".sql";
            StudioV3ColdRecoveryTest.schema(root,f.ds,name);
            required+=part.equals("conversations")?3:1;
            var present=f.jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema='public' ORDER BY table_name",String.class);
            System.out.println("P5_MIGRATION_STEP "+name+" path="+root.resolve("sql/migrations").resolve(name).toRealPath()+" expectedTables="+required+" actualV3Tables="+present.stream().filter(t->t.startsWith("studio_v3_")).count());
            for(String table:NEW_TABLES.subList(0,required)){
                assertTrue(present.contains(table),name+" 后缺表 "+table);
                assertNotNull(f.jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class));
            }
        }
    }
    private ApplicationContextRunner context(Fixture f){
        var model=mock(SupervisorModelTurn.class);when(model.call(anyList(),anyList())).thenReturn(new AssistantMessage("{\"intent\":\"CHAT\",\"selection\":null,\"reply\":\"隔离问答\"}"));
        return new ApplicationContextRunner().withUserConfiguration(FeatureComponents.class)
                // 原 V1 的实际只读工作服务已经连接原 H2 mapper；本试验不装未使用的写入/外部编排依赖。
                .withInitializer(ctx->{ctx.getBeanFactory().registerSingleton("originalWorkspace",f.works);
                    ctx.getBeanFactory().registerSingleton("originalWorkflowQueries",f.queries);
                    ctx.getBeanFactory().registerSingleton("syntheticReadIdentity",f.identity);})
                .withBean(StudioRepository.class,()->f.db).withBean(StudioJson.class,()->f.json)
                .withBean(ObjectMapper.class,()->f.mapper)
                .withBean(StudioController.class,()->f.legacy)
                .withBean(SupervisorModelTurn.class,()->model);
    }
    private JsonNode response(Fixture f,org.springframework.test.web.servlet.MockMvc mvc,String uri)throws Exception{
        var res=mvc.perform(get(uri)).andReturn().getResponse();assertEquals(200,res.getStatus(),res.getContentAsString());
        return f.mapper.readTree(res.getContentAsByteArray()).path("data");
    }
    private void originalRead(Fixture f,org.springframework.test.web.servlet.MockMvc mvc,Old o)throws Exception{
        var work=response(f,mvc,OLD+"/works/"+o.work());
        assertEquals(o.session(),work.path("sessionId").asText());assertEquals(RUN,work.at("/activeRun/runId").asText());
        assertEquals("WAITING_USER_APPROVAL",work.at("/activeRun/rawStatus").asText());
        assertEquals("old-pending",work.at("/pendingDecisions/0/approvalId").asText());
        assertEquals(3,work.at("/pendingDecisions/0/subjectVersion").asInt());
        var messages=response(f,mvc,OLD+"/works/"+o.work()+"/messages");
        assertEquals("old-user",messages.at("/items/0/messageId").asText());assertEquals(RUN,messages.at("/items/0/taskId").asText());
        var artifact=response(f,mvc,OLD+"/artifact-series/"+o.series()+"?version=1");
        assertEquals(o.revision(),artifact.path("revisionId").asText());assertEquals(RUN,artifact.path("taskId").asText());
        assertEquals("旧原成果正文",artifact.at("/content/body").asText());
    }
    @Test void allEightAgentAddsOldReadOnlyOnOffOnAndReplay()throws Exception{
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory","..")).toRealPath();
        assertTrue(Files.isDirectory(root.resolve("sql/migrations")),"实际受管迁移目录不存在: "+root);
        var f=open(root,true);Old o=seed(f);var old=oldRows(f,o);
        migrate(root,f);assertEquals(old,oldRows(f,o));
        var saved=new java.util.concurrent.atomic.AtomicReference<Map<String,Object>>();
        context(f).withPropertyValues("agent.studio.v3.enabled=true").run(ctx->{
            assertNull(ctx.getStartupFailure());for(Class<?> c:COMPONENTS)assertEquals(1,ctx.getBeansOfType(c).size());
            var svc=ctx.getBean(StudioConversationService.class);var ingress=ctx.getBean(StudioConversationIngress.class);
            String legacy="legacy:"+o.work();assertEquals(legacy,svc.get(ACTOR,legacy).get("conversationId"));
            assertThrows(StudioException.class,()->svc.get(OTHER,legacy));
            var cid=svc.create(ACTOR,Map.of("requestId","new-conversation","title","合成新版会话")).get("conversationId").toString();
            var body=Map.<String,Object>of("requestId","v3-chat","content","普通问答","businessRefs",List.of());
            var receipt=ingress.submit(ACTOR,cid,body,()->{});assertEquals("CHAT",receipt.get("intent"));
            assertEquals(receipt,ingress.submit(ACTOR,cid,body,()->{}));
            saved.set(Map.of("cid",cid,"receipt",receipt));
            var mvc=MockMvcBuilders.standaloneSetup(f.legacy,ctx.getBean(StudioConversationController.class)).build();
            originalRead(f,mvc,o);
            assertEquals("old-user",response(f,mvc,NEW+"/"+legacy+"/messages").at("/items/0/messageId").asText());
        });
        assertEquals(old,oldRows(f,o));assertEquals(3L,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_conversation",Long.class));
        assertEquals(2L,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_work_link",Long.class));
        assertEquals(1L,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_receipt",Long.class));
        var newBefore=f.mapper.valueToTree(f.jdbc.queryForList("SELECT * FROM studio_v3_receipt"));f.jdbc.execute("SHUTDOWN");
        var reopened=open(root,false);
        // 默认和显式关闭：只验证原 V1 历史读回，无新 V3 受理。未执行任何 V3 在途续接或批准。
        for(String setting:List.of("default","disabled")){
            var r=context(reopened);if(setting.equals("disabled"))r=r.withPropertyValues("agent.studio.v3.enabled=false");
            r.run(ctx->{
                assertNull(ctx.getStartupFailure());for(Class<?> c:COMPONENTS)assertTrue(ctx.getBeansOfType(c).isEmpty());
                var mvc=MockMvcBuilders.standaloneSetup(ctx.getBean(StudioController.class)).build();
                assertEquals(404,mvc.perform(get(NEW)).andReturn().getResponse().getStatus());originalRead(reopened,mvc,o);
            });
        }
        assertEquals(old,oldRows(reopened,o));assertEquals(newBefore,reopened.mapper.valueToTree(reopened.jdbc.queryForList("SELECT * FROM studio_v3_receipt")));
        // 关闭期间新增合法原工作；再跑全部迁移，只应补建这个未归属旧工作，不覆盖任何原历史。
        var added=reopened.works.create(ACTOR,Map.of("requestId","while-off-original-work","goal","原入口新工作"));
        migrate(root,reopened);migrate(root,reopened);
        assertEquals(4L,reopened.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_conversation",Long.class));
        assertEquals(3L,reopened.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_work_link",Long.class));
        assertEquals(old,oldRows(reopened,o));assertEquals(newBefore,reopened.mapper.valueToTree(reopened.jdbc.queryForList("SELECT * FROM studio_v3_receipt")));
        context(reopened).withPropertyValues("agent.studio.v3.enabled=true").run(ctx->{
            assertNull(ctx.getStartupFailure());String cid=saved.get().get("cid").toString();
            var svc=ctx.getBean(StudioConversationService.class);var ingress=ctx.getBean(StudioConversationIngress.class);
            assertEquals(cid,svc.create(ACTOR,Map.of("requestId","new-conversation","title","合成新版会话")).get("conversationId"));
            assertEquals(saved.get().get("receipt"),ingress.receipt(ACTOR,cid,"v3-chat"));
            assertThrows(StudioException.class,()->ingress.receipt(OTHER,cid,"v3-chat"));
            assertEquals("legacy:"+added.get("workId"),svc.get(ACTOR,"legacy:"+added.get("workId")).get("conversationId"));
            originalRead(reopened,MockMvcBuilders.standaloneSetup(reopened.legacy).build(),o);
        });
        assertEquals(old,oldRows(reopened,o));reopened.jdbc.execute("SHUTDOWN");
        System.out.println("V3_P5_H2_AGENT_8_MIGRATIONS_3_PASSES_10_TABLES_ORIGINAL_WORK_RUN_APPROVAL_ARTIFACT_HTTP_DEFAULT_OFF_ON_RECEIPT_PRESERVED_OK");
    }
}
