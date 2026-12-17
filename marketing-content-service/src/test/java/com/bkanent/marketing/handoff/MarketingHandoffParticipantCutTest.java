package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HandoffFinalizeCaseEvidence;
import com.bkanent.common.authz.ListingDraftItemsEvidence;
import com.bkanent.common.authz.MarketingHandoffEffectiveMove;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import static org.junit.jupiter.api.Assertions.*;

class MarketingHandoffParticipantCutTest {
    @Test void newExactCutFreezesOnceAndRejectsDriftWithoutBackfill() throws Exception {
        var db=new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc=new JdbcTemplate(db);
            jdbc.execute("SET MODE MySQL");
            for (String file:List.of("20261211_marketing_handoff_evidence.sql","20261212_marketing_handoff_joint_cut.sql",
                    "20261217_marketing_handoff_participant_cut.sql","20261217_marketing_handoff_move_case.sql")) {
                jdbc.execute(Files.readString(Path.of("../sql/migrations",file)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                        .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin",""));
            }
            var now=Instant.parse("2026-12-17T02:00:00Z");
            var clock=Clock.fixed(now,ZoneOffset.UTC);
            var ledger=new MarketingHandoffEvidenceLedger(jdbc,clock);
            var originEvent=UUID.randomUUID(); var caseRef=UUID.randomUUID();
            ledger.recordCanonical(MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT,0,
                    new MarketingHandoffEvidenceLedger.Subject(50,101,102,4002),104,MarketingHandoffEffectiveMove.assignmentCode(originEvent,1),now.minusSeconds(20),now.plusSeconds(200));
            ledger.recordCanonical(MarketingHandoffEvidenceLedger.Kind.DUTY,0,
                    new MarketingHandoffEvidenceLedger.Subject(50,0,102,4002),105,MarketingHandoffEffectiveMove.dutyCode(originEvent),now.minusSeconds(20),now.plusSeconds(200));
            var a=ledger.latest(MarketingHandoffEvidenceLedger.canonicalKey(MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT,50,101)).orElseThrow();
            var d=ledger.latest(MarketingHandoffEvidenceLedger.canonicalKey(MarketingHandoffEvidenceLedger.Kind.DUTY,50,102)).orElseThrow();
            var assignment=a.key().ref();
            String digest="a".repeat(64);
            jdbc.update("INSERT INTO marketing_handoff_joint_cut VALUES (?,701,1,'{}','{}',?,?)",assignment.toString(),digest,Timestamp.from(now));
            var scope=new HandoffFinalizeCaseEvidence.Case(50,701,101,102,103,104,assignment,a.version(),d.version(),1,
                    digest,UUID.randomUUID(),now.getEpochSecond(),now.plusSeconds(10).getEpochSecond());
            var keys=KeyPairGenerator.getInstance("Ed25519"); var marketing=keys.generateKeyPair(); var auth=keys.generateKeyPair();
            var department=HandoffFinalizeCaseEvidence.issueDepartment(scope,"m",marketing.getPrivate());
            var original=new HandoffFinalizeCaseEvidence.FrozenStore(881,55,3,1881,"2026-12-17");
            var grant=UUID.randomUUID();
            var permit=HandoffFinalizeCaseEvidence.issueMovedCustomerAssetReadPermit(department,original,grant,1,1,
                    now.getEpochSecond(),now.plusSeconds(5).getEpochSecond(),"a",auth.getPrivate());
            var item=new ListingDraftItemsEvidence.Item("b".repeat(64),"c".repeat(64));
            var cut=new MarketingHandoffParticipantCut(jdbc,clock,now.minusSeconds(60));
            cut.bindVerified(scope,permit,List.of(item));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_participant_cut",Integer.class));
            // 本测试种入一次调店的封存形状；真实指派写入在 Station 和 2750 测试单独验证。
            jdbc.update("INSERT INTO marketing_handoff_move_case VALUES (?,?,50,101,881,1882,102,'ASSIGNMENT',?,1,'DUTY',?,1,104,105,?,?)",
                    originEvent.toString(),caseRef.toString(),assignment.toString(),d.key().ref().toString(),"d".repeat(64),Timestamp.from(now.minusSeconds(5)));
            cut.bindVerified(scope,permit,List.of(item));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_participant_cut",Integer.class));
            jdbc.update("UPDATE marketing_handoff_move_case SET original_membership_id=1881 WHERE case_ref=?",caseRef.toString());
            var miss=new MarketingHandoffParticipantCut(jdbc,clock,now.plusSeconds(1));
            miss.bindVerified(scope,permit,List.of(item));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_handoff_participant_cut",Integer.class));
            cut.bindVerified(scope,permit,List.of(item));
            var first=jdbc.queryForList("SELECT * FROM marketing_handoff_participant_cut");
            assertEquals(1,first.size());
            assertEquals(881L,jdbc.queryForObject("SELECT original_store_id FROM marketing_handoff_participant_cut",Long.class));
            assertEquals(1881L,jdbc.queryForObject("SELECT original_membership_id FROM marketing_handoff_participant_cut",Long.class));
            assertEquals(55L,jdbc.queryForObject("SELECT original_business_store_id FROM marketing_handoff_participant_cut",Long.class));
            assertEquals("b".repeat(64)+":"+"c".repeat(64),jdbc.queryForObject("SELECT opaque_items FROM marketing_handoff_participant_cut",String.class));
            var frozen=cut.readForMember(caseRef,1,50,101);
            assertEquals(frozen,cut.readForMember(caseRef,1,50,102));
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,
                    assertThrows(AuthzException.class,()->cut.readForMember(assignment,1,50,102)).code());
            assertThrows(AuthzException.class,()->cut.readForMember(caseRef,1,50,999));
            assertThrows(AuthzException.class,()->cut.readForMember(caseRef,2,50,102));
            jdbc.update("UPDATE marketing_handoff_participant_cut SET projection_digest=?","f".repeat(64));
            assertThrows(AuthzException.class,()->cut.readForMember(caseRef,1,50,102));
            jdbc.update("UPDATE marketing_handoff_participant_cut SET projection_digest=?",frozen.projectionDigest());
            assertEquals(first,jdbc.queryForList("SELECT * FROM marketing_handoff_participant_cut"));
            var laterPermit=HandoffFinalizeCaseEvidence.issueMovedCustomerAssetReadPermit(department,original,grant,1,1,
                    now.getEpochSecond(),now.plusSeconds(5).getEpochSecond(),"a",auth.getPrivate());
            cut.bindVerified(scope,laterPermit,List.of(item));
            assertEquals(first,jdbc.queryForList("SELECT * FROM marketing_handoff_participant_cut"));
            assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->cut.bindVerified(scope,permit,List.of(
                    new ListingDraftItemsEvidence.Item("b".repeat(64),"d".repeat(64))))).code());
            jdbc.update("INSERT INTO marketing_handoff_joint_cut VALUES (?,701,2,'{}','{}',?,?)",assignment.toString(),"f".repeat(64),Timestamp.from(now));
            assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->cut.bindVerified(scope,permit,List.of(item))).code());
            assertThrows(AuthzException.class,()->cut.readForMember(caseRef,1,50,102));
            assertEquals(first,jdbc.queryForList("SELECT * FROM marketing_handoff_participant_cut"));
        } finally { db.shutdown(); }
    }
}
