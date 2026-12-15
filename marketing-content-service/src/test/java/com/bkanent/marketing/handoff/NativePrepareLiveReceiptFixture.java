package com.bkanent.marketing.handoff;

import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.MarketingHandoffOperations;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 测试进程间只交换短签字节；没有注册生产回调、认证私钥输出或渠道入口。 */
public final class NativePrepareLiveReceiptFixture {
    private static final String BOARD_PATH="/internal-synthetic/prepare-live-handoff";
    private static final String DIGEST=AuthzCanonicalHash.credentialDigest("isolated-inventory-token");
    private static final List<String> REVIEW=List.of(MarketingHandoffOperations.FINALIZE,
            MarketingHandoffOperations.READ_RECOVERY_SCOPE,MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
    private final JdbcTemplate jdbc;
    private final Path work;
    private final ObjectMapper json=new ObjectMapper();
    private final Clock clock=Clock.systemUTC();
    private final AtomicInteger counts=new AtomicInteger();
    private final KeyPair issuer,auth;

    private NativePrepareLiveReceiptFixture(JdbcTemplate jdbc,Path work) throws Exception {
        this.jdbc=jdbc;this.work=work;
        var keys=KeyPairGenerator.getInstance("Ed25519");
        issuer=keys.generateKeyPair(); auth=keys.generateKeyPair();
    }

    public static void start(JdbcTemplate jdbc,Path work) {
        if (!Files.isRegularFile(work.resolve("prepare-live-enabled"))) return;
        var worker=new Thread(()->{
            try { new NativePrepareLiveReceiptFixture(jdbc,work).exercise(); }
            catch (Throwable failure) {
                failure.printStackTrace(System.err);
                try { Files.writeString(work.resolve("prepare-live-failed"),failure.getClass().getName()); }
                catch (Exception ignored) { }
            }
        },"prepare-live-integration");
        worker.setDaemon(true);
        worker.start();
    }

    public static void startExternal(JdbcTemplate jdbc,Path work) {
        if (!Files.isRegularFile(work.resolve("prepare-external-live-enabled"))) return;
        var worker=new Thread(()->{
            try { new NativePrepareLiveReceiptFixture(jdbc,work).exerciseExternal(); }
            catch (Throwable failure) {
                failure.printStackTrace(System.err);
                try { Files.writeString(work.resolve("prepare-live-failed"),failure.getClass().getName()); }
                catch (Exception ignored) { }
            }
        },"external-native-handoff-integration");
        worker.setDaemon(true);
        worker.start();
    }

    private void exerciseExternal() throws Exception {
        publish(work.resolve("prepare-live-marketing-key"),ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()));
        var agentKey=ServiceIdentityCrypto.decodePublicKey(Files.readString(await(work.resolve("prepare-live-agent-key"))));
        var now=clock.instant();
        var station=new MarketingHandoffEvidenceLedger(jdbc,clock);
        station.recordCanonical(MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT,0,
                new MarketingHandoffEvidenceLedger.Subject(11,42,43,143),99,"native-external-departure",
                now.minusSeconds(30),now.plusSeconds(300));
        station.recordCanonical(MarketingHandoffEvidenceLedger.Kind.DUTY,0,
                new MarketingHandoffEvidenceLedger.Subject(11,0,43,143),99,"native-external-duty",
                now.minusSeconds(30),now.plusSeconds(300));
        String attempt=jdbc.queryForObject("""
                SELECT attempt_id FROM marketing_publication_delivery_attempt
                WHERE actor_user_id=42 AND platform='XIAOHONGSHU' AND status='OUTCOME_UNKNOWN'
                """,String.class);
        String originalReceipt=jdbc.queryForObject("SELECT receipt_id FROM marketing_publication_delivery_attempt WHERE attempt_id=?",
                String.class,attempt);
        // 单独给隔离接手身份造现有 MANAGE 测试范围；不给 PUBLISH，不更改原发布经办。
        assertThat(jdbc.update("""
                INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,assigned_by)
                SELECT account_id,43,'MANAGE',binding_version,99 FROM marketing_publication_delivery_attempt WHERE attempt_id=?
                """,attempt)).isOne();
        var archive=new MarketingHandoffJointArchive(jdbc,clock);
        MarketingHandoffJointArchive.Ref ref;
        String digest;
        var assignerOps=List.of(MarketingHandoffOperations.ASSIGN,MarketingHandoffOperations.READ_RECOVERY_SCOPE,
                MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT,MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT);
        try (var user=scope(99,0,assignerOps,BOARD_PATH,new byte[0],new AtomicReference<>())) {
            ref=archive.capture(42).ref();
            digest=archive.reviewEvidenceForReceiptAudit(42,ref).frozen().items().stream()
                    .filter(i->i.ref().equals("EXTERNAL_RESULT:"+attempt)).findFirst().orElseThrow().version();
        }
        var marketing=new MarketingHandoffRecoveryInventory(jdbc,json,clock,"marketing-live",issuer.getPublic(),issuer.getPrivate(),
                "agent-click",agentKey);
        var before=externalBoard(marketing,ref);
        var itemGroup=group(before,"MARKETING_EXTERNAL_NEEDS_RESULT_VERIFICATION");
        assertThat(itemGroup.items()).hasSize(1);
        assertThat(itemGroup.missingRefs()).containsExactly(itemGroup.items().get(0).opaqueRef());
        assertThat(group(before,"AGENT_PUBLICATION_OUTCOME_UNKNOWN").items()).isEmpty();
        assertThat(group(before,"AGENT_PUBLICATION_WAIT_LOGIN_NO_ATTEMPT").items()).hasSize(1);
        var pair=station.findCanonicalPair(11,42).orElseThrow();
        var target=new MarketingHandoffItemReceipt.Target(ref,pair.assignment().version(),pair.duty().version(),
                43,MarketingHandoffItemReceipt.Kind.EXTERNAL_RESULT,attempt,digest);
        var permit=UUID.randomUUID();
        var issue=new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.AUTHORIZE,permit,target,
                clock.instant().plusSeconds(100).getEpochSecond(),null);
        var receipts=new MarketingHandoffItemReceipt(jdbc,clock);
        var bound=new AtomicReference<RequestBinding>();
        assertThat(jdbc.update("UPDATE marketing_publication_click_origin SET company_id=12 WHERE attempt_id=?",attempt)).isOne();
        try (var independent=scope(44,0,REVIEW,MarketingHandoffItemReceipt.WORK_PATH,issue.body(),bound)) {
            assertThatThrownBy(()->receipts.authorize(issue,bound.get(),DIGEST)).isInstanceOf(AuthzException.class);
        } finally {
            jdbc.update("UPDATE marketing_publication_click_origin SET company_id=11 WHERE attempt_id=?",attempt);
        }
        try (var assigner=scope(99,0,REVIEW,MarketingHandoffItemReceipt.WORK_PATH,issue.body(),bound)) {
            assertThatThrownBy(()->receipts.authorize(issue,bound.get(),DIGEST)).isInstanceOf(AuthzException.class);
        }
        try (var independent=scope(44,0,REVIEW,MarketingHandoffItemReceipt.WORK_PATH,issue.body(),bound)) {
            receipts.authorize(issue,bound.get(),DIGEST);
        }
        var intent=new MarketingHandoffItemReceipt.Intent(MarketingHandoffItemReceipt.Action.ACCEPT,permit,target,0,"native-external-outcome-unknown");
        var manager=List.of(MarketingHandoffOperations.ACCEPT_WORK_RECEIPT,"marketing.campaign.publish.manage");
        try (var other=scope(49,149,manager,MarketingHandoffItemReceipt.WORK_PATH,intent.body(),bound)) {
            assertThatThrownBy(()->receipts.accept(intent,bound.get(),DIGEST)).isInstanceOf(AuthzException.class);
        }
        MarketingHandoffItemReceipt.Receipt one;
        try (var recipient=scope(43,143,manager,MarketingHandoffItemReceipt.WORK_PATH,intent.body(),bound)) {
            one=receipts.accept(intent,bound.get(),DIGEST);
            assertThat(receipts.accept(intent,bound.get(),DIGEST)).isEqualTo(one);
        }
        var after=externalBoard(marketing,ref);
        assertThat(group(after,"MARKETING_EXTERNAL_NEEDS_RESULT_VERIFICATION").items())
                .singleElement().satisfies(row->assertThat(row.received()).isTrue());
        assertThat(group(after,"AGENT_PUBLICATION_OUTCOME_UNKNOWN").items()).isEmpty();
        assertThat(group(after,"AGENT_PUBLICATION_WAIT_LOGIN_NO_ATTEMPT")).isEqualTo(group(before,"AGENT_PUBLICATION_WAIT_LOGIN_NO_ATTEMPT"));
        assertThat(after.status()).isEqualTo("INCOMPLETE_INVENTORY");
        var changeGrant="UPDATE marketing_department_channel_grant SET active=? WHERE actor_user_id=43 AND operation='MANAGE'";
        assertThat(jdbc.update(changeGrant,0)).isOne();
        try {
            assertThat(group(externalBoard(marketing,ref),"MARKETING_EXTERNAL_NEEDS_RESULT_VERIFICATION").missingRefs()).hasSize(1);
            try (var recipient=scope(43,143,manager,MarketingHandoffItemReceipt.WORK_PATH,intent.body(),bound)) {
                assertThatThrownBy(()->receipts.accept(intent,bound.get(),DIGEST)).isInstanceOf(AuthzException.class);
            }
        } finally {
            jdbc.update(changeGrant,1);
        }
        var rebind="""
                UPDATE marketing_department_channel SET binding_version=binding_version+?
                WHERE account_id=(SELECT account_id FROM marketing_publication_delivery_attempt WHERE attempt_id=?)
                """;
        assertThat(jdbc.update(rebind,1,attempt)).isOne();
        try {
            assertThat(group(externalBoard(marketing,ref),"MARKETING_EXTERNAL_NEEDS_RESULT_VERIFICATION").missingRefs()).hasSize(1);
            try (var recipient=scope(43,143,manager,MarketingHandoffItemReceipt.WORK_PATH,intent.body(),bound)) {
                assertThatThrownBy(()->receipts.accept(intent,bound.get(),DIGEST)).isInstanceOf(AuthzException.class);
            }
        } finally {
            jdbc.update(rebind,-1,attempt);
        }
        assertThat(jdbc.queryForList("SELECT receipt_ref FROM marketing_handoff_work_receipt WHERE item_kind='EXTERNAL_RESULT'",String.class))
                .containsExactly(one.ref().toString());
        assertThat(jdbc.queryForObject("SELECT receipt_id FROM marketing_publication_delivery_attempt WHERE attempt_id=?",
                String.class,attempt)).isEqualTo(originalReceipt);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt WHERE status='OUTCOME_UNKNOWN'",
                Integer.class)).isOne();
        java.util.Map<String,String> evidence=java.util.Map.of("attempt",attempt,"original",originalReceipt,"ack",one.ref().toString());
        publish(work.resolve("prepare-live-result"),json.writeValueAsString(evidence));
        System.out.println("HANDOFF_EXTERNAL_UNKNOWN_REAL_SAME_ATTEMPT_ONE_ACK_NO_RETRY_OK");
    }

    private MarketingHandoffReceiptAudit.SourceBoard externalBoard(MarketingHandoffRecoveryInventory marketing,
            MarketingHandoffJointArchive.Ref ref) {
        try (var reviewer=scope(44,0,REVIEW,BOARD_PATH,new byte[0],new AtomicReference<>())) {
            var proof=marketing.issueDepartmentCase(42,ref);
            return marketing.inspectUnifiedWithOriginalClicks(42,ref,proof,"not-used",auth.getPublic(),
                    null,null,null,null,null,null,request->exchange(request,MarketingRecoveryInventoryProof.ClickProof.class));
        }
    }

    private static MarketingHandoffReceiptAudit.SourceItems group(MarketingHandoffReceiptAudit.SourceBoard board,String name) {
        return board.sources().stream().filter(row->name.equals(row.source())).findFirst().orElseThrow();
    }

    private void exercise() throws Exception {
        publish(work.resolve("prepare-live-marketing-key"),ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()));
        var agentKey=ServiceIdentityCrypto.decodePublicKey(Files.readString(await(work.resolve("prepare-live-agent-key"))));
        var now=clock.instant();
        var station=new MarketingHandoffEvidenceLedger(jdbc,clock);
        station.recordCanonical(MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT,0,
                new MarketingHandoffEvidenceLedger.Subject(11,42,43,143),99,"native-prepare-departure",
                now.minusSeconds(30),now.plusSeconds(360));
        station.recordCanonical(MarketingHandoffEvidenceLedger.Kind.DUTY,0,
                new MarketingHandoffEvidenceLedger.Subject(11,0,43,143),99,"native-prepare-duty",
                now.minusSeconds(30),now.plusSeconds(360));
        MarketingHandoffJointArchive.Ref ref;
        try (var scope=scope(99,0,List.of(MarketingHandoffOperations.ASSIGN,MarketingHandoffOperations.READ_RECOVERY_SCOPE,
                MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT,MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT),
                BOARD_PATH,new byte[0],new AtomicReference<>())) {
            ref=new MarketingHandoffJointArchive(jdbc,clock).capture(42).ref();
        }
        var marketing=new MarketingHandoffRecoveryInventory(jdbc,json,clock,"marketing-live",issuer.getPublic(),issuer.getPrivate(),
                "agent-prepare",agentKey);
        var receipts=new MarketingHandoffSupplementalReceipt(jdbc,clock);
        var first=board(marketing,ref);
        var group=prepare(first);
        assertThat(group.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
        var original=group.items().get(0);
        assertThat(group.missingRefs()).containsExactly(original.opaqueRef());
        String version;
        try (var reviewer=scope(44,0,REVIEW,BOARD_PATH,new byte[0],new AtomicReference<>())) {
            var caseProof=marketing.issueDepartmentCase(42,ref);
            version=MarketingHandoffRecoveryInventory.prepareSupplementVersion(caseProof.scope(),original.opaqueRef(),original.version());
        }
        var intent=new MarketingHandoffSupplementalReceipt.Intent(version,original.opaqueRef(),original.version(),"prepare-native-original-key");
        assertThatThrownBy(()->accept(marketing,receipts,ref,intent,49,149)).isInstanceOf(AuthzException.class);
        var wrong=new MarketingHandoffSupplementalReceipt.Intent(version,original.opaqueRef(),"f".repeat(64),"prepare-native-wrong-version");
        assertThatThrownBy(()->accept(marketing,receipts,ref,wrong,43,143)).isInstanceOf(AuthzException.class);
        var accepted=accept(marketing,receipts,ref,intent,43,143);
        assertThat(accept(marketing,receipts,ref,intent,43,143)).isEqualTo(accepted);
        var after=board(marketing,ref);
        assertThat(prepare(after).items()).singleElement().satisfies(row->{
            assertThat(row.opaqueRef()).isEqualTo(original.opaqueRef());
            assertThat(row.version()).isEqualTo(original.version());
            assertThat(row.received()).isTrue();
        });
        assertThat(prepare(after).missingRefs()).isEmpty();
        assertThat(after.status()).isEqualTo("INCOMPLETE_INVENTORY");
        assertThat(after.sources().stream().filter(s->!s.source().equals(group.source())).toList())
                .isEqualTo(first.sources().stream().filter(s->!s.source().equals(group.source())).toList());
        var grant="UPDATE marketing_department_channel_grant SET active=? WHERE actor_user_id=42 AND operation='PUBLISH'";
        assertThat(jdbc.update(grant,0)).isOne();
        try {
            assertThat(prepare(board(marketing,ref)).coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
            assertThatThrownBy(()->accept(marketing,receipts,ref,intent,43,143)).isInstanceOf(AuthzException.class);
        } finally {
            jdbc.update(grant,1);
        }
        assertThat(accept(marketing,receipts,ref,intent,43,143)).isEqualTo(accepted);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Integer.class)).isZero();
        assertThat(jdbc.queryForList("SELECT receipt_ref FROM marketing_handoff_prepare_supplement_receipt",String.class))
                .containsExactly(accepted.ref().toString());
        publish(work.resolve("prepare-live-result"),accepted.ref().toString());
        System.out.println("HANDOFF_PREPARE_NATIVE_LIVE_CASE_ONE_ACK_NO_PUBLISH_OK");
    }

    private MarketingHandoffReceiptAudit.SourceBoard board(MarketingHandoffRecoveryInventory marketing,
            MarketingHandoffJointArchive.Ref ref) {
        try (var reviewer=scope(44,0,REVIEW,BOARD_PATH,new byte[0],new AtomicReference<>())) {
            var proof=marketing.issueDepartmentCase(42,ref);
            return marketing.inspectUnifiedWithOriginalPrepare(42,ref,proof,"not-used",auth.getPublic(),
                    null,null,null,null,null,request->exchange(request,MarketingRecoveryInventoryProof.PrepareProof.class));
        }
    }

    private static MarketingHandoffReceiptAudit.SourceItems prepare(MarketingHandoffReceiptAudit.SourceBoard board) {
        return board.sources().stream().filter(row->"AGENT_PUBLICATION_PREPARE_WAIT".equals(row.source())).findFirst().orElseThrow();
    }

    private MarketingHandoffSupplementalReceipt.Receipt accept(MarketingHandoffRecoveryInventory marketing,
            MarketingHandoffSupplementalReceipt receipts,MarketingHandoffJointArchive.Ref ref,
            MarketingHandoffSupplementalReceipt.Intent intent,long actor,long broker) {
        var binding=new AtomicReference<RequestBinding>();
        try (var recipient=scope(actor,broker,List.of(MarketingHandoffOperations.ACCEPT_WORK_RECEIPT),
                MarketingHandoffRecoveryInventory.PREPARE_RECEIPT_PATH,intent.prepareBody(),binding)) {
            var capture=MarketingHandoffRecoveryInventory.capturePrepareReceiver(intent);
            return receipts.acceptPrepare(intent,binding.get(),DIGEST,challenge->{
                try (var reviewer=scope(44,0,REVIEW,BOARD_PATH,new byte[0],new AtomicReference<>())) {
                    var department=marketing.issueDepartmentCase(42,ref);
                    return marketing.verifyPrepareReceiptSource(42,ref,department,capture,challenge,
                            request->exchange(request,MarketingRecoveryInventoryProof.PrepareReceiptProof.class));
                }
            });
        }
    }

    private com.bkanent.common.authz.AuthzRequestScope.Scope scope(long user,long broker,List<String> operations,
            String path,byte[] body,AtomicReference<RequestBinding> binding) {
        return MarketingRecoveryBridgeChecks.signed(auth,17,operations,user,broker,path,body,binding::set);
    }

    private <T> T exchange(Object request,Class<T> type) {
        try {
            int index=counts.incrementAndGet();
            publish(work.resolve("prepare-live-request-"+index),json.writeValueAsString(request));
            JsonNode reply=json.readTree(await(work.resolve("prepare-live-reply-"+index)).toFile());
            if (reply.has("denied")) throw new AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
            return json.treeToValue(reply,type);
        } catch (AuthzException known) {
            throw known;
        } catch (Exception failure) {
            throw new IllegalStateException("isolated prepare proof exchange failed",failure);
        }
    }

    private Path await(Path path) throws Exception {
        long until=System.nanoTime()+java.time.Duration.ofSeconds(25).toNanos();
        while (System.nanoTime()<until) {
            if (Files.isRegularFile(path)) return path;
            Thread.sleep(20);
        }
        throw new IllegalStateException("isolated prepare proof not received: "+path.getFileName());
    }

    private static void publish(Path path,String body) throws Exception {
        var tmp=Files.createTempFile(path.getParent(),"prepare-live-",".tmp");
        Files.writeString(tmp,body);
        Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE);
    }
}
