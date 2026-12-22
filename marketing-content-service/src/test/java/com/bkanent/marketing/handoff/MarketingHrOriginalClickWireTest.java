package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.marketing.campaign.CampaignHash;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;

class MarketingHrOriginalClickWireTest {
    private static final String ATTEMPT="23500000-0000-4000-8000-000000000001", RECEIPT="23500000-0000-4000-8000-000000000002";
    private static final String ACTION="marketing.publish.prepare";
    private final ObjectMapper json=new ObjectMapper();

    @Test @org.junit.jupiter.api.Timeout(65)
    @EnabledIfEnvironmentVariable(named="BK_HR_ORIGINAL_CLICK_WIRE",matches="1")
    void signedSameHrCaseReconcilesTwoDistinctHistoricalDepartmentsWithoutBusinessActions(@TempDir(cleanup=org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path dir) throws Exception {
        assertTrue(java.net.NetworkInterface.networkInterfaces().noneMatch(i->!"lo".equals(i.getName())));
        var generator=KeyPairGenerator.getInstance("Ed25519"); var mkt=generator.generateKeyPair(); var hr=generator.generateKeyPair();
        var database=new EmbeddedDatabaseBuilder().setName("hr-original-click-"+UUID.randomUUID()+";MODE=MySQL").setType(EmbeddedDatabaseType.H2).build();
        var jdbc=new JdbcTemplate(database); Process child=null;
        ReferenceConfig<HrHandoffAgentPrepareRpc> rpc=null;
        try {
            schema(jdbc);
            long now=Instant.now().toEpochMilli();
            var hist=json.createArrayNode();
            hist.add(history(jdbc,"wait",17,now+180000,true)); hist.add(history(jdbc,"unknown",83,now-180000,false));
            var ledger=dir.resolve("synthetic-only-click.json"); Files.writeString(ledger,hist.toString());
            var env=new MockEnvironment().withProperty("server.address","127.0.0.1").withProperty("handoff.hr-rehearsal.company-id","11")
                    .withProperty(HrHandoffIngress.KEY_ID,"fixture-only-hr").withProperty(HrHandoffIngress.PUBLIC_KEY,ServiceIdentityCrypto.encodePublicKey(hr.getPublic()));
            var controller=new HrHandoffRegistrationController(jdbc,env);
            var command=new HrHandoffIngress.Request(UUID.randomUUID(),HrHandoffIngress.Kind.TRANSFER,42,43,"仅合成交接");
            var issued=Instant.now().getEpochSecond();
            var nonce=new byte[32]; new java.security.SecureRandom().nextBytes(nonce);
            var signed=HrHandoffIngress.sign(command,"fixture-only-hr",java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),issued,issued+30,hr.getPrivate());
            var request=new MockHttpServletRequest("POST",HrHandoffIngress.PATH); request.setRemoteAddr("127.0.0.1");
            request.setContentType("text/plain"); request.setContent(signed.wire());
            assertEquals(202,controller.register(request).getStatusCode().value());
            UUID ref=UUID.fromString(jdbc.queryForObject("SELECT case_ref FROM marketing_hr_handoff_request",String.class));
            var cp=Path.of("../agent-service/target/test-classes").toRealPath()+java.io.File.pathSeparator
                    +Path.of("../agent-service/target/classes").toRealPath()+java.io.File.pathSeparator
                    +System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
            var spawn=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xmx160m","-XX:ActiveProcessorCount=2","-cp",cp,
                    "com.bkanent.agent.workflow.HrHandoffClickWireFixture",ServiceIdentityCrypto.encodePublicKey(mkt.getPublic()),ledger.toString(),
                    ref.toString(),command.digest());
            spawn.environment().clear(); spawn.environment().put("DUBBO_IP_TO_BIND","::1"); spawn.environment().put("DUBBO_IP_TO_REGISTRY","::1");
            spawn.redirectError(dir.resolve("agent.err").toFile());
            child=spawn.start(); var pipe=child.inputReader(java.nio.charset.StandardCharsets.UTF_8);
            String[] ready=ready(child,pipe,"HR_CLICK_READ_READY:",dir).split(":",3);
            int port=Integer.parseInt(ready[1]); assertTrue(port>1024 && port<=65535);
            var agentKey=ServiceIdentityCrypto.decodePublicKey(ready[2]);
            var app=new ApplicationConfig("isolated-hr-marketing-click-fixture"); app.setQosEnable(false); app.setEnableFileCache(false);
            rpc=new ReferenceConfig<>(); rpc.setApplication(app); rpc.setInjvm(false); rpc.setRegistry(new RegistryConfig("N/A"));
            rpc.setInterface(HrHandoffAgentPrepareRpc.class); rpc.setGroup(HrHandoffAgentPrepareRpc.GROUP); rpc.setVersion(HrHandoffAgentPrepareRpc.VERSION);
            rpc.setUrl("dubbo://[::1]:"+port+"/"+HrHandoffAgentPrepareRpc.class.getName()); rpc.setRetries(0); rpc.setTimeout(3500);
            rpc.setParameters(Map.of("serialization","fastjson2ctor")); var remote=rpc.get();
            var lookup=new MarketingHrAgentFirstPrepareLookup(jdbc,json,11,remote,"hr-click-marketing",mkt.getPrivate(),"hr-click-agent",agentKey,Clock.systemUTC(),true);
            var off=new MarketingHrAgentFirstPrepareLookup(jdbc,json,11,remote,"hr-click-marketing",mkt.getPrivate(),"hr-click-agent",agentKey,Clock.systemUTC());
            assertFalse(off.observeOriginalClicks(ref).matched());
            var before=physical(jdbc);
            var exact=lookup.observeOriginalClicks(ref);
            assertTrue(exact.matched()); assertEquals(1,exact.waitingLogin().size()); assertEquals(1,exact.outcomeUnknown().size());
            assertEquals(exact,lookup.observeOriginalClicks(ref));
            child.getOutputStream().write(3);child.getOutputStream().flush();
            var sameKeys=ready(child,pipe,"HR_CLICK_STATION_KEYS:",dir).split(":");
            assertEquals(5,sameKeys.length);
            assertEquals(new HrHandoffCustomerOriginRpc.ItemVersion(sameKeys[1],sameKeys[2]),exact.waitingLogin().get(0));
            assertEquals(new HrHandoffCustomerOriginRpc.ItemVersion(sameKeys[3],sameKeys[4]),exact.outcomeUnknown().get(0));
            assertNotEquals(exact.waitingLogin().get(0).commitment(),exact.outcomeUnknown().get(0).commitment());
            var savedWait=jdbc.queryForObject("SELECT wait_json FROM marketing_publication_workflow WHERE task_id='task-wait'",String.class);
            var missingView=(ObjectNode)json.readTree(savedWait);
            ((ObjectNode)missingView.at("/payload/view")).remove("expiresAt");
            jdbc.update("UPDATE marketing_publication_workflow SET wait_json=? WHERE task_id='task-wait'",missingView.toString());
            jdbc.update("UPDATE marketing_publication_workflow_receipt SET result_json=? WHERE task_id='task-wait' AND message_id='click-wait'",missingView.toString());
            assertFalse(lookup.observeOriginalClicks(ref).matched());
            jdbc.update("UPDATE marketing_publication_workflow SET wait_json=? WHERE task_id='task-wait'",savedWait);
            jdbc.update("UPDATE marketing_publication_workflow_receipt SET result_json=? WHERE task_id='task-wait' AND message_id='click-wait'",savedWait);
            assertFalse(exact.toString().contains("content-") || exact.toString().contains(ATTEMPT));
            assertThrows(AuthzException.class,()->lookup.observeOriginalClicks(UUID.randomUUID()));
            var source=new HrHandoffAgentPrepareRpc.Subject(MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,11,ref));
            var old=HrHandoffAgentPrepareRpc.Request.issue(source,UUID.randomUUID(),Instant.now(),"hr-click-marketing",mkt.getPrivate());
            var borrowed=new HrHandoffAgentPrepareRpc.ClickRequest(source,old.nonce(),old.issued(),old.expires(),old.keyId(),old.signature());
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->remote.inspectOriginalClick(borrowed)).code());
            jdbc.update("UPDATE marketing_publication_click_origin SET department_id=18 WHERE task_id='task-wait'");
            assertFalse(lookup.observeOriginalClicks(ref).matched());
            jdbc.update("UPDATE marketing_publication_click_origin SET department_id=17 WHERE task_id='task-wait'");
            jdbc.update("UPDATE marketing_publication_workflow SET actor_user_id=99 WHERE task_id='task-wait'");
            assertFalse(lookup.observeOriginalClicks(ref).matched());
            jdbc.update("UPDATE marketing_publication_workflow SET actor_user_id=42 WHERE task_id='task-wait'");
            jdbc.update("UPDATE marketing_publication_workflow SET run_id='shifted-run' WHERE task_id='task-wait'");
            assertFalse(lookup.observeOriginalClicks(ref).matched());
            jdbc.update("UPDATE marketing_publication_workflow SET run_id='run-wait' WHERE task_id='task-wait'");
            jdbc.update("UPDATE marketing_publication_delivery_attempt SET attempt_version=4 WHERE attempt_id=?",ATTEMPT);
            assertFalse(lookup.observeOriginalClicks(ref).matched());
            jdbc.update("UPDATE marketing_publication_delivery_attempt SET attempt_version=3 WHERE attempt_id=?",ATTEMPT);
            child.getOutputStream().write(2); child.getOutputStream().flush(); ready(child,pipe,"HR_CLICK_LEASE_READY",dir);
            assertFalse(lookup.observeOriginalClicks(ref).matched());
            assertEquals(before,physical(jdbc));
            child.getOutputStream().write(1); child.getOutputStream().flush(); ready(child,pipe,"HR_CLICK_AGENT_DUBBO_ORIGINAL_ROWS_READ_ONLY_OK",dir);
            assertTrue(child.waitFor(15,java.util.concurrent.TimeUnit.SECONDS)); assertEquals(0,child.exitValue());
            System.out.println("HR_AGENT_MARKETING_ORIGINAL_CLICK_REAL_DUBBO_WAIT_OUTCOME_UNKNOWN_NO_ACTION_OK");
        } finally {
            if (rpc!=null) rpc.destroy();
            if (child!=null && child.isAlive()) { child.destroyForcibly(); child.waitFor(5,java.util.concurrent.TimeUnit.SECONDS); }
            database.shutdown();
        }
    }

    private JsonNode history(JdbcTemplate j,String x,long dept,long deadline,boolean waiting) {
        String task="task-"+x,run="run-"+x,first="first-"+x,click="click-"+x,result="result-"+x,content="content-"+x;
        var frozen=json.createObjectNode().put("bindingVersion",1); var view=frozen.putObject("view"); var ref=view.putObject("ref").put("planId","plan-"+x).put("planVersion",1);
        var approved=view.putObject("approvedDraft").put("approvalId","approve-"+x);
        var draft=approved.putObject("draft").putObject("ref").put("contentId",content).put("revision",1).put("contentHash","d".repeat(64));
        view.putObject("target").put("accountId","500").put("departmentId",Long.toString(dept)).put("platform","XIAOHONGSHU");
        frozen.putArray("rightIds");
        var snapshot=json.createObjectNode().put("bindingVersion",1).put("expiresMs",deadline);
        snapshot.set("plan",view.deepCopy()); snapshot.set("rights",frozen.path("rightIds"));
        ref.put("snapshotHash",hash(snapshot));
        var req=envelope("REQUEST",task,run); req.putObject("payload").set("approvedDraft",draft);
        var firstReceipt=envelope("RESULT",first,run).put("inReplyTo",task).put("status","WAITING_HUMAN");
        var initial=firstReceipt.putObject("payload").put("humanAction","marketing.confirm-publish").put("expiresAt",Instant.ofEpochMilli(deadline).toString());
        initial.set("view",view);
        var clicked=envelope("RESUME_HUMAN",click,run).put("inReplyTo",first); clicked.putObject("payload").put("decision","PUBLISH").put("agentTaskId",task);
        var finalReceipt=envelope("RESULT",result,run).put("inReplyTo",click).put("status",waiting?"WAITING_HUMAN":"SUCCEEDED");
        var out=finalReceipt.putObject("payload");
        if (waiting) {
            var win=out.put("humanAction","marketing.restore-channel-login").put("expiresAt",Instant.ofEpochMilli(deadline-10000).toString())
                    .putObject("view").put("expiresAt",Instant.ofEpochMilli(deadline-20000).toString());
            win.set("plan",ref); win.set("target",view.path("target"));
        }
        else { out.put("status","OUTCOME_UNKNOWN").put("attemptId",ATTEMPT).put("receiptId",RECEIPT); out.set("plan",ref); }
        j.update("INSERT INTO marketing_publication_workflow VALUES (?,42,?,?,?,?,?,?)",task,dept,run,waiting?"WAITING_LOGIN":"DONE",frozen.toString(),waiting?finalReceipt.toString():null,deadline);
        j.update("INSERT INTO marketing_publication_workflow_receipt VALUES (?,?,?,?),(?,?,?,?)",task,task,hash(req),firstReceipt.toString(),task,click,hash(clicked),finalReceipt.toString());
        j.update("INSERT INTO marketing_publication_prepare_origin VALUES (?,?,11,?,42,?,?,1,?,?,?,1,?)",task,task,dept,hash(req),content,draft.path("contentHash").textValue(),first,ref.path("planId").textValue(),ref.path("snapshotHash").textValue());
        j.update("INSERT INTO marketing_publication_click_origin VALUES (?,?,11,?,42,'marketing.campaign.publish',?,?,?,1,?,?,1,?,?,?,?)",
                task,click,dept,hash(clicked),first,content,draft.path("contentHash").textValue(),ref.path("planId").textValue(),ref.path("snapshotHash").textValue(),
                waiting?"WAIT_LOGIN":"ATTEMPT_CLAIM",waiting?null:ATTEMPT,waiting?null:RECEIPT);
        j.update("INSERT INTO marketing_workflow_draft VALUES (?,1)",content);
        j.update("INSERT INTO marketing_workflow_draft_revision VALUES (?,1,?)",content,draft.path("contentHash").textValue());
        j.update("INSERT INTO marketing_workflow_draft_approval VALUES (?,1,?)",content,"approve-"+x);
        if (!waiting) j.update("INSERT INTO marketing_publication_delivery_attempt VALUES (?,?,?,?,'OUTCOME_UNKNOWN',3,?,1,?,?,1,?,42,?,NULL,'XIAOHONGSHU')",
                ATTEMPT,task,click,RECEIPT,content,draft.path("contentHash").textValue(),ref.path("planId").textValue(),ref.path("snapshotHash").textValue(),dept);
        var row=json.createObjectNode().put("dept",dept); row.set("prepare",req); row.set("first",firstReceipt);row.set("click",clicked);row.set("outcome",finalReceipt);
        return row;
    }

    private ObjectNode envelope(String kind,String id,String run) { return json.createObjectNode().put("kind",kind).put("messageId",id).put("workflowId",run).put("action",ACTION); }
    private String hash(JsonNode node) { return CampaignHash.sha256(CampaignHash.canonicalJson(json.convertValue(node,Object.class),json)); }
    private static Object physical(JdbcTemplate j) { return java.util.List.of(
            j.queryForList("SELECT * FROM marketing_hr_handoff_request ORDER BY case_ref"),j.queryForList("SELECT * FROM marketing_publication_workflow ORDER BY task_id"),
            j.queryForList("SELECT * FROM marketing_publication_workflow_receipt ORDER BY task_id,message_id"),j.queryForList("SELECT * FROM marketing_publication_delivery_attempt ORDER BY attempt_id"),
            j.queryForList("SELECT * FROM marketing_publication_delivery_correction"),j.queryForList("SELECT * FROM marketing_publication_delivery_verification"),
            j.queryForList("SELECT * FROM marketing_publication_click_origin ORDER BY task_id")); }
    private static String ready(Process child,java.io.BufferedReader out,String prefix,Path dir) throws Exception {
        long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(22);
        while(System.nanoTime()<until) {
            if(!out.ready()) { if(!child.isAlive()) break; Thread.sleep(20); continue; }
            String line=out.readLine(); if(line==null) break; if(line.startsWith(prefix)) return line;
        }
        throw new IllegalStateException("真实 Agent RPC 未到 "+prefix+"；仅合成错误路径 "+dir.resolve("agent.err"));
    }
    private static void schema(JdbcTemplate j) throws Exception {
        j.execute(Files.readString(Path.of("../scripts/verification/fixtures/marketing-hr-handoff-ingress.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "")
                .replace(",\n    KEY idx_mhhn_expiration(expires_epoch)",""));
        j.execute("""
            CREATE TABLE marketing_publication_workflow(task_id VARCHAR(80) PRIMARY KEY,actor_user_id BIGINT,department_id BIGINT,run_id VARCHAR(80),stage VARCHAR(24),frozen_state_json CLOB,wait_json CLOB,expires_ms BIGINT);
            CREATE TABLE marketing_publication_workflow_receipt(task_id VARCHAR(80),message_id VARCHAR(80),command_hash CHAR(64),result_json CLOB,PRIMARY KEY(task_id,message_id));
            CREATE TABLE marketing_publication_prepare_origin(task_id VARCHAR(80),message_id VARCHAR(80),company_id BIGINT,department_id BIGINT,actor_user_id BIGINT,
                command_hash CHAR(64),content_id VARCHAR(80),content_revision BIGINT,content_hash CHAR(64),result_message_id VARCHAR(80),plan_id VARCHAR(80),plan_version BIGINT,snapshot_hash CHAR(64));
            CREATE TABLE marketing_publication_click_origin(task_id VARCHAR(80),message_id VARCHAR(80),company_id BIGINT,department_id BIGINT,actor_user_id BIGINT,
                operation VARCHAR(80),command_hash CHAR(64),wait_message_id VARCHAR(80),content_id VARCHAR(80),content_revision BIGINT,content_hash CHAR(64),
                plan_id VARCHAR(80),plan_version BIGINT,snapshot_hash CHAR(64),admission_kind VARCHAR(24),attempt_id CHAR(36),attempt_receipt_id CHAR(36));
            CREATE TABLE marketing_publication_delivery_attempt(attempt_id CHAR(36) PRIMARY KEY,task_id VARCHAR(80),message_id VARCHAR(80),receipt_id CHAR(36),
                status VARCHAR(24),attempt_version BIGINT,content_id VARCHAR(80),content_revision BIGINT,content_hash CHAR(64),plan_id VARCHAR(80),plan_version BIGINT,
                snapshot_hash CHAR(64),actor_user_id BIGINT,department_id BIGINT,external_id VARCHAR(80),platform VARCHAR(24));
            CREATE TABLE marketing_publication_delivery_correction(attempt_id CHAR(36));
            CREATE TABLE marketing_publication_delivery_verification(attempt_id CHAR(36));
            CREATE TABLE marketing_workflow_draft(content_id VARCHAR(80),current_revision BIGINT);
            CREATE TABLE marketing_workflow_draft_revision(content_id VARCHAR(80),revision_no BIGINT,content_hash CHAR(64));
            CREATE TABLE marketing_workflow_draft_approval(content_id VARCHAR(80),revision_no BIGINT,approval_id VARCHAR(80));
            """);
    }
}
