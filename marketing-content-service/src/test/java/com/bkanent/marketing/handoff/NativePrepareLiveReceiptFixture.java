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
