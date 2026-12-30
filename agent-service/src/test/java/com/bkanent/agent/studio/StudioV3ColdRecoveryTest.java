package com.bkanent.agent.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ByteArrayResource;
import static org.assertj.core.api.Assertions.*;

/** 三个全新 JVM 经同一私有磁盘库验证迁移和旧版只读回退，不当作目标 MySQL 上线证据。 */
class StudioV3ColdRecoveryTest {
    @TempDir Path dir;
    @Test void previousDataAndNewReceiptSurviveIndependentColdStarts() throws Exception {
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory",".")).toAbsolutePath();
        if(!Files.isDirectory(root.resolve("sql/migrations")))root=Path.of("..").toRealPath();
        String cp=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        for(String phase:List.of("seed","migrate","reopen")){
            var log=dir.resolve(phase+".log");
            var p=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xmx128m","-XX:ActiveProcessorCount=2","-cp",cp,
                StudioV3ColdRecoveryTest.class.getName(),phase,root.toString(),dir.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try{assertThat(p.waitFor(50,TimeUnit.SECONDS)).as("原数据冷启动阶段 %s",phase).isTrue();
                assertThat(p.exitValue()).as("%s: %s",phase,Files.readString(log)).isZero();}
            finally{if(p.isAlive())p.destroyForcibly();}
        }
    }
    public static void main(String[] args)throws Exception{
        var phase=args[0];var root=Path.of(args[1]);var dir=Path.of(args[2]);
        String url="jdbc:h2:file:"+dir.resolve("studio").toAbsolutePath()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE";
        var ds=new DriverManagerDataSource(url,"sa","");var jdbc=new JdbcTemplate(ds);
        var mapper=new ObjectMapper().findAndRegisterModules();var json=new StudioJson(mapper);var db=new StudioRepository(jdbc,new DataSourceTransactionManager(ds));
        var original=new StudioWorkspaceService(db,json,null,null,null,null);var service=new StudioConversationService(db,json);
        final String person="owner-a",other="owner-b",command="original-command";var oldFile=dir.resolve("original.json");
        try{
            if("seed".equals(phase)){
                schema(root,ds,"20261015_studio_workspace.sql");schema(root,ds,"20260918_agent_workflow_approval_claim.sql");
                var first=original.create(person,Map.of("requestId","old-created","goal","旧工作"));var second=original.create(other,Map.of("requestId","old-private","goal","其他人旧工作"));
                String w=first.get("workId").toString(),session=jdbc.queryForObject("SELECT session_id FROM studio_work WHERE work_id=?",String.class,w);
                jdbc.update("INSERT INTO studio_run(work_id,request_id,owner_id,run_id,async_workflow_id,context_revision,input_json,created_at_ms) VALUES (?,?,?,'old-run','old-async',1,'{}',110)",w,command,person);
                jdbc.update("INSERT INTO studio_message VALUES ('old-msg',?,?,'old-run','user','旧用户原文',111)",w,command);
                jdbc.update("INSERT INTO agent_workflow_approval_claim(approval_id,task_id,session_id,approval_version,decision_status,result_json) VALUES ('old-approval','old-run',?,3,'APPROVED','{\"fixed\":true}')",session);
                jdbc.update("INSERT INTO studio_artifact_series VALUES ('old-series',?,?,'old-source','marketing.draft','1','原成果',1,115,115)",w,person);
                jdbc.update("INSERT INTO studio_artifact_revision VALUES ('old-revision','old-series',1,'old-run',1,'AGENT','{\"fixed\":true}','{}','{}',NULL,NULL,115)");
                Files.writeString(oldFile,mapper.writeValueAsString(Map.of("w",w,"p",second.get("workId"),"s",session,"witness",oldRows(jdbc,w))));return;
            }
            var old=mapper.readTree(Files.readString(oldFile));String w=old.path("w").asText(),cid="legacy:"+w;
            assertThat(mapper.valueToTree(oldRows(jdbc,w)).toString()).isEqualTo(old.path("witness").toString());
            schema(root,ds,"20261230_studio_v3_conversations.sql");schema(root,ds,"20261230_studio_v3_ingress.sql");
            var resultFile=dir.resolve("fact.json");Map<String,Object> body=Map.of("requestId","new","title","新版会话");
            var ids=service.create(person,body);String newId=ids.get("conversationId").toString();
            assertThat(service.get(person,cid).get("conversationId")).isEqualTo(cid);
            var messages=mapper.valueToTree(service.messages(person,cid,null,20));assertThat(messages.at("/items/0/messageId").asText()).isEqualTo("old-msg");
            assertThat(messages.at("/items/0/runId").asText()).isEqualTo("old-run");
            assertThatThrownBy(()->service.get(other,cid)).isInstanceOf(StudioException.class);
            assertThatThrownBy(()->service.get(person,"legacy:"+old.path("p").asText())).isInstanceOf(StudioException.class);
            // 旧工作台仍从原消息表读取，不依赖新增会话身份或历史重写。
            var oldMessages=mapper.valueToTree(original.messages(person,w,null,20));assertThat(oldMessages.at("/items/0/messageId").asText()).isEqualTo("old-msg");
            if("migrate".equals(phase)){
                var receipt=Map.of("requestId","business-request","workId",w,"runId","old-run");
                jdbc.update("INSERT INTO studio_v3_receipt VALUES(?,?,?,?,?,?,?)",person,cid,"business-request","a".repeat(64),"old-lease",0,json.write(receipt));
                Files.writeString(resultFile,mapper.writeValueAsString(Map.of("id",newId,"receipt",receipt)));
            }else{
                var check=mapper.readTree(Files.readString(resultFile));assertThat(newId).isEqualTo(check.path("id").asText());
                var reader=new StudioConversationIngress(db,json,service,original,null,List.of());
                assertThat((com.fasterxml.jackson.databind.JsonNode)mapper.valueToTree(reader.receipt(person,cid,"business-request"))).isEqualTo(check.path("receipt"));
                assertThatThrownBy(()->reader.receipt(other,cid,"business-request")).isInstanceOf(StudioException.class);
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_work_link",Integer.class)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_conversation",Integer.class)).isEqualTo(3);
            assertThat(mapper.valueToTree(oldRows(jdbc,w)).toString()).isEqualTo(old.path("witness").toString());
        }finally{jdbc.execute("SHUTDOWN");}
    }
    static void schema(Path root,DriverManagerDataSource ds,String name)throws Exception{
        var source=root.resolve("sql/migrations").resolve(name).toRealPath();
        String sql=Files.readString(source,java.nio.charset.StandardCharsets.UTF_8).replace("USE bk_agent;","").replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci","");
        // 保持仓内 SQL 的现有 H2 兼容处理，只把资源路径和 UTF-8 编码显式化，报告可定位原文件。
        var populator=new ResourceDatabasePopulator(new ByteArrayResource(sql.getBytes(java.nio.charset.StandardCharsets.UTF_8),source.toString()));
        populator.setSqlScriptEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
        populator.execute(ds);
    }
    static List<?> oldRows(JdbcTemplate jdbc,String w){
        return List.of(
          jdbc.queryForMap("SELECT work_id,owner_id,session_id,title,goal,revision,created_at_ms,updated_at_ms FROM studio_work WHERE work_id=?",w),
          jdbc.queryForMap("SELECT run_id,request_id,async_workflow_id,input_json FROM studio_run WHERE work_id=?",w),
          jdbc.queryForMap("SELECT message_id,task_id,role,content FROM studio_message WHERE work_id=?",w),
          jdbc.queryForMap("SELECT approval_id,task_id,session_id,approval_version,decision_status,result_json FROM agent_workflow_approval_claim WHERE approval_id='old-approval'"),
          jdbc.queryForMap("SELECT series_id,source_artifact_id,current_version FROM studio_artifact_series WHERE work_id=?",w),
          jdbc.queryForMap("SELECT revision_id,series_id,version_no,task_id,content_json FROM studio_artifact_revision WHERE series_id='old-series'"));
    }
}
