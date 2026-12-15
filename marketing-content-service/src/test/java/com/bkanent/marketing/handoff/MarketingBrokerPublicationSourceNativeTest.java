package com.bkanent.marketing.handoff;

import com.bkanent.common.a2a.workflow.MarketingRecoveryInventoryProof;
import com.bkanent.common.a2a.workflow.PublicationBrokerReadProof;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MarketingBrokerPublicationSourceNativeTest {
    @Test
    void consumesIndependentlySignedPhysicalColdRecordAgainstSameCaseOriginal() throws Exception {
        var file=System.getenv("BK_NATIVE_BROKER_PHYSICAL_READ");
        org.junit.jupiter.api.Assumptions.assumeTrue(file!=null);
        String port=System.getenv("BK_PREPARE_ORIGIN_MYSQL_PORT");
        assertThat(port).matches("[0-9]{1,5}");
        var ds=new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+port+"/bk_marketing?sslMode=DISABLED&allowPublicKeyRetrieval=true",
                "bk_publication_marketing_probe",System.getenv("BK_PREPARE_ORIGIN_MYSQL_SECRET"));
        var jdbc=new JdbcTemplate(ds);
        assertThat(jdbc.queryForObject("SELECT nonce FROM bk_publication_prepare_fixture",String.class))
                .isEqualTo(System.getenv("BK_PREPARE_ORIGIN_FIXTURE"));
        var json=new ObjectMapper();
        var raw=json.readTree(Files.readString(Path.of(file)));
        byte[] bytes=Base64.getDecoder().decode(raw.path("bytes").textValue());
        var topic=raw.path("topic").textValue();
        assertThat(topic).matches("bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}");
        String expectedAttempt=raw.path("key").textValue();
        var scope=new MarketingRecoveryInventoryProof.Scope(11,17,42,43,44,new UUID(11,42),1,1,1,"a".repeat(64));
        var wrongScope=new MarketingRecoveryInventoryProof.Scope(11,19,42,43,44,new UUID(11,42),1,1,1,"a".repeat(64));
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        var source=new MarketingBrokerPublicationSource(jdbc,json);
        var original=tx.execute(status->source.read(scope,expectedAttempt));
        assertThat(original).isNotNull();
        assertThat((Object)tx.execute(status->source.read(wrongScope,expectedAttempt))).isNull();
        var clock=Instant.now();
        var challenge=new MarketingRecoveryInventoryProof.Request(scope,UUID.randomUUID(),clock.getEpochSecond(),clock.getEpochSecond()+15);
        var channel=new PublicationBrokerReadProof.Channel("isolated-loopback-fixture",topic);
        var request=new PublicationBrokerReadProof.Request(challenge,channel,original);
        var gen=KeyPairGenerator.getInstance("Ed25519");
        var marketing=gen.generateKeyPair();
        var broker=gen.generateKeyPair();
        var signed=PublicationBrokerReadProof.request(request,"fixture-marketing",marketing.getPrivate(),clock);
        var reply=PublicationBrokerReadProof.issueFromPhysicalRead(signed,"fixture-marketing",marketing.getPublic(),channel,
                raw.path("broker").textValue(),raw.path("queue").intValue(),raw.path("offset").longValue(),raw.path("id").textValue(),
                expectedAttempt,topic,raw.path("tag").textValue(),bytes,"fixture-broker",broker.getPrivate(),clock,json);
        var physical=PublicationBrokerReadProof.verifyResponse(signed,reply,"fixture-broker",broker.getPublic(),clock);
        assertThat(physical.offset()).isZero();
        assertThat(physical.bodyHash()).isEqualTo(AuthzCanonicalHash.bodyHash(bytes));
        assertThat((Object)tx.execute(status->source.read(scope,expectedAttempt))).isEqualTo(original);
        assertThatThrownBy(()->PublicationBrokerReadProof.verifyResponse(signed,reply,"fixture-broker",marketing.getPublic(),clock))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->PublicationBrokerReadProof.verifyResponse(signed,reply,"fixture-broker",broker.getPublic(),clock.plusSeconds(15)))
                .isInstanceOf(RuntimeException.class);
        var drift=new PublicationBrokerReadProof.Physical(channel.brokerScope(),topic,physical.brokerName(),physical.queue(),
                physical.offset()+1,physical.messageId(),physical.messageKey(),physical.bodyHash());
        var tampered=new PublicationBrokerReadProof.Response(reply.requestHash(),drift,reply.observedAt(),reply.keyId(),reply.signature());
        assertThatThrownBy(()->PublicationBrokerReadProof.verifyResponse(signed,tampered,"fixture-broker",broker.getPublic(),clock))
                .isInstanceOf(RuntimeException.class);
        var altered=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(bytes);
        altered.put("receiptId",UUID.randomUUID().toString());
        assertThatThrownBy(()->PublicationBrokerReadProof.issueFromPhysicalRead(signed,"fixture-marketing",marketing.getPublic(),channel,
                physical.brokerName(),physical.queue(),physical.offset(),physical.messageId(),expectedAttempt,topic,
                raw.path("tag").textValue(),json.writeValueAsBytes(altered),"fixture-broker",broker.getPrivate(),clock,json))
                .isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForList("SELECT status FROM marketing_publication_delivery_attempt",String.class))
                .containsExactly("ENQUEUED");
    }
}
