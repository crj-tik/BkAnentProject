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

class MarketingClickInventoryNativeTest {
    @Test
    void coldReadsExactCurrentWaitingAndUnknownWithoutUsingSupersededClickOrPosting() throws Exception {
        var file=System.getenv("BK_CLICK_ENUM_PROOF_FILE");
        org.junit.jupiter.api.Assumptions.assumeTrue(file!=null);
        String port=System.getenv("BK_PREPARE_ORIGIN_MYSQL_PORT");
        assertThat(port).matches("[0-9]{1,5}");
        var ds=new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+port+"/bk_marketing?sslMode=DISABLED&allowPublicKeyRetrieval=true",
                "bk_publication_marketing_probe",System.getenv("BK_PREPARE_ORIGIN_MYSQL_SECRET"));
        var jdbc=new JdbcTemplate(ds);
        assertThat(jdbc.queryForObject("SELECT nonce FROM bk_publication_prepare_fixture",String.class))
                .isEqualTo(System.getenv("BK_PREPARE_ORIGIN_FIXTURE"));
        var json=new ObjectMapper();
        var live=java.nio.file.Path.of(file).resolveSibling("external-live-original-receipt");
        if (java.nio.file.Files.isRegularFile(live)) {
            var expected=json.readTree(live.toFile());
            assertThat(jdbc.queryForList("""
                    SELECT receipt_ref FROM marketing_handoff_work_receipt WHERE item_kind='EXTERNAL_RESULT'
                    AND receiver_id=43 AND issued_by=44 AND work_ref=? AND receipt_ref IS NOT NULL
                    """,String.class,expected.path("attempt").textValue())).containsExactly(expected.path("ack").textValue());
            assertThat(jdbc.queryForObject("""
                    SELECT receipt_id FROM marketing_publication_delivery_attempt
                    WHERE attempt_id=? AND status='OUTCOME_UNKNOWN' AND external_id IS NULL AND attempt_version=3
                    """,String.class,expected.path("attempt").textValue())).isEqualTo(expected.path("original").textValue());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_verification",Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_publication_delivery_resend",Integer.class)).isZero();
            System.out.println("HANDOFF_EXTERNAL_UNKNOWN_REAL_ONE_ORIGINAL_ACK_COLD_OK");
        }
        var payload=json.readTree(Files.readString(Path.of(file)));
        var request=json.treeToValue(payload.path("request"),MarketingRecoveryInventoryProof.RequestProof.class);
        var response=json.treeToValue(payload.path("reply"),MarketingRecoveryInventoryProof.ClickProof.class);
        var key=ServiceIdentityCrypto.decodePublicKey(payload.path("key").textValue());
        // 回看原签字节与冷库账；旧签即使账相同也不能成为当前权限。
        var verified=MarketingRecoveryInventoryProof.verifyClickInventoryResponse(request,response,"agent-click",key,
                Instant.ofEpochSecond(response.observedAt()));
        assertThatThrownBy(()->MarketingRecoveryInventoryProof.verifyClickInventoryResponse(request,response,"agent-click",key,
                Instant.ofEpochSecond(request.request().expiresAt()))).isInstanceOf(RuntimeException.class);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        var service=new MarketingClickInventory(jdbc,json);
        var original=request.request();
        long cutoff=Instant.ofEpochSecond(original.expiresAt()).toEpochMilli();
        var before=tx.execute(ignored->service.read(original.scope(),cutoff));
        var after=tx.execute(ignored->service.read(original.scope(),cutoff));
        assertThat(before).hasSize(2);
        var rows=MarketingClickInventory.reconcile(original,before,after,verified);
        assertThat(rows).hasSize(2).allSatisfy(row->{
            assertThat(row.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.EXACT_ITEMS);
            assertThat(row.items()).hasSize(1);
            assertThat(row.missingRefs()).containsExactly(row.items().get(0).opaqueRef());
            assertThat(row.toString()).doesNotContain("mwd-enum-wait","mwd-publication","native-click-unknown");
        });
        String hash=jdbc.queryForObject("""
                SELECT command_hash FROM marketing_publication_click_origin WHERE admission_kind='ATTEMPT_CLAIM'
                """,String.class);
        jdbc.update("UPDATE marketing_publication_click_origin SET command_hash=? WHERE admission_kind='ATTEMPT_CLAIM'","c".repeat(64));
        try {
            var drift=tx.execute(ignored->service.read(original.scope(),cutoff));
            assertThat(MarketingClickInventory.reconcile(original,before,drift,verified)).allSatisfy(row->
                    assertThat(row.coverage()).isEqualTo(MarketingHandoffReceiptAudit.SourceCoverage.UNPROVEN));
        } finally {
            jdbc.update("UPDATE marketing_publication_click_origin SET command_hash=? WHERE admission_kind='ATTEMPT_CLAIM'",hash);
        }
        assertThat(jdbc.queryForList("SELECT status FROM marketing_publication_delivery_attempt",String.class))
                .containsExactly("OUTCOME_UNKNOWN");
    }
}
