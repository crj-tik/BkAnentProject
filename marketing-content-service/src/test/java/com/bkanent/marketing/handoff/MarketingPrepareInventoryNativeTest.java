package com.bkanent.marketing.handoff;

import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MarketingPrepareInventoryNativeTest {
    @Test
    void reconcilesOriginalSignedItemOnRestartWithoutTreatingDriftAsEmpty() throws Exception {
        var file=System.getenv("BK_PREPARE_ENUM_PROOF_FILE");
        org.junit.jupiter.api.Assumptions.assumeTrue(file!=null);
        String port=System.getenv("BK_PREPARE_ORIGIN_MYSQL_PORT");
        assertThat(port).matches("[0-9]{1,5}");
        var ds=new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+port+"/bk_marketing?sslMode=DISABLED&allowPublicKeyRetrieval=true",
                "bk_publication_marketing_probe",System.getenv("BK_PREPARE_ORIGIN_MYSQL_SECRET"));
        var jdbc=new JdbcTemplate(ds);
        assertThat(jdbc.queryForObject("SELECT nonce FROM bk_publication_prepare_fixture",String.class))
                .isEqualTo(System.getenv("BK_PREPARE_ORIGIN_FIXTURE"));
        var json=new ObjectMapper();
        var payload=json.readTree(Files.readString(Path.of(file)));
        var request=json.treeToValue(payload.path("request"),MarketingRecoveryInventoryProof.RequestProof.class);
        var response=json.treeToValue(payload.path("reply"),MarketingRecoveryInventoryProof.PrepareProof.class);
        var publicKey=ServiceIdentityCrypto.decodePublicKey(payload.path("key").textValue());
        // 原生冷库验证原签字节和原库事实；生产持有者不能在过期后继续复用。
        var verified=MarketingRecoveryInventoryProof.verifyPrepareInventoryResponse(request,response,"agent-prepare",publicKey,
                Instant.ofEpochSecond(response.observedAt()));
        assertThatThrownBy(()->MarketingRecoveryInventoryProof.verifyPrepareInventoryResponse(request,response,"agent-prepare",
                publicKey,Instant.ofEpochSecond(request.request().expiresAt()))).isInstanceOf(RuntimeException.class);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        var service=new MarketingPrepareInventory(jdbc,json);
        long cutoff=Instant.ofEpochSecond(request.request().expiresAt()).toEpochMilli();
        var before=tx.execute(ignored->service.read(request.request().scope(),cutoff));
        var after=tx.execute(ignored->service.read(request.request().scope(),cutoff));
        var row=MarketingPrepareInventory.reconcile(request.request(),before,after,verified);
        assertThat(row.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
        assertThat(row.missingRefs()).containsExactly(row.items().get(0).opaqueRef());
        assertThat(row.toString()).doesNotContain("mwd-publication","offline-publication");
        assertThat(MarketingPrepareInventory.reconcile(request.request(),before,ListHolder.EMPTY,verified).coverage())
                .isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
        var scope=request.request().scope();
        var foreign=new MarketingRecoveryInventoryProof.Scope(scope.company(),19,scope.outgoing(),scope.receiver(),
                scope.operator(),scope.assignment(),scope.assignmentVersion(),scope.dutyVersion(),scope.cutVersion(),scope.cutDigest());
        java.util.List<MarketingRecoveryInventoryProof.PrepareAnchor> foreignRows=tx.execute(ignored->service.read(foreign,cutoff));
        assertThat(foreignRows).isEmpty();
        String hash=jdbc.queryForObject("SELECT command_hash FROM marketing_publication_prepare_origin",String.class);
        jdbc.update("UPDATE marketing_publication_prepare_origin SET command_hash=?", "c".repeat(64));
        try {
            assertThat((Object)tx.execute(ignored->service.read(scope,cutoff))).isNull();
        } finally {
            jdbc.update("UPDATE marketing_publication_prepare_origin SET command_hash=?",hash);
        }
        var binding=jdbc.queryForObject("SELECT account_id FROM marketing_department_channel WHERE department_id=?",
                Long.class,scope.department());
        String changeGrant="""
                UPDATE marketing_department_channel_grant SET active=?
                WHERE account_id=? AND actor_user_id=? AND operation='PUBLISH'
                """;
        assertThat(jdbc.update(changeGrant,0,binding,scope.outgoing())).isOne();
        try {
            var noGrant=tx.execute(ignored->service.read(scope,cutoff));
            assertThat((Object)noGrant).isNull();
            assertThat(MarketingPrepareInventory.reconcile(request.request(),before,noGrant,verified).coverage())
                    .isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN);
        } finally {
            jdbc.update(changeGrant,1,binding,scope.outgoing());
        }
        // 同一原计划与已存待确认回执不能跨渠道绑版；真实恢复不补投。
        var changeBinding="UPDATE marketing_department_channel SET binding_version=binding_version+? WHERE account_id=?";
        assertThat(jdbc.update(changeBinding,1,binding)).isOne();
        try {
            var rebound=tx.execute(ignored->service.read(scope,cutoff));
            assertThat((Object)rebound).isNull();
        } finally {
            jdbc.update(changeBinding,-1,binding);
        }
        assertThat((Object)tx.execute(ignored->service.read(scope,cutoff))).isEqualTo(before);
        var choose=json.treeToValue(payload.path("receiptRequest"),MarketingRecoveryInventoryProof.PrepareReceiptRequest.class);
        var single=json.treeToValue(payload.path("receiptProof"),MarketingRecoveryInventoryProof.PrepareReceiptProof.class);
        var marketer=ServiceIdentityCrypto.decodePublicKey(payload.path("marketingKey").textValue());
        var observed=Instant.ofEpochSecond(single.observedAt());
        var selected=MarketingRecoveryInventoryProof.verifyPrepareReceiptRequest(choose,"marketing-prepare",marketer,observed);
        var item=MarketingRecoveryInventoryProof.verifyPrepareReceiptProof(choose,single,"agent-prepare",publicKey,observed);
        long selectedCutoff=Instant.ofEpochSecond(selected.request().expiresAt()).toEpochMilli();
        var selectedBefore=tx.execute(ignored->service.read(selected.request().scope(),selectedCutoff));
        var selectedAfter=tx.execute(ignored->service.read(selected.request().scope(),selectedCutoff));
        MarketingPrepareInventory.requirePrepareReceiptMatch(selected.request(),selectedBefore,selectedAfter,item);
        assertThatThrownBy(()->MarketingRecoveryInventoryProof.verifyPrepareReceiptProof(choose,single,"agent-prepare",
                publicKey,Instant.ofEpochSecond(selected.request().expiresAt()))).isInstanceOf(RuntimeException.class);
        var reusedRead=new MarketingRecoveryInventoryProof.PrepareReceiptRequest(selected,request.keyId(),request.signature());
        assertThatThrownBy(()->MarketingRecoveryInventoryProof.verifyPrepareReceiptRequest(reusedRead,"marketing-prepare",
                marketer,observed)).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.update(changeGrant,0,binding,scope.outgoing())).isOne();
        try {
            var afterRevoke=tx.execute(ignored->service.read(selected.request().scope(),selectedCutoff));
            assertThatThrownBy(()->MarketingPrepareInventory.requirePrepareReceiptMatch(selected.request(),
                    selectedBefore,afterRevoke,item)).isInstanceOf(RuntimeException.class);
        } finally {
            jdbc.update(changeGrant,1,binding,scope.outgoing());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_work_receipt",Integer.class)).isZero();
        var live=Path.of(file).resolveSibling("prepare-live-original-receipt");
        if (Files.isRegularFile(live)) {
            assertThat(jdbc.queryForList("""
                    SELECT receipt_ref FROM marketing_handoff_prepare_supplement_receipt
                    WHERE item_kind='PREPARE_WAIT' AND outgoing_id=42 AND receiver_id=43 AND reviewer_id=44
                    """,String.class)).containsExactly(Files.readString(live));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_prepare_supplement_receipt",Integer.class)).isOne();
            System.out.println("HANDOFF_PREPARE_NATIVE_LIVE_CASE_SAME_ACK_MYSQL_COLD_OK");
        }

        System.out.println("HANDOFF_PREPARE_RECEIPT_NEW_DUAL_CHALLENGE_COLD_NO_ACK_OK");
        System.out.println("HANDOFF_PREPARE_CURRENT_ORIGINAL_BINDING_AND_GRANT_COLD_OK");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_attempt",Integer.class)).isZero();
    }

    private static final class ListHolder {
        private static final java.util.List<MarketingRecoveryInventoryProof.PrepareAnchor> EMPTY=java.util.List.of();
    }
}
