package com.bkanent.interview.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.bkanent.interview.runtime.InterviewTurnReceiptService.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class InterviewTurnReceiptServiceTest {
    JdbcTemplate jdbc;
    DataSourceTransactionManager tx;
    InterviewRuntimeService runtime;
    InterviewTurnReceiptService a;
    InterviewTurnReceiptService b;
    AtomicLong current = new AtomicLong(1_800_000_000_000L);
    Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        public Instant instant() { return Instant.ofEpochMilli(current.get()); }
    };

    @BeforeEach void init() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:receipt" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        jdbc = new JdbcTemplate(ds);
        tx = new DataSourceTransactionManager(ds);
        jdbc.execute("CREATE TABLE interview_session(id bigint primary key, deleted int not null)");
        jdbc.execute("CREATE TABLE interview_turn(id bigint AUTO_INCREMENT PRIMARY KEY, session_id bigint, idempotency_key varchar(64), role varchar(16), sanitized_content varchar(8000), probe_move varchar(16), deleted int default 0)");
        jdbc.execute("""
            CREATE TABLE interview_turn_receipt(session_id bigint, request_key VARCHAR_IGNORECASE(61), actor_id bigint,
                input_hash varchar(64), receipt_status varchar(24), reply varchar(8000), closed boolean,
                error_code varchar(48), accepted_at_ms bigint, receipt_origin varchar(24) default 'NATIVE' not null,
                source_input_turn_id bigint, source_reply_turn_id bigint, source_reply_hash varchar(64), external_participant_id varchar(36), primary key(session_id, request_key))
            """);
        jdbc.execute("INSERT INTO interview_session VALUES (1,0),(2,0)");
        runtime = mock(InterviewRuntimeService.class);
        a = new InterviewTurnReceiptService(jdbc, tx, runtime, clock);
        b = new InterviewTurnReceiptService(jdbc, tx, runtime, clock);
    }

    @Test void durableClaimVisibleBeforeWorkAndExactClosedReceiptReplaysAcrossServiceInstances() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch unblock = new CountDownLatch(1);
        when(runtime.handleRespondentTurn(1L, "原现场回答", "turn-A")).thenAnswer(inv -> {
            entered.countDown();
            if (!unblock.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
            jdbc.update("INSERT INTO interview_turn(session_id,idempotency_key) VALUES (1,'turn-A')");
            // 关场不能靠 move 名称猜；ADVANCE 也可能完成实际收尾。
            return new InterviewRuntimeService.TurnResult("原回应", "ADVANCE", true);
        });
        var work = Executors.newSingleThreadExecutor();
        try {
            var result = work.submit(() -> a.submit(1L, 7, "turn-A", "原现场回答", () -> null));
            assertThat(entered.await(8, TimeUnit.SECONDS)).isTrue();
            assertThat(b.read(1L, "turn-A").status()).isEqualTo(PROCESSING);
            assertThat(b.read(1L, "turn-A").closed()).isFalse();
            assertThat(b.read(2L, "turn-A")).isNull();
            assertThat(b.submit(1L, 7, "turn-A", "原现场回答", () -> null).status()).isEqualTo(PROCESSING);
            assertThatThrownBy(() -> b.submit(1L, 7, "turn-A", "错内容", () -> null))
                    .isInstanceOf(InterviewTurnReceiptService.Conflict.class);
            assertThatThrownBy(() -> b.submit(1L, 8, "turn-A", "原现场回答", () -> null))
                    .isInstanceOf(InterviewTurnReceiptService.Conflict.class);
            assertThatThrownBy(() -> b.read(1L, "turn-a")).isInstanceOf(InterviewTurnReceiptService.Conflict.class);
            // 观察到期≠原执行已终止；同确切键不得重新执行，原执行仍可交付迟到的结果。
            current.addAndGet(120_001L);
            assertThat(b.read(1L, "turn-A").status()).isEqualTo(OUTCOME_UNKNOWN);
            assertThat(b.submit(1L, 7, "turn-A", "原现场回答", () -> null).status()).isEqualTo(OUTCOME_UNKNOWN);
            unblock.countDown();
            var original = result.get(8, TimeUnit.SECONDS);
            assertThat(original.status()).isEqualTo(COMPLETED);
            assertThat(original.closed()).isTrue();
            assertThat(b.read(1L, "turn-A")).isEqualTo(original);
            assertThat(b.submit(1L, 7, "turn-A", "原现场回答", () -> null)).isEqualTo(original);
            verify(runtime, times(1)).handleRespondentTurn(1L, "原现场回答", "turn-A");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM interview_turn", Long.class)).isEqualTo(1L);
        } finally {
            unblock.countDown();
            work.shutdownNow();
        }
    }

    @Test void waitAndProvedRollbackPersistAndDoNotReplay() {
        when(runtime.handleRespondentTurn(1L, "话未说完", "wait-A")).thenAnswer(inv -> {
            jdbc.update("INSERT INTO interview_turn(session_id,idempotency_key) VALUES (1,'wait-A:in')");
            return new InterviewRuntimeService.TurnResult("", "WAIT", false);
        });
        var wait = a.submit(1L, 7, "wait-A", "话未说完", () -> null);
        assertThat(wait.status()).isEqualTo(WAIT);
        assertThat(b.read(1L, "wait-A")).isEqualTo(wait);
        assertThat(b.submit(1L, 7, "wait-A", "话未说完", () -> null)).isEqualTo(wait);
        when(runtime.handleRespondentTurn(1L, "原输入", "failed-A")).thenAnswer(inv -> {
            jdbc.update("INSERT INTO interview_turn(session_id,idempotency_key) VALUES (1,'failed-A:in')");
            throw new IllegalStateException("敏感异常内容不允许流向回执");
        });
        var failed = a.submit(1L, 7, "failed-A", "原输入", () -> null);
        assertThat(failed.status()).isEqualTo(FAILED);
        assertThat(failed.publicView()).doesNotContainValue("敏感异常内容不允许流向回执");
        assertThat(b.read(1L, "failed-A")).isEqualTo(failed);
        assertThat(b.submit(1L, 7, "failed-A", "原输入", () -> null)).isEqualTo(failed);
        assertThat(jdbc.queryForList("SELECT idempotency_key FROM interview_turn", String.class))
                .containsExactly("wait-A:in");
        verify(runtime, times(1)).handleRespondentTurn(1L, "话未说完", "wait-A");
        verify(runtime, times(1)).handleRespondentTurn(1L, "原输入", "failed-A");
    }

    @Test void staleProcessingAndLegacyIncompleteAreUnknownButNeverExecuteAgain() {
        jdbc.update("""
            INSERT INTO interview_turn_receipt(session_id,request_key,actor_id,input_hash,receipt_status,accepted_at_ms)
            VALUES(1,'interrupted',7,'0000000000000000000000000000000000000000000000000000000000000000','PROCESSING',?)
            """, current.get());
        jdbc.update("INSERT INTO interview_turn(session_id,idempotency_key) VALUES (1,'legacy-A:in')");
        assertThat(b.read(1L, "interrupted").status()).isEqualTo(PROCESSING);
        current.addAndGet(120_001L);
        assertThat(b.read(1L, "interrupted").status()).isEqualTo(OUTCOME_UNKNOWN);
        var refused = a.submit(1L, 7, "legacy-A", "旧输入", () -> null);
        assertThat(refused.status()).isEqualTo(FAILED);
        assertThat(refused.errorCode()).isEqualTo("INTERVIEW_TURN_LEGACY_READ_ONLY");
        assertThat(b.read(1L, "legacy-A")).isNull();
        verifyNoInteractions(runtime);
    }
    @Test void migratedCoreSharesCanonicalGetButCannotBeReplayedOrInventCloseOrBinding() throws Exception {
        jdbc.update("""
            INSERT INTO interview_turn(id,session_id,idempotency_key,role,sanitized_content,probe_move)
            VALUES (21,1,'old-close:in','RESPONDENT','历史脱敏输入',NULL),
                   (22,1,'old-close','INTERVIEWER','原已存回复','CLOSE'),
                   (23,1,'old-advance:in','RESPONDENT','历史脱敏输入',NULL),
                   (24,1,'old-advance','INTERVIEWER','原历史应答','ADVANCE'),
                   (25,1,'old-input:in','RESPONDENT','历史脱敏输入',NULL)
            """);
        migrateFixture("old-close", COMPLETED, true, 21, 22, "原已存回复");
        migrateFixture("old-advance", OUTCOME_UNKNOWN, null, 23, 24, "原历史应答");
        migrateFixture("old-input", OUTCOME_UNKNOWN, null, 25, null, null);
        assertThat(a.read(1L, "old-close").status()).isEqualTo(COMPLETED);
        assertThat(a.read(1L, "old-close").closed()).isTrue();
        assertThat(a.read(1L, "old-close").reply()).isEqualTo("原已存回复");
        var uncertain = b.read(1L, "old-advance");
        assertThat(uncertain.status()).isEqualTo(OUTCOME_UNKNOWN);
        assertThat(uncertain.closed()).isNull();
        assertThat(uncertain.reply()).isEqualTo("原历史应答");
        var onlyInput = a.read(1L, "old-input");
        assertThat(onlyInput.status()).isEqualTo(OUTCOME_UNKNOWN);
        var json = new ObjectMapper().valueToTree(onlyInput.publicView());
        assertThat(json.has("closed")).isTrue();
        assertThat(json.get("closed").isNull()).isTrue();
        assertThat(json.get("reply").asText()).isEmpty();
        for (String key : java.util.List.of("old-close", "old-advance", "old-input")) {
            var refused = a.submit(1L, 7, key, "无可信原参数的历史", () -> null);
            assertThat(refused.errorCode()).isEqualTo("INTERVIEW_TURN_LEGACY_READ_ONLY");
            assertThat(refused.reply()).isEmpty();
        }
        assertThatThrownBy(() -> a.read(1L, "OLD-close")).isInstanceOf(InterviewTurnReceiptService.Conflict.class);
        assertThat(a.read(2L, "old-close")).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM interview_turn_receipt WHERE actor_id IS NOT NULL OR input_hash IS NOT NULL OR accepted_at_ms IS NOT NULL", Long.class)).isZero();
        jdbc.update("UPDATE interview_turn SET sanitized_content='资料已变化' WHERE id=22");
        assertThatThrownBy(() -> a.read(1L, "old-close")).isInstanceOf(DataIntegrityViolationException.class);
        verifyNoInteractions(runtime);
    }

    private void migrateFixture(String key, InterviewTurnReceiptService.Status status,
                                Boolean closed, int input, Integer reply, String text) throws Exception {
        String digest = text == null ? null : java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        jdbc.update("""
            INSERT INTO interview_turn_receipt(session_id,request_key,receipt_origin,receipt_status,closed,error_code,
                 source_input_turn_id,source_reply_turn_id,source_reply_hash)
            VALUES (1,?,'MIGRATED_HISTORY',?,?,?,?,?,?)
            """, key, status.name(), closed, status == OUTCOME_UNKNOWN ? "INTERVIEW_TURN_OUTCOME_UNKNOWN" : null,
                input, reply, digest);
    }
}
