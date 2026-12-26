package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.KeyPair;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Arrays;
import java.util.EnumMap;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.marketing.config.MarketingAuthorizationProperties;
import com.bkanent.marketing.security.MarketingAuthorizationIngressFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class HrHandoffRegistrationControllerTest {
    @Test void realSignedControllerIntakesOnceWithoutAnyEmployeeOrBusinessDependencies() throws Exception {
        var gen=KeyPairGenerator.getInstance("Ed25519"); var trusted=gen.generateKeyPair(); var outside=gen.generateKeyPair();
        var db=new EmbeddedDatabaseBuilder().setName(UUID.randomUUID()+";MODE=MySQL").setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc=new JdbcTemplate(db);
            var ddl=Files.readString(Path.of("../scripts/verification/fixtures/marketing-hr-handoff-ingress.sql"))
                    .replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
            for (var sql:ddl.split(";\\s*\\n")) if(!sql.isBlank()) jdbc.execute(sql);
            var env=new MockEnvironment().withProperty("server.address","127.0.0.1").withProperty("handoff.hr-rehearsal.company-id","50")
                    .withProperty(HrHandoffIngress.KEY_ID,"hr-key").withProperty(HrHandoffIngress.PUBLIC_KEY,ServiceIdentityCrypto.encodePublicKey(trusted.getPublic()));
            var auth=new MarketingAuthorizationProperties(); auth.setAuthorityPublicKeys(Map.of("test-user-auth",ServiceIdentityCrypto.encodePublicKey(outside.getPublic())));
            var mvc=MockMvcBuilders.standaloneSetup(new HrHandoffRegistrationController(jdbc,env))
                    .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new MarketingAuthorizationIngressFilter(auth)).build();
            var transfer=new HrHandoffIngress.Request(UUID.randomUUID(),HrHandoffIngress.Kind.TRANSFER,103,105,"合成调店凭证");
            var resignation=new HrHandoffIngress.Request(UUID.randomUUID(),HrHandoffIngress.Kind.RESIGNATION,104,105,"合成离职凭证");
            post(mvc,wire(transfer,outside.getPrivate(),0)).andExpect(status().isForbidden());
            post(mvc,wire(transfer,trusted.getPrivate(),-90)).andExpect(status().isForbidden());
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_handoff_request",Integer.class));
            var firstWire=wire(transfer,trusted.getPrivate(),0);
            var first=post(mvc,firstWire).andExpect(status().isAccepted()).andExpect(jsonPath("$.data.state").value("PENDING_SOURCE_VERIFICATION"))
                    .andReturn().getResponse().getContentAsString();
            var payload=new ObjectMapper().readTree(first);
            String caseRef=payload.at("/data/caseRef").asText(); assertNotNull(UUID.fromString(caseRef));
            post(mvc,firstWire).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REPLAY_DETECTED"));
            post(mvc,wire(transfer,trusted.getPrivate(),0)).andExpect(status().isAccepted()).andExpect(jsonPath("$.data.caseRef").value(caseRef));
            var change=new HrHandoffIngress.Request(transfer.requestId(),transfer.kind(),transfer.outgoing(),transfer.receiver(),"不同业务理由");
            post(mvc,wire(change,trusted.getPrivate(),0)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONTEXT_CONFLICT"));
            var second=post(mvc,wire(resignation,trusted.getPrivate(),0)).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(HrHandoffIngress.PATH)
                    .with(r->{r.setRemoteAddr("127.0.0.1");return r;}).contentType("text/plain").header("Authorization","Bearer synthetic")
                    .content(wire(resignation,trusted.getPrivate(),0))).andExpect(status().isForbidden());
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_handoff_request WHERE case_state='PENDING_SOURCE_VERIFICATION'",Integer.class));
            assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_handoff_nonce",Integer.class));
            assertEquals(transfer.digest(),jdbc.queryForObject("SELECT body_digest FROM marketing_hr_handoff_request WHERE case_ref=?",String.class,caseRef));
            assertFalse(first.contains(transfer.reason()));
            var previewHr=new HrHandoffIngress.Request(UUID.randomUUID(),HrHandoffIngress.Kind.TRANSFER,109,105,"合成预览凭证");
            var seen=post(mvc,wire(previewHr,trusted.getPrivate(),0)).andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
            workflowNoRuntimeIssuerAndLedger(jdbc,UUID.fromString(caseRef));
            completedReviewReplay(jdbc,UUID.fromString(new ObjectMapper().readTree(second).at("/data/caseRef").asText()));
            signedManifestPreview(jdbc,env,UUID.fromString(new ObjectMapper().readTree(seen).at("/data/caseRef").asText()));
            System.out.println("HR_REBUILD_MARKETING_PENDING_REPLAY_CONFLICT_NO_PERSONNEL_OR_EFFECT_OK");
        } finally { db.shutdown(); }
    }
    private static void workflowNoRuntimeIssuerAndLedger(JdbcTemplate jdbc,UUID ref) throws Exception {
        var ddl=Files.readString(Path.of("../scripts/verification/fixtures/marketing-hr-handoff-case-workflow.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replace(" ENGINE=InnoDB", "");
        for (var sql:ddl.split(";\\s*\\n")) if (!sql.isBlank()) jdbc.execute(sql);
        var ledger=new MarketingHrCaseLedger(jdbc,50);
        var real=ledger.exact(ref); assertEquals(103,real.outgoing()); assertEquals(105,real.receiver());
        var off=new MarketingHrCaseWorkflow(ledger,null,null,java.time.Clock.systemUTC());
        var maintenance=new MarketingHrCaseMaintenance(ledger,off);
        maintenance.start();assertFalse(maintenance.isRunning());maintenance.tick();
        assertNotNull(ledger.nextAutomatic("").next(), "已真实签名入站，候选存在但没有四域不得封存");
        var noRuntime=assertThrows(AuthzException.class,()->off.archive(ref));
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,noRuntime.code());
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_version",Integer.class));
        var receipts=new java.util.EnumMap<HrHandoffCompletionEvidence.Domain,String>(HrHandoffCompletionEvidence.Domain.class);
        for (var d:HrHandoffCompletionEvidence.Domain.values()) receipts.put(d,HrHandoffCompletionEvidence.digest(d.name()));
        // 以下只调内部 ledger 验证并发前置与持久重放；没有安装任何业务 writer 或 Auth 造票。
        var a=ledger.archive(real,881,new MarketingHrCaseLedger.Cut("fixture-v1",receipts)).target();
        assertEquals(a.version(),ledger.automaticHead(ref).target().version());
        assertThrows(AuthzException.class,()->ledger.archiveAutomatically(real,881,new MarketingHrCaseLedger.Cut("never-overwrite",receipts),0));
        var prior=HrHandoffCompletionEvidence.digest("fixture-command");
        var accept=HrHandoffCompletionEvidence.Action.RECIPIENT_ACCEPT;
        var review=HrHandoffCompletionEvidence.Action.INDEPENDENT_REVIEW;
        var reject=HrHandoffCompletionEvidence.Action.INDEPENDENT_REJECT;
        var commit=HrHandoffCompletionEvidence.Action.ACTIVATE;
        var prepare=HrHandoffCompletionEvidence.Effect.PREPARED_NO_EFFECT;
        var effect=HrHandoffCompletionEvidence.Effect.EFFECTIVE;
        var domain=HrHandoffCompletionEvidence.Domain.CUSTOMER;
        var r=UUID.randomUUID();
        assertThrows(AuthzException.class,()->ledger.recordUser(a,accept,104,r,prior));
        assertThrows(AuthzException.class,()->ledger.recordUser(a,review,106,r,prior));
        assertEquals(ledger.recordUser(a,accept,105,r,prior),ledger.recordUser(a,accept,105,r,prior));
        assertThrows(AuthzException.class,()->ledger.recordUser(a,review,105,UUID.randomUUID(),prior));
        ledger.recordUser(a,review,106,UUID.randomUUID(),prior);
        ledger.recordVerifiedReceipt(a,domain,prepare,HrHandoffCompletionEvidence.digest("fixture-v1-customer-prepare"));
        assertFalse(ledger.effectiveFor(a,domain,receipts.get(domain)));
        assertThrows(AuthzException.class,()->ledger.recordUser(a,commit,106,UUID.randomUUID(),prior));
        assertThrows(AuthzException.class,()->ledger.recordVerifiedReceipt(a,domain,effect,receipts.get(domain)));
        var b=ledger.archive(real,881,new MarketingHrCaseLedger.Cut("fixture-v2",receipts)).target();
        assertEquals(a.version()+1,b.version());
        assertThrows(AuthzException.class,()->ledger.current(a));
        ledger.recordUser(b,accept,105,UUID.randomUUID(),prior);
        ledger.recordUser(b,reject,106,UUID.randomUUID(),prior);
        assertThrows(AuthzException.class,()->ledger.recordUser(b,review,106,UUID.randomUUID(),prior));
        assertThrows(AuthzException.class,()->ledger.archiveAutomatically(real,881,new MarketingHrCaseLedger.Cut("never-reopen",receipts),b.version()));
        var c=ledger.archive(real,881,new MarketingHrCaseLedger.Cut("fixture-v3",receipts)).target();
        ledger.recordUser(c,accept,105,UUID.randomUUID(),prior);
        ledger.recordUser(c,review,106,UUID.randomUUID(),prior);
        for (var d:receipts.keySet()) ledger.recordVerifiedReceipt(c,d,prepare,receipts.get(d));
        var commitRequest=UUID.randomUUID();
        var path=new java.util.ArrayList<String>();
        var fence=new MarketingHrCaseWorkflow.ActivationFence(()->{
            assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            path.add("ROOT");
        },()->{
            assertEquals(java.util.List.of("ROOT"),path);
            assertEquals("APPROVED",jdbc.queryForObject("SELECT phase FROM marketing_hr_case_version WHERE case_ref=? AND version_no=?",String.class,
                    c.source().caseRef().toString(),c.version()));
            assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            path.add("DENY");
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        });
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->
                ledger.recordUser(c,commit,106,commitRequest,prior,null,fence,()->fail("未能核实当前业务证据不能激活"))).code());
        assertEquals(java.util.List.of("ROOT","DENY"),path);
        assertNull(ledger.action(c,commit));assertEquals(MarketingHrCaseLedger.Phase.APPROVED,ledger.current(c).phase());
        assertTrue(ledger.receipts(c,effect).isEmpty());
        ledger.recordUser(c,commit,106,commitRequest,prior);
        ledger.recordVerifiedReceipt(c,domain,effect,receipts.get(domain));
        assertFalse(ledger.effectiveFor(c,domain,receipts.get(domain)));
        assertEquals(MarketingHrCaseLedger.Phase.APPLYING,new MarketingHrCaseLedger(jdbc,50).current(c).phase());
        var restart=new MarketingHrCaseLedger(jdbc,50);
        // 已登记三案，最多三次应遇执行中原案。
        var scan=restart.nextAutomatic("");
        for(int i=1;i<3&&!ref.equals(scan.next());i++) scan=restart.nextAutomatic(scan.after());
        assertEquals(ref,scan.next());
        assertThrows(AuthzException.class,()->off.maintain(ref));assertEquals(1,restart.receipts(c,effect).size());
        assertThrows(AuthzException.class,()->ledger.archiveAutomatically(real,881,new MarketingHrCaseLedger.Cut("never-replace-applying",receipts),c.version()));
        assertThrows(AuthzException.class,()->off.resumeCommitted(c)); assertEquals(1,ledger.receipts(c,effect).size());
        assertThrows(AuthzException.class,()->ledger.archive(real,881,new MarketingHrCaseLedger.Cut("fixture-v4",receipts)));
        for (var d:receipts.keySet()) ledger.recordVerifiedReceipt(c,d,effect,receipts.get(d));
        assertEquals(MarketingHrCaseLedger.Phase.COMPLETE,ledger.current(c).phase());
        assertTrue(ledger.effectiveFor(c,domain,receipts.get(domain)));
        assertFalse(ledger.effectiveFor(c,domain,prior));
        assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_domain_receipt WHERE version_no=3 AND effect_name='EFFECTIVE'",Integer.class));
        assertEquals("PENDING_SOURCE_VERIFICATION",jdbc.queryForObject("SELECT case_state FROM marketing_hr_handoff_request WHERE case_ref=?",String.class,ref.toString()));
        System.out.println("HR_REAL_INTAKE_NO_RUNTIME_ISSUER_AND_LEDGER_ONLY_REPLAY_REJECT_FAIL_CLOSED_OK");
    }
    private static void signedManifestPreview(JdbcTemplate jdbc,MockEnvironment env,UUID ref) throws Exception {
        var ledger=new MarketingHrCaseLedger(jdbc,50);var gen=KeyPairGenerator.getInstance("Ed25519");
        var authority=gen.generateKeyPair();var market=gen.generateKeyPair();
        var scopedAuth=new Pin("fixture-auth",authority.getPublic());
        var pins=new EnumMap<Domain,MarketingHrCaseWorkflow.DomainBinding>(Domain.class);var hashes=new EnumMap<Domain,String>(Domain.class);
        var source=ledger.exact(ref);var rows=new java.util.ArrayList<String>(); var now=Instant.now();
        var key=HrHandoffCompletionEvidence.caseKey(source,881);
        rows.add("HR_CASE_SET_V1:"+key);
        var item=new Item(HrHandoffCompletionEvidence.digest("one-private-fixture"),HrHandoffCompletionEvidence.digest("one-private-version"));
        for(var d:Domain.values()){
            var cuts=new java.util.ArrayList<FamilyCut>();
            for(var f:Family.values())if(f.domain()==d){
                cuts.add(new FamilyCut(f,HrHandoffCompletionEvidence.digest("fixture-family:"+f),f==Family.MARKETING_MATERIALS?List.of(item):List.of()));
            }
            hashes.put(d,HrHandoffCompletionEvidence.sourceDigest(d,key,cuts));
            rows.add(d.name()+":"+hashes.get(d));
            for(var c:cuts){
                rows.add(c.family().name()+":"+c.coverageRevision()+":"+c.items().size());
                for(var member:c.items())rows.add(member.opaqueRef()+":"+member.versionDigest());
            }
            pins.put(d,new MarketingHrCaseWorkflow.DomainBinding(new Pin(d.name(),gen.generateKeyPair().getPublic()),new MarketingHrCaseWorkflow.DomainPort(){
                @Override public SourceSeal read(HrHandoffCustomerOriginRpc.CaseSource c,long s,UUID n){throw new AssertionError("专用 Auth 组件夹具不直执行域");}
                @Override public DomainReceipt execute(MarketingHrCaseWorkflow.WorkOrder o){throw new AssertionError("浏览无副作用");}
            }));
        }
        var t=ledger.archive(source,881,new MarketingHrCaseLedger.Cut(String.join("\n",rows),hashes)).target();
        var hasReviewer=new java.util.concurrent.atomic.AtomicBoolean(true);
        var called=new java.util.concurrent.atomic.AtomicInteger();
        var authorityPort=new MarketingHrCaseWorkflow.AuthLive(){
            @Override public long originalStore(HrHandoffCustomerOriginRpc.CaseSource c){throw new AssertionError("当前本案精确版本");}
            @Override public UserSeal authorize(Action op,Target t2,MarketingHrCaseWorkflow.Ingress b,UUID request,String prior){
                assertEquals(t.source(),t2.source());assertTrue(t2.version()==1||t2.version()==2);
                assertEquals(t2.manifestDigest(),prior);called.incrementAndGet();
                var statusRead=b.original().binding().originalPath().endsWith("/status");
                assertEquals(b.actor()==105?(statusRead?Action.RECIPIENT_STATUS_READ:Action.RECIPIENT_MANIFEST_READ)
                        :(statusRead?Action.REVIEW_STATUS_READ:Action.REVIEW_MANIFEST_READ),op);
                if(b.actor()!=105&&(!hasReviewer.get()||b.actor()!=106)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                return signAction(authority,Instant.now(),op,t2,request,b.actor(),op==Action.REVIEW_STATUS_READ?0:43,b.bindingDigest(),prior);
            }
        };
        var bindings=new MarketingHrCaseWorkflow.Bindings(scopedAuth,authorityPort,"fixture-market",market.getPrivate(),pins);
        var wf=new MarketingHrCaseWorkflow(ledger,null,bindings,Clock.systemUTC(),true);
        var auth=new MarketingAuthorizationProperties();auth.setAuthorityPublicKeys(Map.of(scopedAuth.id(),ServiceIdentityCrypto.encodePublicKey(scopedAuth.key())));
        var mvc=MockMvcBuilders.standaloneSetup(new MarketingHrCaseCommandsController(jdbc,env,wf,bindings))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new MarketingAuthorizationIngressFilter(auth)).build();
        var path="/marketing/handoff/cases/"+ref+"/versions/0/participant-list";
        preview(mvc,path,authority,105,881,List.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.archiveVersion").value(1)).andExpect(jsonPath("$.data.listDigest").value(t.manifestDigest()))
                .andExpect(jsonPath("$.data.confirmable").value(true)).andExpect(jsonPath("$.data.items[0].family").value("MARKETING_MATERIALS"));
        preview(mvc,path,authority,106,891,List.of(MarketingHandoffOperations.FINALIZE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.confirmable").value(false));
        preview(mvc,path,authority,105,882,List.of()).andExpect(status().isForbidden());
        preview(mvc,path,authority,109,881,List.of(MarketingHandoffOperations.FINALIZE)).andExpect(status().isForbidden());
        preview(mvc,path.replace("/versions/0","/versions/2"),authority,105,881,List.of()).andExpect(status().isForbidden());
        preview(mvc,path.replace("/versions/0","/versions/1"),authority,105,881,
                List.of("marketing.draft.write.own"),true).andExpect(status().isForbidden());
        hasReviewer.set(false);
        preview(mvc,path,authority,106,891,List.of(MarketingHandoffOperations.FINALIZE)).andExpect(status().isForbidden());
        assertEquals(3,called.get());
        assertEquals(MarketingHrCaseLedger.Phase.FROZEN,ledger.current(t).phase());
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_user_action WHERE case_ref=?",Integer.class,ref.toString()));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_domain_receipt WHERE case_ref=?",Integer.class,ref.toString()));
        System.out.println("HR_SIGNED_EXISTING_PARTICIPANT_LIST_READ_EXACT_VERSION_NO_DECISION_OR_EFFECT_COMPONENT_OK");
        for(var path0:List.of("20261225_marketing_hr_case_batch_progress.sql","20261225_marketing_hr_final_page_progress.sql",
                "20261225_marketing_hr_review_pending.sql","20261225_marketing_hr_committed_progress.sql")){
            var sql=Files.readString(Path.of("../sql/migrations",path0)).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","");
            for(var statement:sql.split(";\\s*\\n"))if(!statement.isBlank())jdbc.execute(statement);
        }
        String summary=path.replace("/versions/0/participant-list","/versions/1/status");
        var ownerOps=List.of("marketing.draft.write.own");
        preview(mvc,summary,authority,105,881,ownerOps).andExpect(status().isForbidden()); // 未签收不得以角色/原店猜权
        var accepted=persistAction(ledger,t,authority,Instant.now(),Action.RECIPIENT_ACCEPT,105,UUID.randomUUID(),t.manifestDigest());
        var reviewerKey=UUID.randomUUID();var stamp=Instant.now();var command=HrHandoffCompletionEvidence.digest("summary-original");
        var receipt=HrHandoffReviewCommandRpc.IntentReceipt.sign(t,reviewerKey,106,accepted.digest(),command,stamp.getEpochSecond(),
                stamp.plusSeconds(60).getEpochSecond(),stamp,scopedAuth.id(),authority.getPrivate());
        ledger.recordPendingReview(t,106,reviewerKey,accepted.digest(),receipt,scopedAuth,Clock.systemUTC());
        hasReviewer.set(true);
        preview(mvc,summary,authority,105,881,ownerOps).andExpect(status().isOk()).andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.approved").value(false)).andExpect(jsonPath("$.data.state").value("ACCEPTED"))
                .andExpect(jsonPath("$.data.items").doesNotExist()).andExpect(jsonPath("$.data.stationResources").doesNotExist())
                .andExpect(jsonPath("$.data.withdrawnPermission").doesNotExist());
        preview(mvc,summary,authority,106,891,List.of(MarketingHandoffOperations.FINALIZE)).andExpect(status().isOk());
        preview(mvc,summary,authority,105,881,List.of()).andExpect(status().isForbidden());
        preview(mvc,summary,authority,105,882,ownerOps).andExpect(status().isForbidden());
        preview(mvc,summary,authority,109,881,ownerOps).andExpect(status().isForbidden());
        preview(mvc,summary,authority,107,891,List.of(MarketingHandoffOperations.FINALIZE)).andExpect(status().isForbidden());
        preview(mvc,summary.replace("/versions/1","/versions/2"),authority,105,881,ownerOps).andExpect(status().isForbidden());
        var marketPin=new Pin("fixture-market",market.getPublic());
        var q=HrHandoffInventoryEvidenceRpc.Request.sign(t,reviewerKey,command,HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,
                HrHandoffInventoryEvidenceRpc.Step.BEGIN,null,null,null,Instant.now(),marketPin.id(),market.getPrivate());
        var deniedView=HrHandoffInventoryEvidenceRpc.CurrentView.sign(q,HrHandoffInventoryEvidenceRpc.CurrentState.PERMISSION_WITHDRAWN,
                MarketingHandoffOperations.FINALIZE,Instant.now(),scopedAuth.id(),authority.getPrivate());
        assertTrue(ledger.recordCurrentInvalidation(q,deniedView,marketPin,scopedAuth,Clock.systemUTC()));
        hasReviewer.set(false);
        preview(mvc,summary,authority,106,891,List.of()).andExpect(status().isForbidden()); // 旧审核人撤权不能借摘要恢复
        preview(mvc,summary,authority,106,891,List.of(MarketingHandoffOperations.FINALIZE)).andExpect(status().isForbidden()); // 旧有效标记也必须复核当下
        var result=preview(mvc,summary,authority,105,881,ownerOps).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("STALE")).andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.approved").value(false)).andExpect(jsonPath("$.data.activated").value(false))
                .andExpect(jsonPath("$.data.failureStage").value("REVIEW_RECHECK"))
                .andExpect(jsonPath("$.data.failureReason").value("PERMISSION_WITHDRAWN"))
                .andExpect(jsonPath("$.data.withdrawnPermission").value(MarketingHandoffOperations.FINALIZE))
                .andExpect(jsonPath("$.data.items").doesNotExist()).andExpect(jsonPath("$.data.listDigest").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertFalse(result.contains(item.opaqueRef()));assertFalse(result.contains(command));assertFalse(result.contains(deniedView.signature()));
        preview(mvc,path.replace("/versions/0","/versions/1"),authority,105,881,ownerOps).andExpect(status().isForbidden());
        var next=ledger.archive(source,881,new MarketingHrCaseLedger.Cut(String.join("\n",rows),hashes)).target();
        assertEquals(2,next.version());
        preview(mvc,summary,authority,105,881,ownerOps).andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_user_action WHERE case_ref=?",Integer.class,ref.toString()));
        // 第二版真实账本已审批但尚未提交：撤权只终止当前步骤，原本人签收和审批历史仍完成。
        var nextAccept=persistAction(ledger,next,authority,Instant.now(),Action.RECIPIENT_ACCEPT,105,UUID.randomUUID(),next.manifestDigest());
        var nextRequest=UUID.randomUUID();var nextCommand=HrHandoffCompletionEvidence.digest("summary-next-original");var nextStamp=Instant.now();
        var nextIntent=HrHandoffReviewCommandRpc.IntentReceipt.sign(next,nextRequest,106,nextAccept.digest(),nextCommand,
                nextStamp.getEpochSecond(),nextStamp.plusSeconds(60).getEpochSecond(),nextStamp,scopedAuth.id(),authority.getPrivate());
        ledger.recordPendingReview(next,106,nextRequest,nextAccept.digest(),nextIntent,scopedAuth,Clock.systemUTC());
        var nextReview=HrHandoffBackgroundReviewRpc.Request.sign(next,nextRequest,nextCommand,UUID.randomUUID(),Instant.now(),marketPin.id(),market.getPrivate());
        var nextSeal=signAction(authority,Instant.now(),Action.INDEPENDENT_REVIEW,next,nextRequest,106,43,
                HrHandoffCompletionEvidence.digest("next-original-review-ingress"),nextAccept.digest());
        var nextReply=HrHandoffBackgroundReviewRpc.Reply.sign(nextReview,nextSeal,Instant.now(),scopedAuth.id(),authority.getPrivate());
        var nextApproved=ledger.completePendingReview(nextReview,nextReply,marketPin,scopedAuth,Clock.systemUTC());
        var nextSummary=summary.replace("/versions/1","/versions/2");
        preview(mvc,nextSummary,authority,105,881,ownerOps).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("APPROVED")).andExpect(jsonPath("$.data.approved").value(true))
                .andExpect(jsonPath("$.data.withdrawnPermission").doesNotExist());
        var nextQuery=HrHandoffInventoryEvidenceRpc.Request.sign(next,nextRequest,nextCommand,HrHandoffInventoryEvidenceRpc.Mode.PREPARE_RECHECK,
                HrHandoffInventoryEvidenceRpc.Step.BEGIN,null,null,null,Instant.now(),marketPin.id(),market.getPrivate());
        var nextDenied=HrHandoffInventoryEvidenceRpc.CurrentView.sign(nextQuery,HrHandoffInventoryEvidenceRpc.CurrentState.PERMISSION_WITHDRAWN,
                MarketingHandoffOperations.FINALIZE,Instant.now(),scopedAuth.id(),authority.getPrivate());
        assertTrue(ledger.recordCurrentInvalidation(nextQuery,nextDenied,marketPin,scopedAuth,Clock.systemUTC()));
        preview(mvc,nextSummary,authority,105,881,ownerOps).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("STALE")).andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.approved").value(true)).andExpect(jsonPath("$.data.activated").value(false))
                .andExpect(jsonPath("$.data.failureStage").value("PREPARATION_OR_FINAL_RECHECK"))
                .andExpect(jsonPath("$.data.withdrawnPermission").value(MarketingHandoffOperations.FINALIZE))
                .andExpect(jsonPath("$.data.items").doesNotExist());
        assertEquals(nextAccept,ledger.action(next,Action.RECIPIENT_ACCEPT));assertEquals(nextApproved,ledger.action(next,Action.INDEPENDENT_REVIEW));
        assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_user_action WHERE case_ref=?",Integer.class,ref.toString()));
        System.out.println("HR_STATUS_REAL_SIGNED_HTTP_REVOKED_AFTER_APPROVAL_ORIGINAL_UPSTREAM_COMPLETE_NO_ACTIVATION_OK");
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_domain_receipt WHERE case_ref=?",Integer.class,ref.toString()));
        System.out.println("HR_STATUS_REAL_SIGNED_HTTP_EXACT_ORIGINAL_PARTIES_WITHDRAWN_CAUSE_NO_STALE_LIST_OR_NEW_EFFECT_OK");

    }
    private static org.springframework.test.web.servlet.ResultActions preview(MockMvc mvc,String path,KeyPair auth,long actor,long store,List<String> ops)throws Exception{
        return preview(mvc,path,auth,actor,store,ops,false);
    }
    private static org.springframework.test.web.servlet.ResultActions preview(MockMvc mvc,String path,KeyPair auth,long actor,long store,
            List<String> ops,boolean station)throws Exception{
        long ts=Instant.now().getEpochSecond();String token="fixture-view-only";String who=Long.toString(actor);String key="fixture-auth";
        var ids=Map.of("COMPANY",50L,"ORG_STORE",store,"BROKER",43L,"DEPARTMENT",401L);
        var nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var query=new ArrayList<>(List.of(new RequestBinding.QueryParameter("handoff","hr")));
        if(station)query.add(new RequestBinding.QueryParameter("view","work"));
        var b=new RequestBinding("gateway","marketing-content-service","GET",path,path,query,
                UUID.randomUUID().toString(),null,null,HrHandoffCompletionEvidence.digest(""),"b".repeat(64),nonce,ts,ts+20);
        var s=AuthzSignature.sign(new AuthorizationSnapshot(who,2,3,false,ops,null,ids,AuthzContract.ALGORITHM,key,null),auth.getPrivate());
        var h=AuthzCanonicalHash.snapshotHash(s);
        var c=AuthzSignature.sign(new AuthorizationContext(who,2,1,h,ops,"marketing-content-service",b.requestId(),null,null,b.policyDigest(),
                AuthzCanonicalHash.resolveRequestHash(token,b),nonce,ts,ts+18,ts+20,ids,AuthzContract.ALGORITHM,key,null),auth.getPrivate());
        var g=AuthzSignature.sign(new AuthzFreshness(who,2,1,AuthorizationStatus.ACTIVE,h,ts,ts+15,nonce,AuthzContract.ALGORITHM,key,null),auth.getPrivate());
        return mvc.perform(get(path+"?handoff=hr"+(station?"&view=work":"")).header("Authorization","Bearer "+token)
            .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(b))
            .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(new AuthzResponse(s,c,g))));
    }
    private static void completedReviewReplay(JdbcTemplate jdbc,UUID ref) throws Exception {
        // 只造已提交控制面夹具，不能据此声称四域原生写入。其余域故意不应被访问。
        var ledger=new MarketingHrCaseLedger(jdbc,50);
        var k=KeyPairGenerator.getInstance("Ed25519");var auth=k.generateKeyPair();var marketing=k.generateKeyPair();
        var now=Instant.now();
        var pins=new EnumMap<Domain,MarketingHrCaseWorkflow.DomainBinding>(Domain.class);
        var p=new EnumMap<Domain,String>(Domain.class);
        for(var d:Domain.values()){
            pins.put(d,new MarketingHrCaseWorkflow.DomainBinding(new Pin(d.name(),k.generateKeyPair().getPublic()),
              new MarketingHrCaseWorkflow.DomainPort(){
                @Override public SourceSeal read(HrHandoffCustomerOriginRpc.CaseSource x,long s,UUID n){throw new AssertionError("办结重放不能读取旧范围");}
                @Override public DomainReceipt execute(MarketingHrCaseWorkflow.WorkOrder o){throw new AssertionError("不能重复执行业务");}
              }));
            p.put(d,HrHandoffCompletionEvidence.digest("source:"+d.name()));
        }
        var t=ledger.archive(ledger.exact(ref),881,new MarketingHrCaseLedger.Cut("fixture-committed-only",p)).target();
        var accepted=persistAction(ledger,t,auth,now,Action.RECIPIENT_ACCEPT,105,UUID.randomUUID(),t.manifestDigest());
        var request=UUID.randomUUID();
        var review=persistAction(ledger,t,auth,now,Action.INDEPENDENT_REVIEW,106,request,accepted.digest());
        for(var d:Domain.values())ledger.recordVerifiedReceipt(t,d,Effect.PREPARED_NO_EFFECT,p.get(d));
        var activation=HrHandoffCompletionEvidence.digest(review.digest()+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(p::get).toList()));
        persistAction(ledger,t,auth,now,Action.ACTIVATE,106,HrHandoffAuthorityRpc.activationKey(t,request),activation);
        for(var d:Domain.values())ledger.recordVerifiedReceipt(t,d,Effect.EFFECTIVE,p.get(d));
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var allowed=new java.util.concurrent.atomic.AtomicBoolean(true);
        var live=new MarketingHrCaseWorkflow.AuthLive(){
            @Override public long originalStore(HrHandoffCustomerOriginRpc.CaseSource x){throw new AssertionError("无需重查旧门店");}
            @Override public UserSeal authorize(Action action,Target target,MarketingHrCaseWorkflow.Ingress ingress,UUID id,String previous){
                assertEquals(Action.REVIEW_RECEIPT_READ,action);assertEquals(t,target);assertEquals(review.digest(),previous);
                calls.incrementAndGet();if(!allowed.get())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                return signAction(auth,Instant.now(),action,t,id,ingress.actor(),0,ingress.bindingDigest(),previous);
            }
        };
        var ready=new MarketingHrCaseWorkflow(ledger,null,new MarketingHrCaseWorkflow.Bindings(new Pin("fixture-auth",auth.getPublic()),live,
                "fixture-marketing",marketing.getPrivate(),pins),Clock.systemUTC());
        try(var opened=originalApprove(auth,t,request,106)){
            assertEquals(MarketingHrCaseLedger.Phase.COMPLETE,ready.review(t,request,true).phase());
        }
        var different=UUID.randomUUID();
        try(var opened=originalApprove(auth,t,different,106)){
            assertThrows(AuthzException.class,()->ready.review(t,different,true));
        }
        try(var opened=originalApprove(auth,t,request,108)){
            assertThrows(AuthzException.class,()->ready.review(t,request,true));
        }
        allowed.set(false);
        try(var opened=originalApprove(auth,t,request,106)){
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->ready.review(t,request,true)).code());
        }
        assertEquals(2,calls.get());
        assertEquals(4,ledger.receipts(t,Effect.EFFECTIVE).size());
        assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_user_action WHERE case_ref=?",Integer.class,ref.toString()));
        System.out.println("HR_COMMITTED_EXACT_REVIEW_REPLAY_READ_SCOPE_ONLY_WITHOUT_FOUR_DOMAIN_REREAD_OK");
    }
    @Test void originalSignedReviewerClickOnlyRecordsOnePendingIntentThroughCurrentAuthReadBeforeCreate() throws Exception{
        var db=new EmbeddedDatabaseBuilder().setName(UUID.randomUUID()+";MODE=MySQL").setType(EmbeddedDatabaseType.H2).build();
        try{
            var jdbc=new JdbcTemplate(db);
            for(var ddl:List.of("../scripts/verification/fixtures/marketing-hr-handoff-ingress.sql",
                    "../scripts/verification/fixtures/marketing-hr-handoff-case-workflow.sql","../sql/migrations/20261225_marketing_hr_review_pending.sql")){
                var raw=Files.readString(Path.of(ddl)).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","");
                for(var sql:raw.split(";\\s*\\n"))if(!sql.isBlank())jdbc.execute(sql);
            }
            var source=MarketingHrNativeLibraryFixture.caseFixture(jdbc,101,102).source();
            var ledger=new MarketingHrCaseLedger(jdbc,source.company());
            var roots=new EnumMap<Domain,String>(Domain.class);var seals=new ArrayList<SourceSeal>();
            var keys=KeyPairGenerator.getInstance("Ed25519");var market=keys.generateKeyPair();var auth=keys.generateKeyPair();
            var marketPin=new Pin("fixture-market",market.getPublic());var authPin=new Pin("fixture-auth",auth.getPublic());
            var domainBindings=new EnumMap<Domain,MarketingHrCaseWorkflow.DomainBinding>(Domain.class);
            for(var d:Domain.values()){
                var domainKey=keys.generateKeyPair();var pin=new Pin("fixture-"+d.name(),domainKey.getPublic());
                var cuts=Arrays.stream(Family.values()).filter(f->f.domain()==d).map(f->new FamilyCut(f,HrHandoffCompletionEvidence.digest("empty:"+f.name()),List.of())).toList();
                var s0=new SourceSeal(d,HrHandoffCompletionEvidence.caseKey(source,881),UUID.randomUUID(),cuts,100,108,pin.id(),null);
                seals.add(s0);roots.put(d,s0.stableDigest());
                domainBindings.put(d,new MarketingHrCaseWorkflow.DomainBinding(pin,new MarketingHrCaseWorkflow.DomainPort(){
                    public SourceSeal read(HrHandoffCustomerOriginRpc.CaseSource c,long store,UUID challenge){throw new AssertionError("待核不是同步盘点");}
                    public DomainReceipt execute(MarketingHrCaseWorkflow.WorkOrder work){throw new AssertionError("待核不执行业务");}
                }));
            }
            var target=ledger.archive(source,881,new MarketingHrCaseLedger.Cut(HrHandoffAuthorityRpc.manifest(source,881,seals),roots)).target();
            var acceptKey=UUID.randomUUID();var accept=signAction(auth,Instant.now(),Action.RECIPIENT_ACCEPT,target,acceptKey,102,43,
                    HrHandoffCompletionEvidence.digest("accept-ingress"),target.manifestDigest());
            var accepted=ledger.recordUser(target,Action.RECIPIENT_ACCEPT,102,acceptKey,
                    MarketingHrCaseWorkflow.actionDigest(Action.RECIPIENT_ACCEPT,target,102,acceptKey,target.manifestDigest()),MarketingHrCaseWorkflow.authorityWire(accept));
            var bindings=new MarketingHrCaseWorkflow.Bindings(authPin,new MarketingHrCaseWorkflow.AuthLive(){
                public long originalStore(HrHandoffCustomerOriginRpc.CaseSource c){throw new AssertionError("已固定原店");}
                public UserSeal authorize(Action op,Target t,MarketingHrCaseWorkflow.Ingress ingress,UUID request,String prior){throw new AssertionError("待核不调用原同步审批");}
            },marketPin.id(),market.getPrivate(),domainBindings);
            var workflow=new MarketingHrCaseWorkflow(ledger,null,bindings,Clock.systemUTC());
            var request=UUID.randomUUID();var stored=new java.util.concurrent.atomic.AtomicReference<HrHandoffReviewCommandRpc.IntentReceipt>();
            var creates=new java.util.concurrent.atomic.AtomicInteger();var observes=new java.util.concurrent.atomic.AtomicInteger();
            HrHandoffReviewCommandRpc controlled=new HrHandoffReviewCommandRpc(){
                private void verify(IntentRequest q){
                    q.verifyCaller(marketPin,Instant.now());
                    if(!target.equals(q.target())||!request.equals(q.userRequest())||!"106".equals(q.ingress().context().actorId()))
                        throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                }
                @Override public IntentReceipt remember(IntentRequest q){
                    verify(q);assertNull(stored.get());creates.incrementAndGet();
                    var now=Instant.now();
                    var actual=IntentReceipt.sign(target,request,106,accepted.digest(),HrHandoffCompletionEvidence.digest("actual-original-intent"),
                            now.getEpochSecond(),now.plusSeconds(30).getEpochSecond(),now,authPin.id(),auth.getPrivate());
                    stored.set(actual);return actual;
                }
                @Override public Observation observe(IntentRequest q){
                    verify(q);observes.incrementAndGet();
                    return Observation.sign(q,stored.get(),Instant.now(),authPin.id(),auth.getPrivate());
                }
            };
            var client=new MarketingHrReviewIntentClient(ledger,controlled,marketPin,authPin,market.getPrivate(),Clock.systemUTC());
            MarketingHrCaseLedger.PendingReview initial;
            try(var opened=originalApprove(auth,target,request,106)){initial=workflow.beginBackgroundReview(target,request,client);}
            try(var opened=originalApprove(auth,target,request,106)){assertEquals(initial,workflow.beginBackgroundReview(target,request,client));}
            try(var opened=originalApprove(auth,target,request,108)){assertThrows(AuthzException.class,()->workflow.beginBackgroundReview(target,request,client));}
            assertEquals(1,creates.get());assertEquals(2,observes.get());
            assertEquals(MarketingHrCaseLedger.Phase.ACCEPTED,ledger.current(target).phase());
            assertNull(ledger.action(target,Action.INDEPENDENT_REVIEW));assertTrue(ledger.receipts(target,Effect.PREPARED_NO_EFFECT).isEmpty());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_review_pending",Integer.class));
            System.out.println("HR_REAL_ORIGINAL_REVIEWER_INGRESS_PENDING_READ_BEFORE_CREATE_ONCE_NO_APPROVAL_OK");
        }finally{db.shutdown();}
    }

    private static AuthzRequestScope.Scope originalApprove(KeyPair auth,Target t,UUID key,long who){
        long ts=Instant.now().getEpochSecond();
        var nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var path="/marketing/handoff/cases/"+t.source().caseRef()+"/versions/"+t.version()+"/approve";
        var body=HrHandoffCompletionEvidence.digest(key+"\n"+t.manifestDigest()+"\n");
        var b=new RequestBinding("gateway","marketing-content-service","POST",path,path,List.of(),key.toString(),null,null,body,"b".repeat(64),nonce,ts,ts+20);
        var ops=List.of(MarketingHandoffOperations.FINALIZE);var ids=Map.of("COMPANY",t.source().company(),"DEPARTMENT",401L);
        var name=Long.toString(who);String token="synthetic-repeat-auth";
        var s=AuthzSignature.sign(new AuthorizationSnapshot(name,2,3,false,ops,null,ids,AuthzContract.ALGORITHM,"fixture-auth",null),auth.getPrivate());
        var h=AuthzCanonicalHash.snapshotHash(s);
        var a=AuthzSignature.sign(new AuthorizationContext(name,2,1,h,ops,"marketing-content-service",b.requestId(),null,null,b.policyDigest(),
                AuthzCanonicalHash.resolveRequestHash(token,b),nonce,ts,ts+18,ts+20,ids,AuthzContract.ALGORITHM,"fixture-auth",null),auth.getPrivate());
        var f=AuthzSignature.sign(new AuthzFreshness(name,2,1,AuthorizationStatus.ACTIVE,h,ts,ts+15,nonce,AuthzContract.ALGORITHM,"fixture-auth",null),
                auth.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(s,a,f),b,token,"marketing-content-service","POST",path,null,
                (key+"\n"+t.manifestDigest()+"\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII),Map.of("fixture-auth",auth.getPublic()),Instant.now());
    }
    private static MarketingHrCaseLedger.ActorAction persistAction(MarketingHrCaseLedger ledger,Target t,KeyPair auth,Instant at,
            Action action,long who,UUID request,String previous){
        String binding="c".repeat(64);
        var seal=signAction(auth,at,action,t,request,who,43,binding,previous);
        String digest=HrHandoffCompletionEvidence.digest(action.name()+"\n"+t.binding()+"\n"+who+"\n"+request+"\n"+previous);
        return ledger.recordUser(t,action,who,request,digest,String.join("\n",binding,Long.toString(seal.issued()),Long.toString(seal.expires()),
                previous,seal.keyId(),seal.signature(),"43"));
    }
    private static UserSeal signAction(KeyPair auth,Instant at,Action a,Target t,UUID req,long who,long broker,String ingress,String previous){
        long ts=at.getEpochSecond();String key="fixture-auth";
        var no=new UserSeal(a,t.binding(),req,who,broker,ingress,previous,ts,ts+8,key,null);
        var sig=ServiceIdentityCrypto.sign("bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(a),
                AuthzContract.ALGORITHM,no.bytes(),auth.getPrivate());
        return new UserSeal(a,t.binding(),req,who,broker,ingress,previous,ts,ts+8,key,ServiceIdentityCrypto.encodeSignature(sig));
    }
    private static org.springframework.test.web.servlet.ResultActions post(MockMvc mvc,byte[] body) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(HrHandoffIngress.PATH)
                .with(r->{r.setRemoteAddr("127.0.0.1");return r;}).contentType("text/plain").content(body));
    }
    private static byte[] wire(HrHandoffIngress.Request command,PrivateKey key,int shift) {
        byte[] nonce=new byte[32];new SecureRandom().nextBytes(nonce);long now=Instant.now().getEpochSecond()+shift;
        return HrHandoffIngress.sign(command,"hr-key",Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),now,now+30,key).wire();
    }
}
