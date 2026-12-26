package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.common.authz.HrHandoffCompletionEvidence;
import com.bkanent.common.authz.HrHandoffLocalSourceIndex;
import com.bkanent.common.authz.HrHandoffLocalSourcePublication;
import com.bkanent.common.authz.HrHandoffBatchPlan;
import com.bkanent.common.authz.HrHandoffBatchPrepareRpc;
import com.bkanent.common.authz.HrHandoffDomainPreparePageRpc;
import com.bkanent.common.authz.HrHandoffFinalPreparePageRpc;
import com.bkanent.common.authz.HrHandoffFinalPageJournal;
import com.bkanent.common.authz.HrHandoffDomainFinalPageRpc;
import com.bkanent.common.authz.HrHandoffCommandStateRpc;
import com.bkanent.common.authz.HrHandoffCommittedPageRpc;
import com.bkanent.common.authz.HrHandoffEffectiveVisibilityRpc;
import com.bkanent.common.authz.HrHandoffAuthorityRpc;
import com.bkanent.common.authz.HrHandoffLocalPartialPreparation;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSession;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.ExecutionBinding;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.bkanent.agent.client.SupervisedWorkflowTransport.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SupervisedPublicationCoordinatorTest {
    private static final String RUN = "publication-run";
    private static final String SESSION = "publisher-session";
    private static final String ACTOR = "42";
    private static final long DEPARTMENT = 17;
    private static final Instant START = Instant.parse("2026-12-04T09:00:00Z");
    private static final String HASH = "a".repeat(64);
    private final ObjectMapper json = new ObjectMapper();
    private final SupervisedWorkflowTransport transport = mock(SupervisedWorkflowTransport.class);
    private EmbeddedDatabase database;
    private SupervisedPublicationStore store;
    private OrchestrationStore hashes;
    private SupervisedPublicationCoordinator lane;

    @BeforeEach
    void setup() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        var jdbc = new JdbcTemplate(database);
        jdbc.execute("""
                CREATE TABLE agent_supervised_publication_workflow (
                  run_id VARCHAR(128) PRIMARY KEY, actor_id VARCHAR(64) NOT NULL, department_id BIGINT NOT NULL,
                  session_id VARCHAR(128) NOT NULL, state_json CLOB NOT NULL, active_request_id VARCHAR(128),
                  lease_token CHAR(36), lease_until_ms BIGINT NOT NULL DEFAULT 0)
                """);
        jdbc.execute("""
                CREATE TABLE agent_supervised_publication_command (
                  run_id VARCHAR(128) REFERENCES agent_supervised_publication_workflow(run_id), request_id VARCHAR(128),
                  input_hash CHAR(64) NOT NULL, outbound_json CLOB NOT NULL, response_json CLOB,
                  prepare_company_id BIGINT, prepare_department_id BIGINT, prepare_actor_id VARCHAR(64),
                  prepare_operation VARCHAR(96), prepare_outbound_hash CHAR(64),
                  PRIMARY KEY(run_id,request_id))
                """);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("workflow/supervised-publication-click-fixture.sql"))
                .execute(database);
        store = new SupervisedPublicationStore(jdbc, json, new DataSourceTransactionManager(database));
        hashes = new OrchestrationStore(jdbc, json);
        lane = restart(START);
        when(transport.publicationConfigured()).thenReturn(true);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void signedHrFollowUpPreservesRealOriginalClickConfirmationAndDeadline(boolean login) throws Exception {
        var jdbc=new JdbcTemplate(database);
        var file=java.nio.file.Path.of("scripts/verification/fixtures/agent-hr-publication-follow-up.sql");
        if(!java.nio.file.Files.isRegularFile(file)) file=java.nio.file.Path.of("..").resolve(file);
        jdbc.execute(java.nio.file.Files.readString(file).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB", ""));
        when(transport.exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any())).thenAnswer(call->{
            JsonNode wire=call.getArgument(4);
            if("REQUEST".equals(wire.path("kind").asText())) return waitResult(wire,"hr-first",false,plan(DEPARTMENT));
            return login?waitResult(wire,"hr-old-login",true,plan(DEPARTMENT)):receipt(wire,"OUTCOME_UNKNOWN");
        });
        var first=command("hr-prepare",prepare()); var acted=command("hr-original-click",decision("PUBLISH",first));
        assertThat(acted.path("status").asText()).isEqualTo(login?"WAITING_LOGIN":"OUTCOME_UNKNOWN");
        var old=store.command(RUN,"hr-original-click");
        var key=java.security.KeyPairGenerator.getInstance("Ed25519"); var central=key.generateKeyPair();var auth=key.generateKeyPair();var agent=key.generateKeyPair();
        var clock=Clock.fixed(START.plusSeconds(1),ZoneOffset.UTC);
        var lane=new AgentHrPublicationFollowUp(jdbc,json,11,new Pin("central",central.getPublic()),new Pin("hr-auth",auth.getPublic()),clock);
        var source=new com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),11,42,43,"c".repeat(64));
        var loc=new AgentHrPublicationFollowUp.Locator(DEPARTMENT,RUN,"hr-original-click");
        var scratch=new Target(source,111,1,HASH);
        var item=lane.observe(scratch,loc);
        assertThat(item.planDeadline()).isEqualTo(START.plusSeconds(120).toEpochMilli());
        assertThat(item.loginDeadline()).isEqualTo(login?START.plusSeconds(90).toEpochMilli():null);
        var family=login?Family.AGENT_WAIT_LOGIN:Family.AGENT_UNKNOWN_RESULT;
        var manifest=new java.util.ArrayList<String>();
        var caseKey=HrHandoffCompletionEvidence.caseKey(source,111);
        manifest.add("HR_CASE_SET_V1:"+caseKey);
        for(var d:Domain.values()) {
            var cuts=new java.util.ArrayList<FamilyCut>();
            for(var f:Family.values())if(f.domain()==d)
                cuts.add(new FamilyCut(f,HASH,f==family?List.of(new HrHandoffCompletionEvidence.Item(item.pointer(),item.version())):List.of()));
            manifest.add(d.name()+":"+HrHandoffCompletionEvidence.sourceDigest(d,caseKey,cuts));
            for(var c:cuts){
                manifest.add(c.family().name()+":"+c.coverageRevision()+":"+c.items().size());
                for(var member:c.items())manifest.add(member.opaqueRef()+":"+member.versionDigest());
            }
        }
        String snapshot=String.join("\n",manifest);var finalTarget=new Target(source,111,1,HrHandoffCompletionEvidence.digest(snapshot));
        var accept=hrTestSeal(Action.RECIPIENT_ACCEPT,finalTarget,java.util.UUID.randomUUID(),43,83,finalTarget.manifestDigest(),auth.getPrivate());
        var review=hrTestSeal(Action.INDEPENDENT_REVIEW,finalTarget,java.util.UUID.randomUUID(),107,83,hrActionDigest(finalTarget,accept),auth.getPrivate());
        String approved=hrActionDigest(finalTarget,review);
        var prepared=java.util.Map.of(Domain.CUSTOMER,"e".repeat(64),Domain.LISTING,"d".repeat(64),Domain.MARKETING,"f".repeat(64),Domain.AGENT,"b".repeat(64));
        String fence=HrHandoffCompletionEvidence.digest(approved+"\n"+String.join("\n",java.util.Arrays.stream(Domain.values()).map(prepared::get).toList()));
        var internal=java.util.UUID.nameUUIDFromBytes(("activate:"+finalTarget.binding()+":"+review.request()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var activated=hrTestSeal(Action.ACTIVATE,finalTarget,internal,107,83,fence,auth.getPrivate());
        long now=clock.instant().getEpochSecond();
        var uns=new AgentHrPublicationFollowUp.Order(finalTarget,loc,item,snapshot,approved,prepared,accept,review,activated,java.util.UUID.randomUUID(),now,now+8,"central",null);
        var signed=new AgentHrPublicationFollowUp.Order(finalTarget,loc,item,snapshot,approved,prepared,accept,review,activated,uns.nonce(),now,now+8,"central",
                hrSignature("bkanent:marketing-to-agent:hr-handoff:follow-up:v1",uns.bytes(),central.getPrivate()));
        assertThatThrownBy(()->lane.applyCommitted(uns)).isInstanceOf(AuthzException.class);
        var other=new AgentHrPublicationFollowUp(jdbc,json,11,new Pin("central",agent.getPublic()),new Pin("hr-auth",auth.getPublic()),clock);
        assertThatThrownBy(()->other.applyCommitted(signed)).isInstanceOf(AuthzException.class);
        jdbc.update("UPDATE agent_supervised_publication_workflow SET lease_until_ms=? WHERE run_id=?",START.plusSeconds(30).toEpochMilli(),RUN);
        assertThatThrownBy(()->lane.applyCommitted(signed)).isInstanceOf(AuthzException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_publication_follow_up",Integer.class)).isZero();
        jdbc.update("UPDATE agent_supervised_publication_workflow SET lease_until_ms=0 WHERE run_id=?",RUN);
        assertThat(lane.applyCommitted(signed)).isEqualTo(signed.agreement());
        assertThat(lane.applyCommitted(signed)).isEqualTo(signed.agreement());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_publication_follow_up",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT receiver_user FROM agent_hr_publication_follow_up",Long.class)).isEqualTo(43L);
        assertThat(jdbc.queryForObject("SELECT receiver_broker FROM agent_hr_publication_follow_up",Long.class)).isEqualTo(83L);
        assertThat(jdbc.queryForObject("SELECT original_store FROM agent_hr_publication_follow_up",Long.class)).isEqualTo(111L);
        assertThat(jdbc.queryForObject("SELECT original_department FROM agent_hr_publication_follow_up",Long.class)).isEqualTo(DEPARTMENT);
        assertThat(jdbc.queryForObject("SELECT plan_deadline_ms FROM agent_hr_publication_follow_up",Long.class)).isEqualTo(item.planDeadline());
        assertThat(jdbc.queryForObject("SELECT old_login_deadline_ms FROM agent_hr_publication_follow_up",Long.class)).isEqualTo(item.loginDeadline());
        assertThat(store.command(RUN,"hr-original-click")).isEqualTo(old);
        assertThat(read(ACTOR,DEPARTMENT)).isEqualTo(acted);
        assertThat(read("43",DEPARTMENT)).isNull();
        verify(transport,times(2)).exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any());
        System.out.println("HR_REAL_AGENT_ORIGINAL_CLICK_FOLLOW_UP_RECEIPT_NO_CHANNEL_OR_OLD_FACT_CHANGE_OK "+item.stage());
    }

    @Test
    void hrAgentPhysicalAbsenceSignedOnlyAfterAllNativeFamiliesChecked() throws Exception {
        var jdbc=new JdbcTemplate(database);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("workflow/supervised-draft-fixture.sql")).execute(database);
        for(String name:List.of("agent-hr-managed-business-domain.sql","agent-hr-publication-follow-up.sql")){
            var f=java.nio.file.Path.of("scripts/verification/fixtures",name);
            if(!java.nio.file.Files.isRegularFile(f))f=java.nio.file.Path.of("..").resolve(f);
            for(var sql:java.nio.file.Files.readString(f).replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","").split(";\\s*\\n"))
                if(!sql.isBlank())jdbc.execute(sql);
        }
        // 真实持久读的最小方言投影；不通过假 RPC 返回空。
        jdbc.execute("CREATE TABLE agent_orchestration_run(run_id VARCHAR(128) PRIMARY KEY,user_id VARCHAR(128) NOT NULL)");
        for(String name:List.of("agent_workflow_checkpoint","agent_workflow_approval_claim","agent_task_artifact"))
            jdbc.execute("CREATE TABLE "+name+"(task_id VARCHAR(128))");
        for(String name:List.of("agent_tool_invocation","agent_skill_snapshot"))
            jdbc.execute("CREATE TABLE "+name+"(run_id VARCHAR(128))");
        for(String name:List.of("agent_async_task","agent_async_workflow"))
            jdbc.execute("CREATE TABLE "+name+"(user_id VARCHAR(128))");
        jdbc.update("INSERT INTO agent_orchestration_run VALUES ('other-actor', '900')");
        jdbc.update("INSERT INTO agent_workflow_checkpoint VALUES ('other-actor')");
        var keys=java.security.KeyPairGenerator.getInstance("Ed25519");var central=keys.generateKeyPair();var local=keys.generateKeyPair();
        var authentication=keys.generateKeyPair();var wrong=keys.generateKeyPair();
        var market=new Pin("fixture-market",central.getPublic());var agent=new Pin("fixture-agent",local.getPublic());
        var at=Clock.fixed(START.plusSeconds(1),ZoneOffset.UTC);
        var domain=new AgentHrBusinessDomain(jdbc,json,11,market,new Pin("fixture-auth",authentication.getPublic()),at);
        var off=AgentHrExecutionConfiguration.provider(domain,market,agent,local.getPrivate(),at,false);
        var real=AgentHrExecutionConfiguration.provider(domain,market,agent,local.getPrivate(),at,true);
        var exact=new com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),11,42,43,HASH);
        var t=new Target(exact,881,1,HASH);var n=java.util.UUID.randomUUID();
        var q=com.bkanent.common.authz.HrHandoffAgentExecutionRpc.ScopeRequest.sign(
            com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Read.SOURCE,t,null,n,at.instant(),market,central.getPrivate());
        assertThatThrownBy(()->off.source(q)).isInstanceOf(AuthzException.class);
        var forged=com.bkanent.common.authz.HrHandoffAgentExecutionRpc.ScopeRequest.sign(
            com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Read.SOURCE,t,null,n,at.instant(),market,wrong.getPrivate());
        assertThatThrownBy(()->real.source(forged)).isInstanceOf(AuthzException.class);
        var result=real.source(q);
        result.verify(Domain.AGENT,HrHandoffCompletionEvidence.caseKey(exact,881),n,agent,at.instant());
        assertThat(result.cuts()).hasSize(3).allSatisfy(c->assertThat(c.items()).isEmpty());
        var controlled=com.bkanent.common.authz.ControlledHrSnapshotFixture.h2(jdbc.getDataSource());
        var captured=domain.captureSnapshot(t,controlled,()->{});
        assertThat(captured.familyCuts(t)).isEqualTo(result.cuts());
        assertThat(captured.rows()).isEmpty();
        System.out.println("HR_AGENT_SNAPSHOT_EXACT_THREE_FAMILY_SOURCE_EMPTY_PROVEN_OK");
        var ddl=java.nio.file.Path.of("../sql/migrations/20261225_hr_local_source_index.sql");
        for(var sql:java.nio.file.Files.readString(ddl).replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","").split(";\\s*\\n"))
            if(!sql.isBlank())jdbc.execute(sql);
        var authPin=new Pin("fixture-auth",authentication.getPublic());
        var peer=com.bkanent.common.authz.ControlledHrDomainSourceFixture.create(t,Domain.AGENT,market,central.getPrivate(),agent,local.getPrivate(),
                authPin,authentication.getPrivate(),at,result.cuts());
        var index=new com.bkanent.common.authz.HrHandoffLocalSourceIndex(jdbc,Domain.AGENT,agent,at);
        var publication=new com.bkanent.common.authz.HrHandoffLocalSourcePublication(Domain.AGENT,index,agent,local.getPrivate(),at);
        var background=new AgentHrBackgroundSource(domain,controlled,publication);
        var collected=background.captureAndPublish(peer.observation());
        assertThat(collected.capture()).isEqualTo(peer.observation().capture());
        assertThat(collected.root()).isEqualTo(result.stableDigest());
        assertThat(collected.pages()).isEqualTo(3);assertThat(peer.pages()).hasSize(3).allSatisfy(x->assertThat(x.items()).isEmpty());
        assertThat(jdbc.queryForObject("SELECT status FROM hr_local_source_capture WHERE capture_id=?",String.class,collected.capture().toString())).isEqualTo("SEALED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_local_source_family",Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_local_source_member",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_state",Integer.class)).isZero();
        System.out.println("HR_AGENT_BACKGROUND_TWO_ACTUAL_EMPTY_SOURCES_THREE_EXPLICIT_PAGES_NO_EFFECT_OK");

        var scope=com.bkanent.common.authz.HrHandoffAgentExecutionRpc.ScopeRequest.sign(
            com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Read.RIGHTS,t,result,java.util.UUID.randomUUID(),at.instant(),market,central.getPrivate());
        assertThatThrownBy(()->real.source(scope)).isInstanceOf(AuthzException.class);
        var right=real.rights(scope);
        right.verify(t,result,agent,at.instant());
        assertThat(right.departments()).isEmpty();
        var wrongStore=new Target(exact,882,1,HASH);
        var wrongProof=com.bkanent.common.authz.HrHandoffAgentExecutionRpc.ScopeRequest.sign(
            com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Read.RIGHTS,wrongStore,result,java.util.UUID.randomUUID(),at.instant(),market,central.getPrivate());
        assertThatThrownBy(()->real.rights(wrongProof)).isInstanceOf(AuthzException.class);
        jdbc.update("INSERT INTO agent_workflow_checkpoint VALUES ('legacy-without-canonical-run')");
        assertThatThrownBy(()->real.source(q)).isInstanceOf(AuthzException.class);
        assertThatThrownBy(()->real.rights(scope)).isInstanceOf(AuthzException.class);
        jdbc.update("DELETE FROM agent_workflow_checkpoint WHERE task_id=?", "legacy-without-canonical-run");
        jdbc.update("INSERT INTO agent_async_task VALUES (NULL)");
        assertThatThrownBy(()->real.source(q)).isInstanceOf(AuthzException.class);
        jdbc.update("DELETE FROM agent_async_task WHERE user_id IS NULL");
        jdbc.update("INSERT INTO agent_orchestration_run VALUES ('late-original-actor',?)",ACTOR);
        assertThatThrownBy(()->real.rights(scope)).isInstanceOf(AuthzException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_state",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_items",Integer.class)).isZero();
        System.out.println("HR_AGENT_REAL_SCOPE_AND_RIGHT_SIGN_ONLY_NATIVE_ABSENCE_LEGACY_AND_LATE_WORK_UNKNOWN_OK");
    }

    @Test
    void scopedPrepareFencesRealRootAndAsyncAdmissionsWithoutStoppingNewStoreOrSending() throws Exception {
        var jdbc=new JdbcTemplate(database);jdbc.execute("SET MODE MySQL");
        var pop=new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
             new org.springframework.core.io.ClassPathResource("workflow/supervised-draft-fixture.sql"),
             new org.springframework.core.io.ClassPathResource("workflow/supervisor-durable-run-fixture.sql"));
        pop.execute(database);
        for(String name:List.of("agent-hr-managed-business-domain.sql","agent-hr-publication-follow-up.sql","agent-hr-scope-admission.sql")){
            var f=java.nio.file.Path.of("../scripts/verification/fixtures",name);
            for(var statement:java.nio.file.Files.readString(f).replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(",KEY ix_agent_hr_scope_actor(actor_id,company_id,original_store)","").split(";\\s*\\n"))
                if(!statement.isBlank())jdbc.execute(statement);
        }
        jdbc.execute("CREATE TABLE agent_hr_current_member(original_run VARCHAR(128),family VARCHAR(32),case_ref VARCHAR(36),version_no BIGINT,PRIMARY KEY(original_run,family))");
        for(String name:List.of("agent_workflow_approval_claim","agent_task_artifact"))jdbc.execute("CREATE TABLE "+name+"(task_id VARCHAR(128))");
        for(String name:List.of("agent_tool_invocation","agent_skill_snapshot"))jdbc.execute("CREATE TABLE "+name+"(run_id VARCHAR(128))");
        var base=java.nio.file.Files.readString(java.nio.file.Path.of("../sql/migrations/20261013_mysql_init_bootstrap.sql"));
        var task=base.substring(base.indexOf("CREATE TABLE IF NOT EXISTS agent_async_task ("));
        jdbc.execute(task.substring(0,task.indexOf(") ENGINE=InnoDB")+1).replaceAll(",\\s*KEY [^(]+\\([^)]*\\)",""));
        var mybatis=new com.baomidou.mybatisplus.core.MybatisConfiguration();
        var factory=new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();
        factory.setDataSource(database);factory.setConfiguration(mybatis);
        var global=new com.baomidou.mybatisplus.core.config.GlobalConfig();
        global.setMetaObjectHandler(new com.bkanent.agent.config.AgentMetaObjectHandler());
        factory.setGlobalConfig(global);
        var sessions=new org.mybatis.spring.SqlSessionTemplate(java.util.Objects.requireNonNull(factory.getObject()));
        mybatis.addMapper(com.bkanent.agent.mapper.AgentAsyncTaskMapper.class);
        mybatis.addMapper(com.bkanent.agent.mapper.AgentAsyncWorkflowMapper.class);
        var g=mock(com.bkanent.agent.service.SupervisorGovernanceService.class);
        when(g.extractGovernanceMetadata(org.mockito.ArgumentMatchers.<Map<String,Object>>any())).thenReturn(Map.of());
        var stream=mock(com.bkanent.agent.stream.SessionStreamService.class);
        var taskService=new com.bkanent.agent.service.SupervisorAsyncTaskService(null,null,null,stream,null,g,null,
                sessions.getMapper(com.bkanent.agent.mapper.AgentAsyncTaskMapper.class),json,new com.bkanent.agent.config.DistributedAgentProperties(),null);
        var workflowService=new com.bkanent.agent.service.SupervisorAsyncWorkflowService(null,stream,null,g,null,
                sessions.getMapper(com.bkanent.agent.mapper.AgentAsyncWorkflowMapper.class),json,new com.bkanent.agent.config.DistributedAgentProperties(),null);
        var drafts=new SupervisedDraftStore(jdbc,json,new DataSourceTransactionManager(database));
        var clock=Clock.fixed(START.plusSeconds(1),ZoneOffset.UTC);
        var gen=java.security.KeyPairGenerator.getInstance("Ed25519");var m=gen.generateKeyPair();var al=gen.generateKeyPair();var au=gen.generateKeyPair();
        var market=new Pin("fixture-market",m.getPublic());var lp=new Pin("fixture-agent",al.getPublic());
        var released=new java.util.concurrent.atomic.AtomicBoolean(false);
        com.bkanent.common.authz.HrHandoffEffectiveVisibilityRpc release=q->{
            q.verify(lp,clock.instant());
            assertThat(q.use()).isEqualTo(com.bkanent.common.authz.HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED);
            return released.get()?com.bkanent.common.authz.HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),market.id(),m.getPrivate()):null;
        };
        var guard=new AgentHrScopeAdmission(jdbc,11,release,market,lp,al.getPrivate(),clock);
        for(var app:List.of(hashes,taskService,workflowService))org.springframework.test.util.ReflectionTestUtils.setField(app,"hrAdmission",guard);
        drafts.bindHrScopeAdmission(guard);store.bindHrScopeAdmission(guard);
        var local=new AgentHrBusinessDomain(jdbc,json,11,market,new Pin("hr-auth",au.getPublic()),clock);
        local.bindScopedAdmission(guard);
        var rpc=AgentHrExecutionConfiguration.provider(local,market,lp,al.getPrivate(),clock,true);
        var exact=new com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),11,42,43,HASH);
        var probed=new Target(exact,881,1,HASH);
        var nonce=java.util.UUID.randomUUID();
        var inquiry=com.bkanent.common.authz.HrHandoffAgentExecutionRpc.ScopeRequest.sign(
                com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Read.SOURCE,probed,null,nonce,clock.instant(),market,m.getPrivate());
        var s=rpc.source(inquiry);
        var pageTx=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(database));
        pageTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        for(var family:s.cuts())pageTx.executeWithoutResult(st->local.validateSnapshotPage(probed,
                new com.bkanent.common.authz.HrHandoffLocalSourceIndex.Page(family.family(),family.coverageRevision(),0,0,s.issued(),List.of())));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_state",Integer.class)).isZero();
        System.out.println("HR_AGENT_CURRENT_LOCKED_ORIGINAL_EMPTY_PAGES_NO_PARENT_OR_EFFECT_OK");
        var cut=new AgentHrBusinessDomain.Cut(List.of(),false);
        var manifest=new java.util.ArrayList<String>();manifest.add("HR_CASE_SET_V1:"+HrHandoffCompletionEvidence.caseKey(exact,881));
        manifest.add("AGENT:"+s.stableDigest());
        for(var f:Family.values())if(f.domain()==Domain.AGENT)manifest.addAll(cut.familyLines(f,probed));
        String text=String.join("\n",manifest);
        var t=new Target(exact,881,1,HrHandoffCompletionEvidence.digest(text));
        var a=hrTestSeal(Action.RECIPIENT_ACCEPT,t,java.util.UUID.randomUUID(),43,83,t.manifestDigest(),au.getPrivate());
        var b=hrTestSeal(Action.INDEPENDENT_REVIEW,t,java.util.UUID.randomUUID(),107,83,hrActionDigest(t,a),au.getPrivate());
        String approved=hrActionDigest(t,b);long at=clock.instant().getEpochSecond();
        var prep=com.bkanent.common.authz.HrHandoffAgentExecutionRpc.sign(Effect.PREPARED_NO_EFFECT,t,text,approved,s.stableDigest(),
                java.util.UUID.randomUUID(),at,at+8,a,b,null,Map.of(),market,m.getPrivate());
        var receipt=rpc.apply(prep);var prepared=receipt.receiptId();
        receipt.verify(Domain.AGENT,Effect.PREPARED_NO_EFFECT,t,approved,s.stableDigest(),prep.nonce(),lp,clock.instant());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_scope_reservation",Integer.class)).isOne();
        java.util.function.Function<String,com.bkanent.agent.model.distributed.SupervisorTaskRequest> input=id->
            new com.bkanent.agent.model.distributed.SupervisorTaskRequest(SESSION,ACTOR,id,"sandbox-trace","合成原案",Map.of(),"api",false);
        try(var signed=storeIngress(au,881)){
            assertThatThrownBy(()->hashes.register("old-blocked",input.apply("old-blocked"))).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->taskService.submitTask(input.apply("old-task"))).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->workflowService.submitWorkflow(input.apply("old-workflow"))).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->drafts.register("old-draft",ACTOR,SESSION,clock.millis())).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->store.register("old-pub",ACTOR,DEPARTMENT,SESSION)).isInstanceOf(AuthzException.class);
        }
        assertThatThrownBy(()->hashes.register("unknown-blocked",input.apply("unknown-blocked"))).isInstanceOf(AuthzException.class);
        try(var signed=storeIngress(au,882)){
            hashes.register("new-shop",input.apply("new-shop"));
            hashes.register("new-shop",input.apply("new-shop"));
            taskService.submitTask(input.apply("new-task"));
            workflowService.submitWorkflow(input.apply("new-workflow"));
            drafts.register("new-draft",ACTOR,SESSION,clock.millis());
            store.register("new-pub",ACTOR,DEPARTMENT,SESSION);
        }
        assertThat(jdbc.queryForList("SELECT DISTINCT original_store FROM agent_hr_scope_admission",Long.class)).containsExactly(882L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_scope_admission",Integer.class)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_async_task",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_async_workflow",Integer.class)).isOne();
        assertThat(rpc.source(inquiry).stableDigest()).isEqualTo(s.stableDigest());
        var preparedBy=Map.of(Domain.CUSTOMER,"e".repeat(64),Domain.LISTING,"d".repeat(64),Domain.MARKETING,"f".repeat(64),Domain.AGENT,prepared);
        var f=HrHandoffCompletionEvidence.digest(approved+"\n"+String.join("\n",java.util.Arrays.stream(Domain.values()).map(preparedBy::get).toList()));
        var activate=hrTestSeal(Action.ACTIVATE,t,com.bkanent.common.authz.HrHandoffAuthorityRpc.activationKey(t,b.request()),107,83,f,au.getPrivate());
        var apply=com.bkanent.common.authz.HrHandoffAgentExecutionRpc.sign(Effect.EFFECTIVE,t,text,approved,s.stableDigest(),java.util.UUID.randomUUID(),at,at+8,
                a,b,activate,preparedBy,market,m.getPrivate());
        var effect=rpc.apply(apply);
        effect.verify(Domain.AGENT,Effect.EFFECTIVE,t,approved,s.stableDigest(),apply.nonce(),lp,clock.instant());
        assertThat(rpc.apply(apply).receiptId()).isEqualTo(effect.receiptId());
        released.set(true);
        try(var signed=storeIngress(au,881)){hashes.register("released-old",input.apply("released-old"));}
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_scope_reservation",Integer.class)).isZero();
        assertThatThrownBy(()->rpc.source(inquiry)).isInstanceOf(AuthzException.class);
        assertThat(rpc.apply(apply).receiptId()).isEqualTo(effect.receiptId());
        verifyNoInteractions(transport);
        System.out.println("HR_AGENT_REAL_SQL_ROOT_ASYNC_AND_SUPERVISED_ADMISSIONS_SAME_SCOPE_PREPARE_ACTIVATE_NEW_STORE_UNTOUCHED_OK");
    }

    private static com.bkanent.common.authz.AuthzRequestScope.Scope storeIngress(java.security.KeyPair issuer,long store){
        String name="fixture-ingress";long now=Instant.now().getEpochSecond();
        String token="synthetic-agent-approval";var n=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var ids=Map.of("COMPANY",11L,"ORG_STORE",store,"BROKER",82L);
        var actions=List.of("agent.workflow.invoke");String path="/agent/supervisor/workflows/async";
        byte[] bytes="{}".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var b=new com.bkanent.common.authz.RequestBinding("gateway","agent-service","POST",path,path,List.of(),"scope-admission",null,null,
                com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(bytes),HASH,n,now,now+20);
        var s=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationSnapshot(ACTOR,2,3,false,actions,null,ids,
                com.bkanent.common.authz.AuthzContract.ALGORITHM,name,null),issuer.getPrivate());
        var h=com.bkanent.common.authz.AuthzCanonicalHash.snapshotHash(s);
        var c=com.bkanent.common.authz.AuthzSignature.sign(new AuthorizationContext(ACTOR,2,1,h,actions,"agent-service",b.requestId(),null,null,HASH,
                com.bkanent.common.authz.AuthzCanonicalHash.resolveRequestHash(token,b),n,now,now+18,now+20,ids,
                com.bkanent.common.authz.AuthzContract.ALGORITHM,name,null),issuer.getPrivate());
        var f=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthzFreshness(ACTOR,2,1,
                com.bkanent.common.authz.AuthorizationStatus.ACTIVE,h,now,now+15,n,com.bkanent.common.authz.AuthzContract.ALGORITHM,name,null),issuer.getPrivate());
        return com.bkanent.common.authz.AuthzRequestScope.verifyAndOpen(new com.bkanent.common.authz.AuthzResponse(s,c,f),b,token,
                "agent-service","POST",path,null,bytes,Map.of(name,issuer.getPublic()),Instant.now());
    }

    @Test
    void actualScopedSavePartialPagesKeepOriginalRecoveryAndSeparateReleaseProof() throws Exception {actualScopedSavePartialPages(false);}
    @Test void actualScopedSaveCommittedPagesAdvanceOnlyOriginalHeadAfterCentralCommit() throws Exception {actualScopedSavePartialPages(true);}
    private void actualScopedSavePartialPages(boolean committed) throws Exception {
        var jdbc=new JdbcTemplate(database);jdbc.execute("SET MODE MySQL");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("workflow/supervised-draft-fixture.sql"),
                new org.springframework.core.io.ClassPathResource("workflow/supervisor-durable-run-fixture.sql")).execute(database);
        for(String file:List.of("../scripts/verification/fixtures/agent-hr-managed-business-domain.sql",
                "../scripts/verification/fixtures/agent-hr-publication-follow-up.sql","../scripts/verification/fixtures/agent-hr-scope-admission.sql",
                "../sql/migrations/20261225_hr_local_source_index.sql","../sql/migrations/20261225_hr_local_partial_prepare.sql","../sql/migrations/20261225_hr_final_prepare.sql","../sql/migrations/20261225_hr_committed_page.sql")){
            for(var sql:java.nio.file.Files.readString(java.nio.file.Path.of(file)).replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(",KEY ix_agent_hr_scope_actor(actor_id,company_id,original_store)","").split(";\\s*\\n"))
                if(!sql.isBlank())jdbc.execute(sql);
        }
        jdbc.execute("CREATE TABLE agent_hr_current_member(original_run VARCHAR(128),family VARCHAR(32),case_ref VARCHAR(36),version_no BIGINT,PRIMARY KEY(original_run,family))");
        for(String name:List.of("agent_workflow_approval_claim","agent_task_artifact"))jdbc.execute("CREATE TABLE "+name+"(task_id VARCHAR(128))");
        for(String name:List.of("agent_tool_invocation","agent_skill_snapshot"))jdbc.execute("CREATE TABLE "+name+"(run_id VARCHAR(128))");
        jdbc.execute("CREATE TABLE agent_async_task(async_task_id VARCHAR(128),user_id VARCHAR(64))");
        var clock=Clock.fixed(START.plusSeconds(1),ZoneOffset.UTC);var keys=java.security.KeyPairGenerator.getInstance("Ed25519");
        var marketing=keys.generateKeyPair();var authority=keys.generateKeyPair();var agent=keys.generateKeyPair();
        var market=new Pin("page-marketing",marketing.getPublic());var auth=new Pin("page-auth",authority.getPublic());var local=new Pin("page-agent",agent.getPublic());
        var visibleEffect=new java.util.concurrent.atomic.AtomicReference<String>();
        var guard=new AgentHrScopeAdmission(jdbc,11,q->{
            if(!committed)throw new AssertionError("新案不得拿旧整域父票释放");
            q.verify(local,clock.instant());
            assertThat(q.use()).isEqualTo(HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE);
            if(visibleEffect.get()==null)throw new AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
            assertThat(q.receipt()).isEqualTo(visibleEffect.get());
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),market.id(),marketing.getPrivate());
        },market,local,agent.getPrivate(),clock);
        var storeDraft=new SupervisedDraftStore(jdbc,json,new DataSourceTransactionManager(database));storeDraft.bindHrScopeAdmission(guard);
        var domain=new AgentHrBusinessDomain(jdbc,json,11,market,auth,clock);domain.bindScopedAdmission(guard);domain.bindLinkedStoreSave(true);
        var actualDraft=new SupervisedDraftCoordinator(storeDraft,hashes,json,transport,mock(com.bkanent.agent.stream.SessionStreamService.class),Clock.fixed(START,ZoneOffset.UTC));
        actualDraft.bindHrDraftBusinessOrigin(new AgentHrDraftBusinessOrigin(jdbc,json,11));actualDraft.bindHrBusinessReservation(domain);
        String run="partial-original-save",request=java.util.UUID.randomUUID().toString();
        when(transport.configured()).thenReturn(true);
        when(transport.exchange(anyString(),anyString(),anyString(),eq(SESSION),any())).thenAnswer(call -> {
            String dest=call.getArgument(0);JsonNode wire=call.getArgument(4);var out=response(wire,"initial");
            out.put("workflowId",run).put("sourceAgent",dest).put("action",wire.path("action").asText());
            if("listing-agent".equals(dest)){
                var p=out.put("status","SUCCEEDED").putObject("payload").put("status","AVAILABLE").putObject("snapshot")
                        .put("listingId","21").put("listingVersion","v1").put("contentHash",HASH).put("listingStatus","ON_SALE")
                        .put("askingPriceYuan","3000000").put("observedAt",START.toString());
                p.putObject("facts").put("title","房源").put("layout","两居").put("areaSquareMetres","80");
            }else if("REQUEST".equals(wire.path("kind").asText())){
                out.put("status","WAITING_DOMAIN").putObject("payload").put("dependencyId",out.path("messageId").textValue())
                    .put("targetAgent","listing-agent").put("action","listing.snapshot.read").put("contractVersion","1.0")
                    .putObject("request").put("purpose","MARKETING_DRAFT_CREATE").set("listingRef",wire.at("/payload/listingRef"));
            }else throw new SupervisedWorkflowTransport.TransportException();
            return out;
        });
        var client=new com.bkanent.agent.authorization.LocalDraftBoundAuthorization(authority,ACTOR,SESSION,List.of("listing.read","marketing.draft.write.own"),
                Map.of("COMPANY",11L,"ORG_STORE",881L,"BROKER",82L));
        var create=json.readTree("""
            {"type":"SAVE","title":"合成待办","body":"合成原正文","listingRef":{"sourceSystem":"legacy-local","sourceId":"21"}}
            """);
        String execution=hashes.hash(hashes.json(Map.of("kind","supervised-marketing-draft-command-v1","actor",ACTOR,"runId",run,
                "sessionId",SESSION,"requestId",request,"command",create)));
        try(var ignored=client.openWithVerifiedIngress(run,java.util.UUID.randomUUID().toString(),execution,json.writeValueAsBytes(create))){
            assertThat(actualDraft.command(ACTOR,run,SESSION,request,create).path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
        }
        var before=jdbc.queryForList("SELECT * FROM agent_supervised_draft_command");
        var target=new Target(new com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),11,42,43,HASH),881,1,HASH);
        var snapshot=com.bkanent.common.authz.ControlledHrSnapshotFixture.h2(database);var actualSource=domain.captureSnapshot(target,snapshot,()->{});
        assertThat(actualSource.rows()).hasSize(1);
        var index=new HrHandoffLocalSourceIndex(jdbc,Domain.AGENT,local,clock);
        var peer=com.bkanent.common.authz.ControlledHrDomainSourceFixture.create(target,Domain.AGENT,market,marketing.getPrivate(),local,agent.getPrivate(),
                auth,authority.getPrivate(),clock,actualSource.familyCuts(target));
        var background=new AgentHrBackgroundSource(domain,snapshot,new HrHandoffLocalSourcePublication(Domain.AGENT,index,local,agent.getPrivate(),clock));
        var captured=background.captureAndPublish(peer.observation());assertThat(captured.pages()).isEqualTo(3);
        var originalRequest=java.util.UUID.randomUUID();var prepareAttempt=java.util.UUID.randomUUID();String command=HrHandoffCompletionEvidence.digest("controlled-agent-original-command"),approval=HrHandoffCompletionEvidence.digest("controlled-agent-original-approved");
        var accepted=pageTestSeal(Action.RECIPIENT_ACCEPT,target,java.util.UUID.randomUUID(),43,83,target.manifestDigest(),auth.id(),authority.getPrivate());
        var reviewed=pageTestSeal(Action.INDEPENDENT_REVIEW,target,originalRequest,44,83,hrActionDigest(target,accepted),auth.id(),authority.getPrivate());
        approval=hrActionDigest(target,reviewed);
        final String originalApproval=approval;
        var canCommit=new java.util.concurrent.atomic.AtomicBoolean(false);
        var released=new java.util.concurrent.atomic.AtomicBoolean(false);
        var releaseCalls=new java.util.concurrent.atomic.AtomicInteger();
        HrHandoffCommandStateRpc central=q->{
            releaseCalls.incrementAndGet();
            q.verify(local,clock.instant());assertThat(q.target()).isEqualTo(target);
            assertThat(q.request()).isEqualTo(originalRequest);assertThat(q.command()).isEqualTo(command);
            if(q.purpose()==HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT){
                if(!canCommit.get())throw new AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
                return HrHandoffCommandStateRpc.Proof.sign(q,originalApproval,clock.instant(),market.id(),marketing.getPrivate());
            }
            assertThat(q.purpose()).isEqualTo(HrHandoffCommandStateRpc.Purpose.RELEASE_PARTIAL);
            if(!released.get())throw new AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
            return HrHandoffCommandStateRpc.Proof.sign(q,null,clock.instant(),market.id(),marketing.getPrivate());
        };
        var worker=new AgentHrPartialPreparation(jdbc,11,market,auth,local,agent.getPrivate(),central,index,domain,guard,clock);
        var pages=peer.pages().stream().map(p->HrHandoffBatchPlan.fromVerifiedSourcePage(target,p)).toList();
        java.util.function.Function<HrHandoffBatchPlan.Page,HrHandoffLocalPartialPreparation.Receipt> perform=p->{
            var q=HrHandoffBatchPrepareRpc.Request.sign(target,originalRequest,command,originalApproval,prepareAttempt,Domain.AGENT,p,clock.instant(),market.id(),marketing.getPrivate());
            var permit=HrHandoffBatchPrepareRpc.Reply.sign(q,captured.capture(),captured.root(),83,clock.instant().getEpochSecond()+8,clock.instant(),auth.id(),authority.getPrivate());
            var originalPageObserved=worker.observe(q,permit);
            var lookup=HrHandoffDomainPreparePageRpc.Command.sign(HrHandoffDomainPreparePageRpc.Action.OBSERVE,
                    q,permit,clock.instant(),market.id(),marketing.getPrivate());
            var view=worker.port().observe(lookup);view.verify(lookup,local,clock.instant());
            if(originalPageObserved==null) {assertThat(view.state()).isEqualTo(HrHandoffDomainPreparePageRpc.State.NOT_ACCEPTED);}
            var delivery=HrHandoffDomainPreparePageRpc.Command.sign(HrHandoffDomainPreparePageRpc.Action.PREPARE,
                    q,permit,clock.instant(),market.id(),marketing.getPrivate());
            var acceptedPage=worker.port().prepare(delivery);acceptedPage.verify(delivery,local,clock.instant());
            var received=worker.observe(q,permit);
            assertThat(received.receipt()).isEqualTo(acceptedPage.receipt());
            assertThat(worker.observe(q,permit)).isEqualTo(received);
            if(originalPageObserved!=null)assertThat(received).isEqualTo(originalPageObserved);
            return received;
        };
        assertThatThrownBy(()->perform.apply(pages.get(1))).isInstanceOf(AuthzException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_local_partial_scope",Integer.class)).isZero();
        var first=perform.apply(pages.get(0));assertThat(perform.apply(pages.get(0))).isEqualTo(first);
        var nextCase=new Target(new com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),11,43,44,HASH),881,1,HASH);
        var incomingTx=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(database));
        assertThatThrownBy(()->incomingTx.executeWithoutResult(st->guard.lock(nextCase))).isInstanceOf(AuthzException.class);

        try(var signed=storeIngress(authority,881)){
            assertThatThrownBy(()->storeDraft.register("forbidden-new-old-store",ACTOR,SESSION,clock.millis())).isInstanceOf(AuthzException.class);
        }
        try(var signed=storeIngress(authority,882)){storeDraft.register("legitimate-new-store",ACTOR,SESSION,clock.millis());}
        perform.apply(pages.get(1));var last=perform.apply(pages.get(2));assertThat(last.pagesSealed()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_local_partial_page",Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_local_partial_member",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_local_partial_resource WHERE active_slot=1",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_state",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_current_member",Integer.class)).isZero();
        assertThat(jdbc.queryForList("SELECT * FROM agent_supervised_draft_command")).isEqualTo(before);
        var currentSource=domain.captureSnapshot(target,snapshot,()->{});
        var finalPeer=com.bkanent.common.authz.ControlledHrDomainSourceFixture.create(target,Domain.AGENT,market,marketing.getPrivate(),local,agent.getPrivate(),
                auth,authority.getPrivate(),clock,currentSource.familyCuts(target));
        var finalCapture=background.captureAndPublish(finalPeer.observation());
        assertThat(finalCapture.root()).isEqualTo(captured.root());assertThat(finalCapture.capture()).isNotEqualTo(captured.capture());
        var finalAttempt=java.util.UUID.randomUUID();HrHandoffFinalPageJournal.Result aggregate=null;
        for(var page:pages){
            var qf=HrHandoffFinalPreparePageRpc.Request.sign(target,originalRequest,command,originalApproval,prepareAttempt,finalAttempt,Domain.AGENT,page,first.partialRef(),
                    clock.instant(),market.id(),marketing.getPrivate());
            var pf=HrHandoffFinalPreparePageRpc.Reply.sign(qf,captured.capture(),finalCapture.capture(),finalCapture.root(),83,
                    clock.instant().getEpochSecond()+8,clock.instant(),auth.id(),authority.getPrivate());
            var lookup=HrHandoffDomainFinalPageRpc.Command.sign(HrHandoffDomainFinalPageRpc.Mode.OBSERVE,qf,pf,clock.instant(),market.id(),marketing.getPrivate());
            var absent=worker.finalPort().observe(lookup);absent.verify(lookup,local,clock.instant());
            assertThat(absent.state()).isEqualTo(HrHandoffDomainFinalPageRpc.State.NOT_ACCEPTED);
            var execute=HrHandoffDomainFinalPageRpc.Command.sign(HrHandoffDomainFinalPageRpc.Mode.FINALIZE,qf,pf,clock.instant(),market.id(),marketing.getPrivate());
            var v=worker.finalPort().finalizePage(execute);v.verify(execute,local,clock.instant());
            aggregate=worker.finalizePage(qf,pf);assertThat(v.finalPageProof()).isEqualTo(aggregate.proof());
            var reread=worker.finalPort().observe(lookup);reread.verify(lookup,local,clock.instant());
            assertThat(reread.finalPageProof()).isEqualTo(aggregate.proof());assertThat(reread.preparedReceipt()).isEqualTo(aggregate.preparedReceipt());
        }
        assertThat(aggregate).isNotNull();assertThat(aggregate.preparedReceipt()).isNotNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_final_prepare_page",Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_state",Integer.class)).isZero();
        assertThat(jdbc.queryForList("SELECT * FROM agent_supervised_draft_command")).isEqualTo(before);
        System.out.println("HR_AGENT_FINAL_CURRENT_REAL_SAVE_AND_THREE_PAGES_AGGREGATE_NO_EFFECT_OK");
        if(committed){
            var all=new java.util.EnumMap<Domain,String>(Domain.class);
            for(var d:Domain.values())all.put(d,d==Domain.AGENT?aggregate.preparedReceipt():HrHandoffCompletionEvidence.digest("controlled-final-"+d));
            String fence=HrHandoffCompletionEvidence.digest(originalApproval+"\n"+String.join("\n",java.util.Arrays.stream(Domain.values()).map(all::get).toList()));
            var activate=pageTestSeal(Action.ACTIVATE,target,HrHandoffAuthorityRpc.activationKey(target,originalRequest),44,83,fence,auth.id(),authority.getPrivate());
            java.util.function.BiFunction<HrHandoffCommittedPageRpc.Mode,HrHandoffBatchPlan.Page,HrHandoffCommittedPageRpc.View> commit=(mode,p)->{
                var q=HrHandoffCommittedPageRpc.Command.sign(mode,target,command,originalApproval,accepted,reviewed,activate,all,Domain.AGENT,
                        captured.root(),first.partialRef(),finalAttempt,p,clock.instant(),market.id(),marketing.getPrivate());
                var result=mode==HrHandoffCommittedPageRpc.Mode.APPLY?worker.committedPort().apply(q):worker.committedPort().observe(q);
                result.verify(q,local,clock.instant());return result;
            };
            assertThatThrownBy(()->commit.apply(HrHandoffCommittedPageRpc.Mode.APPLY,pages.get(0))).isInstanceOf(AuthzException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_state",Integer.class)).isZero();
            canCommit.set(true);
            assertThatThrownBy(()->commit.apply(HrHandoffCommittedPageRpc.Mode.APPLY,pages.get(1))).isInstanceOf(AuthzException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_committed_scope",Integer.class)).isZero();
            assertThat(commit.apply(HrHandoffCommittedPageRpc.Mode.OBSERVE,pages.get(0)).state()).isEqualTo(HrHandoffCommittedPageRpc.State.NOT_ACCEPTED);
            HrHandoffCommittedPageRpc.View lastEffect=null;
            for(int i=0;i<pages.size();i++){
                var page=pages.get(i);lastEffect=commit.apply(HrHandoffCommittedPageRpc.Mode.APPLY,page);
                assertThat(commit.apply(HrHandoffCommittedPageRpc.Mode.OBSERVE,page).localEffect()).isEqualTo(lastEffect.localEffect());
                assertThat(commit.apply(HrHandoffCommittedPageRpc.Mode.APPLY,page).localEffect()).isEqualTo(lastEffect.localEffect());
                assertThat(jdbc.queryForList("SELECT * FROM agent_supervised_draft_command")).isEqualTo(before);
                if(i+1<pages.size()){
                    assertThat(lastEffect.effectReceipt()).isNull();
                    assertThat(jdbc.queryForObject("SELECT effect_receipt FROM agent_hr_business_domain_state",String.class)).isNull();
                }
            }
            assertThat(lastEffect).isNotNull();assertThat(lastEffect.effectReceipt()).isNotNull();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_current_member",Integer.class)).isOne();
            assertThat(jdbc.queryForObject("SELECT receiver_user FROM agent_hr_business_domain_state",Long.class)).isEqualTo(43L);
            assertThat(jdbc.queryForObject("SELECT original_run FROM agent_hr_business_domain_items",String.class)).isEqualTo(run);
            assertThat(jdbc.queryForObject("SELECT original_request FROM agent_hr_business_domain_items",String.class)).isEqualTo(request);
            var later=new Target(new com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),11,43,44,HASH),881,1,HASH);
            var tx=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(database));
            assertThatThrownBy(()->tx.execute(st->guard.lineagePage(later,List.of(run)))).isInstanceOf(AuthzException.class);
            visibleEffect.set(lastEffect.effectReceipt());
            incomingTx.executeWithoutResult(st->guard.lock(nextCase));
            assertThat(tx.execute(st->guard.lineagePage(later,List.of(run))).inherited().get(run).request()).isEqualTo(request);
            try(var signed=storeIngress(authority,881)){storeDraft.register("legitimate-after-complete-store",ACTOR,SESSION,clock.millis());}
            assertThat(commit.apply(HrHandoffCommittedPageRpc.Mode.OBSERVE,pages.get(0)).state()).isEqualTo(HrHandoffCommittedPageRpc.State.EFFECT_RECORDED);
            assertThat(jdbc.queryForList("SELECT * FROM agent_supervised_draft_command")).isEqualTo(before);
            System.out.println("HR_AGENT_REAL_COMMITTED_ORIGINAL_SAVE_HEAD_REPLAY_NO_COMMAND_AND_COMPLETE_VISIBILITY_OK");
            return;
        }

        var recover=json.createObjectNode().put("type","RECOVER");String recovery=hashes.hash(hashes.json(Map.of("kind","supervised-marketing-draft-command-v1","actor",ACTOR,"runId",run,
                "sessionId",SESSION,"requestId",request,"command",recover)));
        int beforeRecovery=releaseCalls.get();
        try(var ignored=client.openWithVerifiedIngress(run,java.util.UUID.randomUUID().toString(),recovery,json.writeValueAsBytes(recover))){
            assertThatThrownBy(()->actualDraft.command(ACTOR,run,SESSION,request,recover)).isInstanceOf(AuthzException.class);
        }
        assertThat(releaseCalls.get()).isGreaterThan(beforeRecovery);
        released.set(true);
        try(var signed=storeIngress(authority,881)){storeDraft.register("legitimate-released-store",ACTOR,SESSION,clock.millis());}
        var tx=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(database));
        tx.executeWithoutResult(st->{guard.lockStoreDraftActor(ACTOR);assertThat(guard.releaseStoreDraft(run)).isTrue();});
        assertThat(jdbc.queryForObject("SELECT status FROM hr_local_partial_scope",String.class)).isEqualTo("RELEASED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_local_partial_resource WHERE active_slot=1",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hr_local_partial_member",Integer.class)).isOne();
        assertThat(jdbc.queryForList("SELECT * FROM agent_supervised_draft_command")).isEqualTo(before);
        assertThatThrownBy(()->perform.apply(pages.get(0))).isInstanceOf(AuthzException.class);
        System.out.println("HR_AGENT_REAL_SCOPED_SAVE_PARTIAL_THREE_PAGES_ORIGINAL_RUN_FENCE_RELEASE_NO_PARENT_NO_ACTION_OK");
    }

    @Test
    void hrThreeManagedFamiliesPrepareAndApplyWithoutResumingAnyCommand() throws Exception {
        var jdbc=new JdbcTemplate(database);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("workflow/supervised-draft-fixture.sql")).execute(database);
        java.nio.file.Path ddl=java.nio.file.Path.of("../scripts/verification/fixtures/agent-hr-managed-business-domain.sql");
        if(!java.nio.file.Files.isRegularFile(ddl))ddl=java.nio.file.Path.of("scripts/verification/fixtures/agent-hr-managed-business-domain.sql");
        for(var statement:java.nio.file.Files.readString(ddl).replace(" ENGINE=InnoDB","").split(";\\s*\\n"))
            if(!statement.isBlank())jdbc.execute(statement);
        for(var statement:java.nio.file.Files.readString(java.nio.file.Path.of("../scripts/verification/fixtures/agent-hr-scope-admission.sql"))
                .replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                .replace(",KEY ix_agent_hr_scope_actor(actor_id,company_id,original_store)","").split(";\\s*\\n"))
            if(!statement.isBlank())jdbc.execute(statement);
        jdbc.execute("CREATE TABLE agent_hr_current_member(original_run VARCHAR(128),family VARCHAR(32),case_ref VARCHAR(36),version_no BIGINT,PRIMARY KEY(original_run,family))");
        for(String name:List.of("agent_orchestration_run","agent_async_task","agent_async_workflow"))
            jdbc.execute("CREATE TABLE "+name+" (user_id VARCHAR(128))");
        when(transport.configured()).thenReturn(true);
        String loginRun="hr-original-login",unknownRun="hr-original-uncertain",draftRun="hr-original-save",draftRequest=java.util.UUID.randomUUID().toString();
        when(transport.exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any())).thenAnswer(c->{
            JsonNode w=c.getArgument(4);String r=w.path("workflowId").asText();
            String part=loginRun.equals(r)?"wait":"unknown";
            var p=plan(DEPARTMENT);((ObjectNode)p.path("ref")).put("planId","plan-"+part);
            ((ObjectNode)p.at("/approvedDraft/draft/ref")).put("contentId","draft-"+part);
            ObjectNode answer;
            if("REQUEST".equals(w.path("kind").textValue())||loginRun.equals(r)){
                boolean login=!"REQUEST".equals(w.path("kind").textValue());
                answer=waitResult(w,"original-"+part+(login?"-login":"-initial"),login,p);
                ((ObjectNode)answer.at("/payload/subject")).put("resourceId","plan-"+part);
            }else{
                answer=receipt(w,"OUTCOME_UNKNOWN");
                ((ObjectNode)answer.path("payload")).put("attemptId","attempt-"+part).put("receiptId","receipt-"+part).set("plan",p.path("ref"));
            }
            return answer.put("workflowId",r);
        });
        var oldLogin=new java.util.concurrent.atomic.AtomicReference<JsonNode>();
        for(String r:List.of(loginRun,unknownRun)){
            var input=prepare();
            ((ObjectNode)input.path("approvedDraft")).put("contentId",loginRun.equals(r)?"draft-wait":"draft-unknown");
            var f=command(r,"prepare",input,ACTOR,DEPARTMENT,List.of(PUBLICATION_PREPARE));
            var old=command(r,"publish",decision("PUBLISH",f),ACTOR,DEPARTMENT,List.of(PUBLICATION_PUBLISH));
            assertThat(old.path("status").asText()).isEqualTo(loginRun.equals(r)?"WAITING_LOGIN":"OUTCOME_UNKNOWN");
            if(loginRun.equals(r)) oldLogin.set(old);
        }
        var ds=new SupervisedDraftStore(jdbc,json,new DataSourceTransactionManager(database));
        var nativeDraft=new SupervisedDraftCoordinator(ds,hashes,json,transport,mock(com.bkanent.agent.stream.SessionStreamService.class),
                Clock.fixed(START,ZoneOffset.UTC));
        nativeDraft.bindHrDraftBusinessOrigin(new AgentHrDraftBusinessOrigin(jdbc,json,11));
        when(transport.exchange(anyString(),anyString(),anyString(),eq(SESSION),any())).thenAnswer(call -> {
            String dest=call.getArgument(0);JsonNode w=call.getArgument(4);
            var out=response(w,"initial");
            out.put("workflowId",draftRun).put("sourceAgent",dest).put("action",w.path("action").asText());
            if("listing-agent".equals(dest)) {
                var p=out.put("status","SUCCEEDED").putObject("payload").put("status","AVAILABLE").putObject("snapshot")
                    .put("listingId","21").put("listingVersion","v1").put("contentHash",HASH).put("listingStatus","ON_SALE")
                    .put("askingPriceYuan","3000000").put("observedAt",START.toString());
                p.putObject("facts").put("title","房源").put("layout","两居").put("areaSquareMetres","80");
            }else if("REQUEST".equals(w.path("kind").textValue())){
                out.put("status","WAITING_DOMAIN").putObject("payload").put("dependencyId",out.path("messageId").textValue())
                    .put("targetAgent","listing-agent").put("action","listing.snapshot.read").put("contractVersion","1.0")
                    .putObject("request").put("purpose","MARKETING_DRAFT_CREATE").set("listingRef",w.at("/payload/listingRef"));
            }else throw new SupervisedWorkflowTransport.TransportException(); // 不调用营销最终动作，确切恢复留在同原稿步骤。
            return out;
        });
        var key=java.security.KeyPairGenerator.getInstance("Ed25519");
        var auth=key.generateKeyPair();var marketing=key.generateKeyPair();
        var pageSigner=key.generateKeyPair();var pagePin=new Pin("page-agent",pageSigner.getPublic());
        var pageMarket=new Pin("fixture-market",marketing.getPublic());var pageAuth=new Pin("hr-auth",auth.getPublic());
        var pageClock=Clock.fixed(START.plusSeconds(1),ZoneOffset.UTC);
        var pageGuard=new AgentHrScopeAdmission(jdbc,11,q->{throw new AssertionError("当前原SAVE没有其它已交接案");},
                pageMarket,pagePin,pageSigner.getPrivate(),pageClock);
        ds.bindHrScopeAdmission(pageGuard); // 真本人签入时走现有原创建入口取得原店事实；不补造历史。
        var client=new com.bkanent.agent.authorization.LocalDraftBoundAuthorization(auth,ACTOR,SESSION,
                List.of("listing.read","marketing.draft.write.own"),Map.of("COMPANY",11L,"ORG_STORE",881L,"BROKER",82L));
        var create=(ObjectNode)json.readTree("""
                {"type":"SAVE","title":"合成原稿","body":"合成正文","listingRef":{"sourceSystem":"legacy-local","sourceId":"21"}}
                """);
        String execution=hashes.hash(hashes.json(Map.of("kind","supervised-marketing-draft-command-v1","actor",ACTOR,
                "runId",draftRun,"sessionId",SESSION,"requestId",draftRequest,"command",create)));
        String authWireId=java.util.UUID.randomUUID().toString();
        assertThat(authWireId).isNotEqualTo(draftRequest);
        try(var ignored=client.openWithVerifiedIngress(draftRun,authWireId,execution,json.writeValueAsBytes(create))){
            assertThatThrownBy(()->nativeDraft.command(ACTOR,draftRun,SESSION,java.util.UUID.randomUUID().toString(),create))
                    .isInstanceOfSatisfying(AuthzException.class,e->assertThat(e.code()).isEqualTo(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT));
            assertThatThrownBy(()->nativeDraft.command(ACTOR,draftRun,SESSION,draftRequest,create.deepCopy().put("body","与签名不符的合成正文")))
                    .isInstanceOfSatisfying(AuthzException.class,e->assertThat(e.code()).isEqualTo(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_draft_original_scope",Integer.class)).isZero();
            assertThat(nativeDraft.command(ACTOR,draftRun,SESSION,draftRequest,create).path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
        }
        assertThat(jdbc.queryForMap("SELECT original_store,original_broker,listing_id,request_id FROM agent_hr_draft_original_scope"))
                .containsEntry("ORIGINAL_STORE",881L).containsEntry("ORIGINAL_BROKER",82L).containsEntry("LISTING_ID",21L)
                .containsEntry("REQUEST_ID",draftRequest);
        var root=new com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),11,42,43,HASH);
        var agent=new AgentHrBusinessDomain(jdbc,json,11,new Pin("fixture-market",marketing.getPublic()),new Pin("hr-auth",auth.getPublic()),Clock.fixed(START.plusSeconds(1),ZoneOffset.UTC));
        var t0=new Target(root,881,1,HASH);
        var cut=agent.observe(t0);
        assertThat(cut.unknown()).isFalse();assertThat(cut.rows()).hasSize(3);
        assertThat(cut.rows().stream().map(AgentHrBusinessDomain.Row::family)).containsExactlyInAnyOrder(Family.AGENT_WAIT_LOGIN,Family.AGENT_UNKNOWN_RESULT,Family.AGENT_RECOVERY_AND_OTHER_WORK);
        assertThat(agent.observe(new Target(root,882,1,HASH)).unknown()).isTrue();
        // 真本人签入的原SAVE恢复项：从旧真实源查询只挑原run，在同一现行锁事务逐项复核同一版本和配对。
        var localRead=new AgentHrDraftBusinessOrigin(jdbc,json,11);
        var readTx=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(database));
        readTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        var wholeDrafts=readTx.execute(st->localRead.cut(t0,START.plusSeconds(1).toEpochMilli(),false));
        var pageDraft=readTx.execute(st->localRead.cutPage(t0,START.plusSeconds(1).toEpochMilli(),Map.of(),java.util.Set.of(),List.of(draftRun)));
        assertThat(wholeDrafts.unknown()).isFalse();assertThat(pageDraft.unknown()).isFalse();
        assertThat(pageDraft.items()).containsExactlyElementsOf(wholeDrafts.items());
        assertThat(pageDraft.items()).hasSize(1);
        var missingPage=readTx.execute(st->localRead.cutPage(t0,START.plusSeconds(1).toEpochMilli(),Map.of(),java.util.Set.of(),List.of("missing-local-run")));
        assertThat(missingPage.unknown()).isTrue();assertThat(missingPage.items()).isEmpty();
        System.out.println("HR_AGENT_ACTUAL_SAVE_RUN_SELECTED_PAGE_SAME_ORIGINAL_REQUEST_AND_DRAFT_PAIR_NO_EFFECT_OK");
        assertThat(jdbc.queryForMap("SELECT actor_id,original_store,company_id FROM agent_hr_scope_admission WHERE kind='SUPERVISED_DRAFT' AND entry_id=?",draftRun))
                .containsEntry("ACTOR_ID",42L).containsEntry("ORIGINAL_STORE",881L).containsEntry("COMPANY_ID",11L);
        var proper=new AgentHrBusinessDomain(jdbc,json,11,pageMarket,pageAuth,pageClock);
        proper.bindScopedAdmission(pageGuard);proper.bindLinkedStoreSave(true);
        var save=pageDraft.items().get(0);
        var localMember=new com.bkanent.common.authz.HrHandoffLocalSourceIndex.Member(Family.AGENT_RECOVERY_AND_OTHER_WORK,save.item(),null,
                "STORE_SAVE_RUN",List.of(save.run(),save.request()));
        var currentPage=new com.bkanent.common.authz.HrHandoffLocalSourceIndex.Page(Family.AGENT_RECOVERY_AND_OTHER_WORK,save.join(),0,1,
                pageClock.instant().getEpochSecond(),List.of(localMember));
        readTx.executeWithoutResult(st->proper.validateSnapshotPage(t0,currentPage));
        assertThatThrownBy(()->readTx.executeWithoutResult(st->proper.validateSnapshotPage(new Target(root,882,1,HASH),currentPage))).isInstanceOf(AuthzException.class);
        var wrongMember=new com.bkanent.common.authz.HrHandoffLocalSourceIndex.Member(Family.AGENT_RECOVERY_AND_OTHER_WORK,save.item(),null,"STORE_SAVE_RUN",List.of(save.run(),"other-request"));
        var wrongLocalPage=new com.bkanent.common.authz.HrHandoffLocalSourceIndex.Page(Family.AGENT_RECOVERY_AND_OTHER_WORK,save.join(),0,1,
                pageClock.instant().getEpochSecond(),List.of(wrongMember));
        assertThatThrownBy(()->readTx.executeWithoutResult(st->proper.validateSnapshotPage(t0,wrongLocalPage))).isInstanceOf(AuthzException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_state",Integer.class)).isZero();
        System.out.println("HR_AGENT_REAL_SCOPED_SAVE_PAGE_CURRENT_ORIGINAL_STORE_AND_SOURCE_REQUEST_NO_PARENT_OK");
        var oldDraft=jdbc.queryForList("SELECT * FROM agent_supervised_draft_command");
        var oldPublication=jdbc.queryForList("SELECT * FROM agent_supervised_publication_command ORDER BY run_id,request_id");
        long now=START.plusSeconds(1).getEpochSecond();
        var sourceDigest=cut.source(t0);
        var lines=new java.util.ArrayList<String>();lines.add("HR_CASE_SET_V1:"+HrHandoffCompletionEvidence.caseKey(root,881));
        lines.add("AGENT:"+sourceDigest);for(var f:Family.values())if(f.domain()==Domain.AGENT)lines.addAll(cut.familyLines(f,t0));
        String manifest=String.join("\n",lines);var t=new Target(root,881,1,HrHandoffCompletionEvidence.digest(manifest));
        var a=hrTestSeal(Action.RECIPIENT_ACCEPT,t,java.util.UUID.randomUUID(),43,83,t.manifestDigest(),auth.getPrivate());
        var b=hrTestSeal(Action.INDEPENDENT_REVIEW,t,java.util.UUID.randomUUID(),107,83,hrActionDigest(t,a),auth.getPrivate());
        String approved=hrActionDigest(t,b);
        var agentKey=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var agentPin=new Pin("source-agent-real-provider",agentKey.getPublic());
        var channel=AgentHrExecutionConfiguration.provider(agent,new Pin("fixture-market",marketing.getPublic()),agentPin,agentKey.getPrivate(),Clock.fixed(START.plusSeconds(1),ZoneOffset.UTC),false);
        java.util.function.Function<com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Order,com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Order> sign=o->new com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Order(
                o.effect(),o.target(),o.manifest(),o.approved(),o.source(),o.nonce(),o.issued(),o.expires(),o.signer(),o.accept(),o.review(),
                o.activation(),o.prepares(),com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(
                       com.bkanent.common.security.ServiceIdentityCrypto.sign(o.purpose(),com.bkanent.common.authz.AuthzContract.ALGORITHM,o.bytes(),marketing.getPrivate())));
        var prepare=sign.apply(new com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Order(Effect.PREPARED_NO_EFFECT,t,manifest,approved,sourceDigest,
                java.util.UUID.randomUUID(),now,now+8,"fixture-market",a,b,null,Map.of(),null));
        jdbc.update("INSERT INTO agent_async_task VALUES (?)",ACTOR);
        assertThat(agent.observe(t).unknown()).isTrue();
        assertThatThrownBy(()->channel.apply(prepare)).isInstanceOf(AuthzException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_state",Integer.class)).isZero();
        jdbc.update("DELETE FROM agent_async_task WHERE user_id=?",ACTOR); // 撤除本用例刚插入的合成负例。
        var prepareReceipt=channel.apply(prepare);
        prepareReceipt.verify(Domain.AGENT,Effect.PREPARED_NO_EFFECT,t,approved,sourceDigest,prepare.nonce(),agentPin,START.plusSeconds(1));
        var prepared=prepareReceipt.receiptId();assertThat(channel.apply(prepare).receiptId()).isEqualTo(prepared);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_state WHERE effect_receipt IS NULL",Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_items",Integer.class)).isEqualTo(3);
        nativeDraft.bindHrBusinessReservation(agent);lane.bindHrBusinessReservation(agent);
        assertThatThrownBy(()->command(loginRun,"no-channel-resume",decision("CHECK_LOGIN",oldLogin.get()),ACTOR,DEPARTMENT,List.of(PUBLICATION_PUBLISH)))
                .isInstanceOf(AuthzException.class);
        var resume=json.createObjectNode().put("type","RECOVER");
        String re=hashes.hash(hashes.json(Map.of("kind","supervised-marketing-draft-command-v1","actor",ACTOR,
                "runId",draftRun,"sessionId",SESSION,"requestId",draftRequest,"command",resume)));
        try(var ignored=client.open(draftRun,draftRequest,re)){
            assertThatThrownBy(()->nativeDraft.command(ACTOR,draftRun,SESSION,draftRequest,resume)).isInstanceOf(AuthzException.class);
        }
        var activatePrepared=Map.of(Domain.CUSTOMER,"e".repeat(64),Domain.LISTING,"d".repeat(64),
                Domain.MARKETING,"f".repeat(64),Domain.AGENT,prepared);
        String fence=HrHandoffCompletionEvidence.digest(approved+"\n"+String.join("\n",java.util.Arrays.stream(Domain.values()).map(activatePrepared::get).toList()));
        var ia=java.util.UUID.nameUUIDFromBytes(("activate:"+t.binding()+":"+b.request()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var act=hrTestSeal(Action.ACTIVATE,t,ia,107,83,fence,auth.getPrivate());
        var commit=sign.apply(new com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Order(Effect.EFFECTIVE,t,manifest,approved,sourceDigest,
                java.util.UUID.randomUUID(),now,now+8,"fixture-market",a,b,act,activatePrepared,null));
        long originalDeadline=cut.rows().stream().filter(r->r.login()!=null).findFirst().orElseThrow().login();
        var later=Clock.fixed(java.time.Instant.ofEpochMilli(originalDeadline).plusSeconds(1),ZoneOffset.UTC);
        var restarted=new AgentHrBusinessDomain(jdbc,json,11,new Pin("fixture-market",marketing.getPublic()),
                new Pin("hr-auth",auth.getPublic()),later);
        var recovery=AgentHrExecutionConfiguration.provider(restarted,new Pin("fixture-market",marketing.getPublic()),
                agentPin,agentKey.getPrivate(),later,false);
        assertThat(restarted.observe(t).unknown()).isTrue(); // 过期绝不再签新盘点/确认/续窗口。
        assertThatThrownBy(()->recovery.apply(commit)).isInstanceOf(AuthzException.class); // 旧服务命令不能重放。
        long issued=later.instant().getEpochSecond();
        var resumed=sign.apply(new com.bkanent.common.authz.HrHandoffAgentExecutionRpc.Order(Effect.EFFECTIVE,t,manifest,approved,sourceDigest,
                java.util.UUID.randomUUID(),issued,issued+8,"fixture-market",a,b,act,activatePrepared,null));
        jdbc.update("INSERT INTO agent_async_task VALUES (?)",ACTOR);
        assertThatThrownBy(()->recovery.apply(resumed)).isInstanceOf(AuthzException.class); // 实际范围不同仍拒。
        assertThat(jdbc.queryForObject("SELECT effect_receipt FROM agent_hr_business_domain_state",String.class)).isNull();
        jdbc.update("DELETE FROM agent_async_task WHERE user_id=?",ACTOR);
        var commitReceipt=recovery.apply(resumed);
        commitReceipt.verify(Domain.AGENT,Effect.EFFECTIVE,t,approved,sourceDigest,resumed.nonce(),agentPin,later.instant());
        assertThat(jdbc.queryForObject("""
            SELECT login_deadline_ms FROM agent_hr_business_domain_items WHERE family='AGENT_WAIT_LOGIN'
            """,Long.class)).isEqualTo(originalDeadline);
        assertThat(recovery.apply(resumed).receiptId()).isEqualTo(commitReceipt.receiptId());
        System.out.println("HR_AGENT_RECOVERY_REUSES_COMMITTED_AUTH_AND_NATIVE_PREPARED_VERSION_WITHOUT_REVIVING_LOGIN_WINDOW_OK");
        String receipt=commitReceipt.receiptId();assertThat(channel.apply(commit).receiptId()).isEqualTo(receipt);
        assertThat(jdbc.queryForObject("SELECT effect_receipt FROM agent_hr_business_domain_state",String.class)).isEqualTo(receipt);
        assertThat(jdbc.queryForList("SELECT * FROM agent_supervised_draft_command")).isEqualTo(oldDraft);
        assertThat(jdbc.queryForList("SELECT * FROM agent_supervised_publication_command ORDER BY run_id,request_id")).isEqualTo(oldPublication);
        verify(transport,times(4)).exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any());
        verify(transport,times(3)).exchange(anyString(),anyString(),anyString(),eq(SESSION),any());
        System.out.println("HR_AGENT_THREE_LOCAL_REAL_COORDINATOR_ORIGINS_PREPARE_EFFECT_LEGACY_UNKNOWN_ZERO_RESUMES");
    }

    private static String hrActionDigest(Target t,UserSeal s) {
        return HrHandoffCompletionEvidence.digest(s.action().name()+"\n"+t.binding()+"\n"+s.actor()+"\n"+s.request()+"\n"+s.previousStep());
    }
    private static UserSeal pageTestSeal(Action a,Target t,java.util.UUID request,long actor,long broker,String previous,String id,java.security.PrivateKey key) {
        long now=START.getEpochSecond();
        var u=new UserSeal(a,t.binding(),request,actor,broker,HASH,previous,now,now+8,id,null);
        return new UserSeal(a,t.binding(),request,actor,broker,HASH,previous,now,now+8,id,hrSignature(
                "bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(a),u.bytes(),key));
    }
    private static UserSeal hrTestSeal(Action a,Target t,java.util.UUID request,long actor,long broker,String previous,java.security.PrivateKey key) {
        long now=START.getEpochSecond();
        var u=new UserSeal(a,t.binding(),request,actor,broker,HASH,previous,now,now+8,"hr-auth",null);
        return new UserSeal(a,t.binding(),request,actor,broker,HASH,previous,now,now+8,"hr-auth",hrSignature(
                "bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(a),u.bytes(),key));
    }
    private static String hrSignature(String purpose,byte[] bytes,java.security.PrivateKey key) {
        return com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                purpose,com.bkanent.common.authz.AuthzContract.ALGORITHM,bytes,key));
    }

    @Test
    void explicitPublishKeepsOriginalOriginAndUnknownReceiptWithoutBackfillingLegacy() throws Exception {
        var jdbc=new JdbcTemplate(database);
        when(transport.exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any())).thenAnswer(call -> {
            JsonNode wire=call.getArgument(4);
            if ("REQUEST".equals(wire.path("kind").textValue())) return waitResult(wire,"original-click",false,plan(DEPARTMENT));
            return receipt(wire,"OUTCOME_UNKNOWN");
        });
        var prepared=command("prepare-1",prepare());
        var click=decision("PUBLISH",prepared);
        var published=command("click-1",click);
        assertThat(published.path("status").textValue()).isEqualTo("OUTCOME_UNKNOWN");
        var command=store.command(RUN,"click-1");
        assertThat(jdbc.queryForMap("SELECT company_id,department_id,actor_id,operation,outbound_hash,wait_message_id,"
                +"content_revision,plan_id,plan_version,snapshot_hash FROM agent_supervised_publication_click_origin"))
                .containsEntry("COMPANY_ID",11L).containsEntry("DEPARTMENT_ID",DEPARTMENT).containsEntry("ACTOR_ID",ACTOR)
                .containsEntry("OPERATION",PUBLICATION_PUBLISH).containsEntry("OUTBOUND_HASH",hashes.hash(command.outbound().toString()))
                .containsEntry("WAIT_MESSAGE_ID",command.outbound().path("inReplyTo").textValue())
                .containsEntry("CONTENT_REVISION",3L).containsEntry("PLAN_ID","plan-1").containsEntry("PLAN_VERSION",1L)
                .containsEntry("SNAPSHOT_HASH",HASH);
        assertThat(command("click-1",click)).isEqualTo(published);
        jdbc.update("DELETE FROM agent_supervised_publication_click_origin");
        assertThat(command("click-1",click)).isEqualTo(published);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_publication_click_origin",Integer.class)).isZero();
        verify(transport,times(2)).exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any());
    }

    @Test
    void failedPublishOriginLeavesNoClickAndNeverCallsSender() throws Exception {
        var jdbc=new JdbcTemplate(database);
        jdbc.execute("ALTER TABLE agent_supervised_publication_click_origin ADD CHECK(company_id<>11)");
        when(transport.exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any()))
                .thenAnswer(call->waitResult(call.getArgument(4),"original-click",false,plan(DEPARTMENT)));
        var prepared=command("prepare-1",prepare());
        assertThatThrownBy(()->command("click-1",decision("PUBLISH",prepared)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(store.command(RUN,"click-1")).isNull();
        assertThat(store.find(RUN,ACTOR,DEPARTMENT,false).activeRequest()).isNull();
        verify(transport,times(1)).exchangePublication(eq(DEPARTMENT),anyString(),anyString(),eq(SESSION),any());
    }

    @AfterEach
    void cleanup() { if (database != null) database.shutdown(); }

    @Test
    void prepareKeepsOriginalAdmissionAndSavedPlanWithoutBackfillingLegacyReplay() throws Exception {
        var jdbc = new JdbcTemplate(database);
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "original", false, plan(DEPARTMENT)));
        var prepared = command("prepare-1", prepare());
        var original = store.command(RUN, "prepare-1");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_publication_command WHERE run_id=?"
                + " AND request_id=? AND prepare_company_id=11 AND prepare_department_id=? AND prepare_actor_id=?"
                + " AND prepare_operation=? AND prepare_outbound_hash=?",
                Integer.class, RUN, "prepare-1", DEPARTMENT, ACTOR, PUBLICATION_PREPARE,
                hashes.hash(original.outbound().toString()))).isEqualTo(1);
        assertThat(original.outbound().at("/payload/approvedDraft/revision").longValue()).isEqualTo(3L);
        assertThat(original.response()).isNotNull();
        lane = restart(START);
        assertThat(command("prepare-1", prepare())).isEqualTo(prepared);
        jdbc.update("UPDATE agent_supervised_publication_command SET prepare_company_id=NULL,prepare_department_id=NULL,"
                + "prepare_actor_id=NULL,prepare_operation=NULL,prepare_outbound_hash=NULL");
        assertThat(command("prepare-1", prepare())).isEqualTo(prepared);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_publication_command"
                + " WHERE prepare_company_id IS NOT NULL", Integer.class)).isZero();
    }

    @Test
    void nativePreparePersistsOriginalAdmissionAndPlan() throws Exception {
        String port = System.getenv("BK_PREPARE_ORIGIN_MYSQL_PORT");
        org.junit.jupiter.api.Assumptions.assumeTrue(port != null);
        assertThat(port).matches("[0-9]{1,5}");
        var nativeSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:" + port + "/bk_agent?sslMode=DISABLED&allowPublicKeyRetrieval=true",
                "bk_prepare_origin_probe", System.getenv("BK_PREPARE_ORIGIN_MYSQL_SECRET"));
        var jdbc = new JdbcTemplate(nativeSource);
        assertThat(jdbc.queryForObject("SELECT nonce FROM bk_prepare_origin_fixture", String.class))
                .isEqualTo(System.getenv("BK_PREPARE_ORIGIN_FIXTURE"));
        store = new SupervisedPublicationStore(jdbc, json, new DataSourceTransactionManager(nativeSource));
        hashes = new OrchestrationStore(jdbc, json);
        lane = restart(START);
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "native", false, plan(DEPARTMENT)));
        var prepared = command("prepare-1", prepare());
        assertThat(prepared.path("status").asText()).isEqualTo("WAITING_CONFIRMATION");
        var original = store.command(RUN, "prepare-1");
        assertThat(jdbc.queryForObject("SELECT prepare_outbound_hash FROM agent_supervised_publication_command"
                + " WHERE run_id=? AND request_id=?", String.class, RUN, "prepare-1"))
                .isEqualTo(hashes.hash(original.outbound().toString()));
        lane = restart(START);
        assertThat(command("prepare-1", prepare())).isEqualTo(prepared);
        verify(transport, times(1)).exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any());
    }

    @Test
    void prepareRollsBackWorkflowAndCommandIfAdmissionCannotBeSaved() {
        var jdbc = new JdbcTemplate(database);
        jdbc.execute("ALTER TABLE agent_supervised_publication_command ADD CONSTRAINT fixture_origin_failure"
                + " CHECK (prepare_company_id IS NULL)");
        assertThatThrownBy(() -> command("prepare-1", prepare())).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_publication_workflow", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_publication_command", Integer.class)).isZero();
    }

    @Test
    void persistsFrozenPlanAndRequiresFreshOriginalActorClickAfterLogin() throws Exception {
        List<String> sent = new ArrayList<>();
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any())).thenAnswer(invocation -> {
            JsonNode outbound = invocation.getArgument(4);
            String action = outbound.at("/payload/decision").asText("PREPARE");
            sent.add(action);
            assertThat(invocation.getArgument(1, String.class)).isEqualTo("PREPARE".equals(action) ? PUBLICATION_PREPARE : PUBLICATION_PUBLISH);
            if (!"PREPARE".equals(action)) assertThat(outbound.at("/payload/agentTaskId").textValue())
                    .isEqualTo(store.command(RUN, "prepare-1").outbound().path("messageId").textValue());
            return switch (sent.size()) {
                case 1 -> waitResult(outbound, "initial", false, plan(DEPARTMENT));
                case 2 -> waitResult(outbound, "qr", true, plan(DEPARTMENT));
                case 3 -> waitResult(outbound, "second", false, plan(DEPARTMENT));
                case 4 -> receipt(outbound, "SUCCEEDED");
                default -> throw new AssertionError("unexpected exchange");
            };
        });

        var prepared = command("prepare-1", prepare());
        assertThat(prepared.path("status").asText()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(prepared.at("/plan/approvedDraft/draft/body").asText()).isEqualTo("Frozen copy");
        assertThat(prepared.has("receipt")).isFalse();
        lane = restart(START.plusSeconds(1));
        assertThat(read(ACTOR, DEPARTMENT)).isEqualTo(prepared);
        assertThat(sent).containsExactly("PREPARE");

        var first = decision("PUBLISH", prepared);
        assertThatThrownBy(() -> command("foreign-actor", first, "43", DEPARTMENT, List.of(PUBLICATION_PUBLISH)))
                .hasMessage("PUBLICATION_NOT_FOUND");
        assertThatThrownBy(() -> command("foreign-department", first, ACTOR, 18, List.of(PUBLICATION_PUBLISH)))
                .hasMessage("PUBLICATION_NOT_FOUND");
        assertThatThrownBy(() -> command("admin-only", first, ACTOR, DEPARTMENT, List.of("marketing.campaign.publish.manage")))
                .isInstanceOf(AuthzException.class);
        assertThat(read("43", DEPARTMENT)).isNull();
        assertThat(read(ACTOR, 18)).isNull();

        var waitingLogin = command("first-click", first);
        assertThat(waitingLogin.path("status").asText()).isEqualTo("WAITING_LOGIN");
        assertThat(waitingLogin.at("/login/qrRef").asText()).isEqualTo("short-lived-qr");
        assertThatThrownBy(() -> command("stale-click", first)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
        assertThatThrownBy(() -> command("bad-login", decision("PUBLISH", waitingLogin)))
                .hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
        lane = restart(START.plusSeconds(2));
        var afterLogin = command("checked", decision("CHECK_LOGIN", waitingLogin));
        assertThat(afterLogin.path("status").asText()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(afterLogin.has("login")).isFalse();
        assertThat(afterLogin.has("receipt")).isFalse();
        assertThat(afterLogin.path("plan")).isEqualTo(prepared.path("plan"));
        assertThat(afterLogin.at("/approval/approvalId")).isNotEqualTo(prepared.at("/approval/approvalId"));
        assertThat(command("first-click", first).path("status").asText()).isEqualTo("COMMAND_RECORDED");
        assertThat(sent).containsExactly("PREPARE", "PUBLISH", "CHECK_LOGIN");
        assertThatThrownBy(() -> command("old-after-login", first)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");

        var second = decision("PUBLISH", afterLogin);
        var complete = command("second-click", second);
        assertThat(complete.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(complete.at("/receipt/attemptId").asText()).isEqualTo("attempt-1");
        assertThat(command("second-click", second)).isEqualTo(complete);
        assertThatThrownBy(() -> command("third-click", second)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
        assertThat(sent).containsExactly("PREPARE", "PUBLISH", "CHECK_LOGIN", "PUBLISH");
    }

    @Test
    void blocksExpiredPlanAndNeverAcceptsPublicationReceiptFromLoginCheck() throws Exception {
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "initial", false, plan(DEPARTMENT)))
                .thenAnswer(call -> waitResult(call.getArgument(4), "qr", true, plan(DEPARTMENT)))
                .thenAnswer(call -> receipt(call.getArgument(4), "SUCCEEDED"));
        var prepared = command("prepare-1", prepare());
        var first = decision("PUBLISH", prepared);
        lane = restart(START.plusSeconds(120));
        assertThat(read(ACTOR, DEPARTMENT).path("status").asText()).isEqualTo("APPROVAL_EXPIRED");
        assertThatThrownBy(() -> command("expired-click", first)).hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
        verify(transport, times(1)).exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any());

        lane = restart(START.plusSeconds(1));
        var qr = command("first-click", first);
        var check = decision("CHECK_LOGIN", qr);
        assertThatThrownBy(() -> command("checked", check)).hasMessage("PUBLICATION_RESULT_INVALID");
        assertThat(read(ACTOR, DEPARTMENT).path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
        assertThat(read(ACTOR, DEPARTMENT).has("receipt")).isFalse();
    }

    @Test
    void retriesOnlyTheSameStoredMessageAndKeepsUnknownDistinctFromSuccess() throws Exception {
        List<JsonNode> resumes = new ArrayList<>();
        List<String> physical = new ArrayList<>();
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any())).thenAnswer(call -> {
            JsonNode outbound = call.getArgument(4);
            if ("REQUEST".equals(outbound.path("kind").asText())) return waitResult(outbound, "initial", false, plan(DEPARTMENT));
            resumes.add(outbound);
            physical.add(call.getArgument(2));
            if (resumes.size() == 1) throw new SupervisedWorkflowTransport.TransportException();
            return receipt(outbound, "OUTCOME_UNKNOWN");
        });
        var prepared = command("prepare-1", prepare());
        var click = decision("PUBLISH", prepared);
        assertThatThrownBy(() -> command("click-1", click)).isInstanceOf(SupervisedWorkflowTransport.TransportException.class);
        lane = restart(START.plusSeconds(121));
        assertThat(read(ACTOR, DEPARTMENT).path("recoveryRequestId").asText()).isEqualTo("click-1");
        assertThatThrownBy(() -> command("click-2", click)).hasMessage("PUBLICATION_COMMAND_BUSY");
        assertThatThrownBy(() -> command("click-1", click.deepCopy().put("approvalId", "other")))
                .hasMessage("PUBLICATION_REQUEST_CONFLICT");
        assertThat(command("click-1", click).path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(resumes).hasSize(2);
        assertThat(resumes.get(1)).isEqualTo(resumes.get(0));
        assertThat(physical).doesNotHaveDuplicates();
    }

    @Test
    void rejectsCrossDepartmentAndDriftedWaitsBeforeShowingFrozenData() throws Exception {
        when(transport.exchangePublication(eq(DEPARTMENT), anyString(), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "foreign", false, plan(99)))
                .thenAnswer(call -> waitResult(call.getArgument(4), "initial", false, plan(DEPARTMENT)))
                .thenAnswer(call -> waitResult(call.getArgument(4), "qr", true, plan(DEPARTMENT)))
                .thenAnswer(call -> {
                    var changed = plan(DEPARTMENT);
                    ((ObjectNode) changed.at("/approvedDraft/draft")).put("body", "Drifted text");
                    return waitResult(call.getArgument(4), "second", false, changed);
                })
                .thenAnswer(call -> waitResult(call.getArgument(4), "initial", false, plan(DEPARTMENT)));
        assertThatThrownBy(() -> command("prepare-1", prepare())).hasMessage("PUBLICATION_RESULT_INVALID");
        assertThat(read(ACTOR, DEPARTMENT).has("plan")).isFalse();
        var prepared = command("prepare-1", prepare());
        var qr = command("first-click", decision("PUBLISH", prepared));
        var check = decision("CHECK_LOGIN", qr);
        assertThatThrownBy(() -> command("checked", check)).hasMessage("PUBLICATION_RESULT_INVALID");
        // Even a correlated reply with unchanged display data must not resurrect the first challenge.
        assertThatThrownBy(() -> command("checked", check)).hasMessage("PUBLICATION_RESULT_INVALID");
        assertThat(read(ACTOR, DEPARTMENT).has("approval")).isFalse();
    }

    @Test
    void followUpPrepareBindsAndForwardsTheLocatorButRequiresTheExactNewDraftAndOwnDepartment() throws Exception {
        var input = prepare().put("followUpTaskId", "marketing:original-task.1");
        var expectedDraft = ((ObjectNode) input.path("approvedDraft")).put("revision", 4).put("contentHash", "b".repeat(64));
        var tampered = input.deepCopy().put("followUpTaskId", "another-original-task");
        var signed = mock(ExecutionBinding.class);
        when(signed.executionHash()).thenReturn(AgentExecutionBindingCoordinator.publicationExecutionHash(hashes, ACTOR,
                DEPARTMENT, RUN, SESSION, "follow-up", input));
        try (var ignored = AgentAuthorizationScope.open(entry(RUN, ACTOR, DEPARTMENT, List.of(PUBLICATION_PREPARE), signed))) {
            assertThatThrownBy(() -> lane.command(ACTOR, DEPARTMENT, RUN, SESSION, "follow-up", tampered))
                    .isInstanceOfSatisfying(AuthzException.class,
                            error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT));
        }
        verifyNoInteractions(transport);

        var correctPlan = plan(DEPARTMENT);
        ((ObjectNode) correctPlan.at("/approvedDraft/draft")).set("ref", expectedDraft);
        var foreignPlan = correctPlan.deepCopy();
        ((ObjectNode) foreignPlan.path("target")).put("departmentId", "99");
        var wrongHashPlan = correctPlan.deepCopy();
        ((ObjectNode) wrongHashPlan.at("/approvedDraft/draft/ref")).put("contentHash", HASH);
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PREPARE), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "old-draft", false, plan(DEPARTMENT)))
                .thenAnswer(call -> waitResult(call.getArgument(4), "other-hash", false, wrongHashPlan))
                .thenAnswer(call -> waitResult(call.getArgument(4), "foreign", false, foreignPlan))
                .thenAnswer(call -> waitResult(call.getArgument(4), "new-draft", false, correctPlan));

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> command("follow-up", input)).hasMessage("PUBLICATION_RESULT_INVALID");
            var view = read(ACTOR, DEPARTMENT);
            assertThat(view.path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
            assertThat(view.has("plan") || view.has("approval")).isFalse();
        }
        assertThatThrownBy(() -> command("follow-up", tampered)).hasMessage("PUBLICATION_REQUEST_CONFLICT");
        var prepared = command("follow-up", input);
        assertThat(prepared.path("status").asText()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(prepared.at("/plan/approvedDraft/draft/ref")).isEqualTo(expectedDraft);
        assertThat(prepared.has("followUpTaskId")).isFalse();
        assertThat(command("follow-up", input)).isEqualTo(prepared);

        var requests = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
        verify(transport, times(4)).exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PREPARE), anyString(), eq(SESSION), requests.capture());
        var first = requests.getValue();
        assertThat(first.path("kind").textValue()).isEqualTo("REQUEST");
        assertThat(first.path("action").textValue()).isEqualTo(PUBLICATION);
        assertThat(first.path("payload")).isEqualTo(input.deepCopy().without("type"));
        assertThat(requests.getAllValues()).allMatch(first::equals);
    }

    @Test
    void prepareDoesNotRecoverAnInFlightRequestWithAnOldFingerprint() throws Exception {
        var input = prepare();
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PREPARE), anyString(), eq(SESSION), any()))
                .thenThrow(new SupervisedWorkflowTransport.TransportException());
        assertThatThrownBy(() -> command("prepare-1", input)).isInstanceOf(SupervisedWorkflowTransport.TransportException.class);
        var saved = store.find(RUN, ACTOR, DEPARTMENT, false);
        var state = saved.state();
        var old = new SupervisedPublicationStore.State(state.rootMessage(), "f".repeat(64), state.approvedDraft(),
                state.plan(), state.outcome(), state.approvalId(), state.expiresMs(), state.planExpiresMs(), state.lastConfirmChallenge());
        long now = START.toEpochMilli();
        store.claim(RUN, "prepare-1", "legacy-token", old, now, now);
        lane = restart(START.plusSeconds(1));

        assertThatThrownBy(() -> command("prepare-1", input)).hasMessage("CAPABILITY_VERSION_CHANGED");
        assertThat(read(ACTOR, DEPARTMENT).path("recoveryRequestId").asText()).isEqualTo("prepare-1");
        verify(transport).exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PREPARE), anyString(), eq(SESSION), any());
    }

    @Test
    void positiveVerificationCompletesOnlyANewRunAndReplaysWithoutChangingTheOriginalReceipt() throws Exception {
        String verificationRun = "verification-run";
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PREPARE), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> waitResult(call.getArgument(4), "initial", false, plan(DEPARTMENT)));
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PUBLISH), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> receipt(call.getArgument(4), "OUTCOME_UNKNOWN"));
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_MANAGE), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> {
                    JsonNode message = call.getArgument(4);
                    assertThat(message.path("kind").asText()).isEqualTo("REQUEST");
                    assertThat(message.path("action").asText()).isEqualTo(PUBLICATION_VERIFY);
                    assertThat(message.path("workflowId").asText()).isEqualTo(verificationRun);
                    assertThat(message.path("payload")).isEqualTo(verificationCommand("MANAGER_MARK_PUBLISHED").without("type"));
                    return verification(message);
                });
        var prepared = command("prepare-1", prepare());
        var original = command("publish-1", decision("PUBLISH", prepared));
        assertThat(original.path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
        var savedReceipt = store.command(RUN, "publish-1").response();
        var verify = verificationCommand("MANAGER_MARK_PUBLISHED");
        assertThatThrownBy(() -> command("same-run", verify, ACTOR, DEPARTMENT, List.of(PUBLICATION_MANAGE)))
                .hasMessage("PUBLICATION_ALREADY_PREPARED");
        assertThatThrownBy(() -> command(verificationRun, "verify-1", verify, ACTOR, DEPARTMENT, List.of(PUBLICATION_PUBLISH)))
                .isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> command(verificationRun, "verify-1", verify, ACTOR, DEPARTMENT, List.of(PUBLICATION_PUBLISH, PUBLICATION_MANAGE)))
                .isInstanceOf(AuthzException.class);

        var result = command(verificationRun, "verify-1", verify, ACTOR, DEPARTMENT, List.of(PUBLICATION_MANAGE));
        assertThat(result.path("status").asText()).isEqualTo("PUBLISHED_VERIFIED");
        assertThat(result.at("/verification/decision").asText()).isEqualTo("PUBLISHED");
        assertThat(result.at("/verification/previousStatus").asText()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(result.at("/verification/externalPublishId").asText()).isEqualTo("post-._1");
        assertThat(result.has("receipt") || result.has("correction") || result.has("approval")).isFalse();
        lane = restart(START.plusSeconds(1));
        assertThat(read(verificationRun, ACTOR, DEPARTMENT)).isEqualTo(result);
        assertThat(command(verificationRun, "verify-1", verify, ACTOR, DEPARTMENT, List.of(PUBLICATION_MANAGE))).isEqualTo(result);
        assertThatThrownBy(() -> command(verificationRun, "verify-1", verify.deepCopy().put("externalPublishId", "another-post"),
                ACTOR, DEPARTMENT, List.of(PUBLICATION_MANAGE))).hasMessage("PUBLICATION_REQUEST_CONFLICT");
        assertThat(read(ACTOR, DEPARTMENT)).isEqualTo(original);
        assertThat(store.command(RUN, "publish-1").response()).isEqualTo(savedReceipt);
        verify(transport).exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_MANAGE), anyString(), eq(SESSION), any());
    }

    @Test
    void positiveVerificationRejectsMismatchedEvidenceAndRecoversOnlyTheExactRequest() throws Exception {
        List<JsonNode> sent = new ArrayList<>();
        when(transport.exchangePublication(eq(DEPARTMENT), eq(PUBLICATION_PUBLISH), anyString(), eq(SESSION), any()))
                .thenAnswer(call -> {
                    JsonNode outbound = call.getArgument(4);
                    sent.add(outbound);
                    var result = verification(outbound);
                    var payload = (ObjectNode) result.path("payload");
                    switch (sent.size()) {
                        case 1 -> payload.put("externalPublishId", "other-post");
                        case 2 -> payload.put("operatorUserId", "43");
                        case 3 -> payload.put("attemptId", "other-attempt");
                        case 4 -> payload.put("attemptVersion", 2);
                        case 5 -> payload.put("reason", "Changed evidence");
                    }
                    return result;
                });
        var verify = verificationCommand("MARK_PUBLISHED");
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> command("verify-1", verify)).hasMessage("PUBLICATION_RESULT_INVALID");
            assertThat(read(ACTOR, DEPARTMENT).path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
            assertThat(read(ACTOR, DEPARTMENT).has("verification")).isFalse();
        }
        assertThatThrownBy(() -> command("verify-2", verify)).hasMessage("PUBLICATION_COMMAND_BUSY");
        assertThat(command("verify-1", verify).path("status").asText()).isEqualTo("PUBLISHED_VERIFIED");
        assertThat(sent).hasSize(6).allMatch(sent.get(0)::equals);
    }

    private ObjectNode verificationCommand(String type) {
        return json.createObjectNode().put("type", type).put("attemptId", "attempt-1").put("expectedAttemptVersion", 1)
                .put("reason", "Saw original post").put("externalPublishId", "post-._1");
    }

    private ObjectNode verification(JsonNode outbound) throws Exception {
        var result = response(outbound, "verified").put("workflowId", outbound.path("workflowId").asText())
                .put("action", PUBLICATION_VERIFY).put("status", "SUCCEEDED");
        result.putObject("payload").put("verificationId", "verification-1").put("attemptId", "attempt-1").put("attemptVersion", 1)
                .put("previousStatus", "OUTCOME_UNKNOWN").put("decision", "PUBLISHED").put("reason", "Saw original post")
                .put("operatorUserId", ACTOR).put("recordedAt", START.toString()).put("externalPublishId", "post-._1")
                .set("plan", plan(DEPARTMENT).path("ref"));
        return result;
    }

    private SupervisedPublicationCoordinator restart(Instant now) {
        return new SupervisedPublicationCoordinator(store, hashes, json, transport, Clock.fixed(now, ZoneOffset.UTC));
    }

    private JsonNode command(String request, ObjectNode input) throws Exception {
        return command(request, input, ACTOR, DEPARTMENT, List.of("PREPARE".equals(input.path("type").asText())
                ? PUBLICATION_PREPARE : PUBLICATION_PUBLISH));
    }

    private JsonNode command(String request, ObjectNode input, String actor, long department, List<String> operations) throws Exception {
        return command(RUN, request, input, actor, department, operations);
    }

    private JsonNode command(String run, String request, ObjectNode input, String actor, long department, List<String> operations) throws Exception {
        var binding = mock(ExecutionBinding.class);
        when(binding.executionHash()).thenReturn(AgentExecutionBindingCoordinator.publicationExecutionHash(hashes, actor,
                department, run, SESSION, request, input));
        try (var ignored = AgentAuthorizationScope.open(entry(run, actor, department, operations, binding))) {
            return lane.command(actor, department, run, SESSION, request, input);
        }
    }

    private JsonNode read(String actor, long department) throws Exception {
        return read(RUN, actor, department);
    }

    private JsonNode read(String run, String actor, long department) throws Exception {
        try (var ignored = AgentAuthorizationScope.open(entry(run, actor, department, List.of(PUBLICATION_READ), null))) {
            return lane.get(actor, department, run);
        }
    }

    private AgentAuthorizationScope.Entry entry(String run, String actor, long department, List<String> operations, ExecutionBinding binding) {
        var entry = mock(AgentAuthorizationScope.Entry.class);
        var context = mock(AuthorizationContext.class);
        var session = mock(AuthorizationSession.class);
        when(entry.session()).thenReturn(session);
        when(entry.requireActor(any())).thenReturn(actor);
        when(entry.executionBinding()).thenReturn(binding);
        when(session.context()).thenReturn(context);
        when(context.departmentId()).thenReturn(department);
        when(context.companyId()).thenReturn(11L);
        when(context.runId()).thenReturn(run);
        when(context.sessionId()).thenReturn(SESSION);
        when(context.allowedOperations()).thenReturn(operations);
        return entry;
    }

    private ObjectNode prepare() {
        var input = json.createObjectNode().put("type", "PREPARE").put("platform", "XIAOHONGSHU");
        input.putObject("approvedDraft").put("contentId", "draft-other-owner").put("revision", 3).put("contentHash", HASH);
        return input;
    }

    private ObjectNode decision(String type, JsonNode view) {
        var input = json.createObjectNode().put("type", type).put("approvalId", view.at("/approval/approvalId").textValue());
        input.set("subject", view.at("/approval/subject"));
        return input;
    }

    private ObjectNode plan(long department) throws Exception {
        return (ObjectNode) json.readTree("""
                {"ref":{"planId":"plan-1","planVersion":1,"snapshotHash":"%1$s"},
                 "target":{"platform":"XIAOHONGSHU","departmentId":"%2$d","accountId":"pinned-account","accountDisplayName":"Department account"},
                 "approvedDraft":{"approvalId":"draft-review","approvedAt":"2026-12-04T08:30:00Z","draft":{
                   "ref":{"contentId":"draft-other-owner","revision":3,"contentHash":"%1$s"},
                   "title":"Title","body":"Frozen copy","assetRefs":[],"assetHash":"%1$s",
                   "listingSnapshot":{"listingRef":{"sourceSystem":"legacy-local","sourceId":"21"},
                     "sourceRevision":"8","contentHash":"%1$s","status":"ON_SALE", "askingPrice":{"amount":"1990000.25","currency":"CNY"},
                     "observedAt":"2026-12-04T08:29:00Z"}}}}
                """.formatted(HASH, department));
    }

    private ObjectNode waitResult(JsonNode outbound, String phase, boolean login, ObjectNode plan) {
        var result = response(outbound, phase).put("status", "WAITING_HUMAN");
        var payload = result.putObject("payload").put("challengeId", "challenge-" + phase)
                .put("humanAction", login ? "marketing.restore-channel-login" : "marketing.confirm-publish")
                .put("expiresAt", START.plusSeconds(120).toString());
        payload.putArray("allowedDecisions").add(login ? "CHECK_LOGIN" : "PUBLISH");
        payload.putObject("subject").put("resourceType", "marketing-publication").put("resourceId", "plan-1").put("revision", "1");
        if (login) {
            var view = payload.putObject("view").put("qrRef", "short-lived-qr").put("expiresAt", START.plusSeconds(90).toString());
            view.set("target", plan.path("target"));
            view.set("plan", plan.path("ref"));
        } else payload.set("view", plan);
        return result;
    }

    private ObjectNode receipt(JsonNode outbound, String status) throws Exception {
        var result = response(outbound, "receipt").put("status", "SUCCEEDED");
        result.putObject("payload").put("receiptId", "receipt-1").put("attemptId", "attempt-1").put("attemptVersion", 1)
                .put("status", status).put("recordedAt", START.plusSeconds(3).toString()).set("plan", plan(DEPARTMENT).path("ref"));
        return result;
    }

    private ObjectNode response(JsonNode outbound, String phase) {
        return json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0").put("kind", "RESULT")
                .put("workflowId", RUN).put("messageId", "reply-" + phase).put("inReplyTo", outbound.path("messageId").textValue())
                .put("sentAt", START.toString()).put("sourceAgent", "marketing-agent").put("targetAgent", "supervisor")
                .put("action", PUBLICATION);
    }
}
