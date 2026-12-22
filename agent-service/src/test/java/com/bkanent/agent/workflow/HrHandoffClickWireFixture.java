package com.bkanent.agent.workflow;

import com.bkanent.common.authz.HrHandoffAgentPrepareRpc;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.UUID;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

public final class HrHandoffClickWireFixture {
    public static void main(String[] args) throws Exception {
        if (args.length!=4 || !"::1".equals(System.getenv("DUBBO_IP_TO_BIND")) || !"::1".equals(System.getenv("DUBBO_IP_TO_REGISTRY"))
                || java.net.NetworkInterface.networkInterfaces().anyMatch(i->!"lo".equals(i.getName()))) throw new IllegalStateException("只允许回环合成账验证");
        var addr=InetAddress.getByName("::1"); int port;
        try(var reserve=new ServerSocket(0,1,addr)) { port=reserve.getLocalPort(); }
        var json=new ObjectMapper(); var db=new EmbeddedDatabaseBuilder().setName("hr-original-click-"+UUID.randomUUID()+";MODE=MySQL").setType(EmbeddedDatabaseType.H2).build();
        var jdbc=new JdbcTemplate(db); var svc=new ServiceConfig<HrHandoffAgentPrepareRpc>();
        try {
            jdbc.execute("""
                CREATE TABLE agent_supervised_publication_workflow(run_id VARCHAR(128) PRIMARY KEY,actor_id VARCHAR(64),department_id BIGINT,
                    session_id VARCHAR(128),state_json CLOB,active_request_id VARCHAR(128),lease_until_ms BIGINT);
                CREATE TABLE agent_supervised_publication_command(run_id VARCHAR(128),request_id VARCHAR(128),input_hash CHAR(64),outbound_json CLOB,
                    response_json CLOB,prepare_company_id BIGINT,prepare_department_id BIGINT,prepare_actor_id VARCHAR(64),prepare_operation VARCHAR(96),
                    prepare_outbound_hash CHAR(64),PRIMARY KEY(run_id,request_id));
                CREATE TABLE agent_supervised_publication_click_origin(run_id VARCHAR(128),request_id VARCHAR(128),company_id BIGINT,department_id BIGINT,
                    actor_id VARCHAR(64),operation VARCHAR(96),outbound_hash CHAR(64),task_id VARCHAR(128),message_id VARCHAR(128),wait_message_id VARCHAR(128),
                    content_id VARCHAR(128),content_revision BIGINT,content_hash CHAR(64),plan_id VARCHAR(128),plan_version BIGINT,snapshot_hash CHAR(64),
                    PRIMARY KEY(run_id,request_id));
                """);
            var hashing=new com.bkanent.agent.orchestration.OrchestrationStore(jdbc,json);
            for (var data:json.readTree(Path.of(args[1]).toFile())) {
                var request=data.path("prepare"); var first=data.path("first"); var plan=first.at("/payload/view");
                var click=data.path("click"); var outcome=data.path("outcome"); long dept=data.path("dept").longValue();
                String run=request.path("workflowId").textValue(); var ref=plan.path("ref"); var content=plan.at("/approvedDraft/draft/ref");
                boolean waiting="WAITING_HUMAN".equals(outcome.path("status").textValue());
                long original=java.time.Instant.parse(first.at("/payload/expiresAt").textValue()).toEpochMilli();
                Long login=waiting?Math.min(original,Math.min(
                        java.time.Instant.parse(outcome.at("/payload/expiresAt").textValue()).toEpochMilli(),
                        java.time.Instant.parse(outcome.at("/payload/view/expiresAt").textValue()).toEpochMilli())):null;
                var state=new SupervisedPublicationStore.State(request.path("messageId").textValue(),"synthetic-local",null,plan,outcome,
                        waiting?"read-only-fixture":null,login,original,null);
                jdbc.update("INSERT INTO agent_supervised_publication_workflow VALUES (?,?,?,'local',?,NULL,0)",run,"42",dept,json.writeValueAsString(state));
                jdbc.update("INSERT INTO agent_supervised_publication_command VALUES (?, 'prep', ?, ?, ?,11,?,'42','marketing.campaign.prepare',?)",run,
                        "a".repeat(64),request.toString(),first.toString(),dept,hashing.hash(request.toString()));
                jdbc.update("INSERT INTO agent_supervised_publication_command VALUES (?, 'click', ?, ?, ?,NULL,NULL,NULL,NULL,NULL)",run,
                        "b".repeat(64),click.toString(),outcome.toString());
                jdbc.update("INSERT INTO agent_supervised_publication_click_origin VALUES (?, 'click',11,?,'42','marketing.campaign.publish',?,?,?,?,?,?,?,?,?,?)",
                        run,dept,hashing.hash(click.toString()),request.path("messageId").textValue(),click.path("messageId").textValue(),
                        click.path("inReplyTo").textValue(),content.path("contentId").textValue(),content.path("revision").longValue(),
                        content.path("contentHash").textValue(),ref.path("planId").textValue(),ref.path("planVersion").longValue(),ref.path("snapshotHash").textValue());
            }
            var stable=jdbc.queryForList("SELECT * FROM agent_supervised_publication_workflow ORDER BY run_id");
            var commands=jdbc.queryForList("SELECT * FROM agent_supervised_publication_command ORDER BY run_id,request_id");
            var origins=jdbc.queryForList("SELECT * FROM agent_supervised_publication_click_origin ORDER BY run_id,request_id");
            var agent=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var reader=new HrHandoffAgentPrepareReader(jdbc,json,11,Clock.systemUTC(),"hr-click-marketing",
                    ServiceIdentityCrypto.decodePublicKey(args[0]),"hr-click-agent",agent.getPrivate(),true);
            var off=new HrHandoffAgentPrepareReader(jdbc,json,11,Clock.systemUTC(),"hr-click-marketing",
                    ServiceIdentityCrypto.decodePublicKey(args[0]),"hr-click-agent",agent.getPrivate());
            var app=new ApplicationConfig("isolated-hr-agent-click-fixture"); app.setQosEnable(false); app.setEnableFileCache(false);
            svc.setApplication(app); svc.setProtocol(new ProtocolConfig("dubbo",port)); svc.setRegistry(new RegistryConfig("N/A"));
            svc.setRegister(false); svc.setScope("remote"); svc.setInterface(HrHandoffAgentPrepareRpc.class);
            svc.setGroup(HrHandoffAgentPrepareRpc.GROUP); svc.setVersion(HrHandoffAgentPrepareRpc.VERSION);
            svc.setSerialization("fastjson2ctor"); svc.setPreferSerialization("fastjson2ctor"); svc.setRef(reader);
            try { off.inspectOriginalClick(null); throw new IllegalStateException("默认开关未关闭"); }
            catch (com.bkanent.common.authz.AuthzException stop) { if(stop.code()!=com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE) throw stop; }
            svc.export();
            var endpoint=svc.getExportedUrls().stream().filter(u->"dubbo".equals(u.getProtocol())).findFirst().orElseThrow();
            if (!addr.equals(InetAddress.getByName(endpoint.getHost())) || !addr.equals(InetAddress.getByName(endpoint.getParameter("bind.ip")))
                    || endpoint.getPort()!=port) throw new IllegalStateException("服务发布不在环回");
            System.out.println("HR_CLICK_READ_READY:"+port+":"+ServiceIdentityCrypto.encodePublicKey(agent.getPublic())); System.out.flush();
            if (System.in.read()!=3) throw new IllegalStateException("缺案内跟进只读探针");
            var exact=new com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.fromString(args[2]),11,42,43,args[3]);
            var target=new com.bkanent.common.authz.HrHandoffCompletionEvidence.Target(exact,881,1,"a".repeat(64));
            var lane=new AgentHrPublicationFollowUp(jdbc,json,11,
                    new com.bkanent.common.authz.HrHandoffCompletionEvidence.Pin("hr-click-marketing",ServiceIdentityCrypto.decodePublicKey(args[0])),
                    new com.bkanent.common.authz.HrHandoffCompletionEvidence.Pin("fixture-technical-only",agent.getPublic()),Clock.systemUTC());
            var wait=lane.observe(target,new AgentHrPublicationFollowUp.Locator(17,"run-wait","click"));
            var unknown=lane.observe(target,new AgentHrPublicationFollowUp.Locator(83,"run-unknown","click"));
            System.out.println("HR_CLICK_STATION_KEYS:"+wait.pointer()+":"+wait.version()+":"+unknown.pointer()+":"+unknown.version());
            System.out.flush();
            if (System.in.read()!=2) throw new IllegalStateException("缺隔离输入");
            if (jdbc.update("UPDATE agent_supervised_publication_workflow SET active_request_id='fixture-held',lease_until_ms=1 WHERE run_id='run-wait'")!=1)
                throw new IllegalStateException("待登入合成项缺失");
            System.out.println("HR_CLICK_LEASE_READY"); System.out.flush();
            if(System.in.read()!=1) throw new IllegalStateException("缺收尾回执");
            jdbc.update("UPDATE agent_supervised_publication_workflow SET active_request_id=NULL,lease_until_ms=0 WHERE run_id='run-wait'");
            if (!stable.equals(jdbc.queryForList("SELECT * FROM agent_supervised_publication_workflow ORDER BY run_id"))
                    || !commands.equals(jdbc.queryForList("SELECT * FROM agent_supervised_publication_command ORDER BY run_id,request_id"))
                    || !origins.equals(jdbc.queryForList("SELECT * FROM agent_supervised_publication_click_origin ORDER BY run_id,request_id")))
                throw new IllegalStateException("观察不应改写任何原命令或来源");
            System.out.println("HR_CLICK_AGENT_DUBBO_ORIGINAL_ROWS_READ_ONLY_OK");
        } finally { svc.unexport(); db.shutdown(); }
        System.exit(0);
    }
}
