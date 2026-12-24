package com.bkanent.interview.runtime;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.interview.engine.Sanitizer;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/** 原请求登记先独立提交；回复和本场话轮修改在同一个真实业务事务中完成。 */
@Service
public class InterviewTurnReceiptService {
    private static final long UNKNOWN_AFTER_MS = Duration.ofMinutes(2).toMillis();
    private final JdbcTemplate jdbc;
    private final InterviewRuntimeService runtime;
    private final TransactionTemplate transaction;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public InterviewTurnReceiptService(JdbcTemplate jdbc, PlatformTransactionManager transactions,
                                       InterviewRuntimeService runtime) {
        this(jdbc, transactions, runtime, Clock.systemUTC());
    }

    InterviewTurnReceiptService(JdbcTemplate jdbc, PlatformTransactionManager transactions,
                                InterviewRuntimeService runtime, Clock clock) {
        this.jdbc = jdbc;
        this.runtime = runtime;
        this.clock = clock;
        transaction = new TransactionTemplate(transactions);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public enum Status { PROCESSING, WAIT, COMPLETED, FAILED, OUTCOME_UNKNOWN }

    public record Receipt(String reqId, Status status, String reply, Boolean closed, String errorCode) {
        public Map<String, Object> publicView() {
            var data = new LinkedHashMap<String, Object>();
            data.put("reqId", reqId);
            data.put("status", status.name());
            data.put("reply", reply);
            data.put("closed", closed);
            if (errorCode != null) data.put("errorCode", errorCode);
            return data;
        }
    }

    private record Row(Receipt reply, Long actor, String hash, Long acceptedMs, String origin,
                       Long sourceInput, Long sourceReply, String sourceReplyHash) {
        boolean historical() { return "MIGRATED_HISTORY".equals(origin); }
    }
    private record Original(String role, String key, String sanitized, String move) { }
    private static final Set<String> CONFIRMED_MOVES = Set.of("CLOSE", "ACK_AND_SWITCH", "ANGLE", "OPEN_DRILL");

    public static final class Conflict extends RuntimeException { }
    private static final class WorkFailed extends RuntimeException {
        private final String code;
        WorkFailed(String code) { this.code = code; }
    }

    static boolean validNewKey(String key) {
        // 旧话轮原表键 64 字符；为原有的响应者 ":in" 后缀留出 3 位。
        return key != null && key.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,60}") && !Sanitizer.containsCredentialShape(key);
    }

    public Receipt read(Long session, String key) {
        if (!validNewKey(key)) return null;
        var row = find(session, key);
        if (row == null) return null;
        // 别名不能经旧话轮查询绕过新回执的确切原键。
        if (!row.reply().reqId().equals(key)) throw new Conflict();
        return row.historical() ? migratedView(session, row) : visible(row);
    }

    private Receipt migratedView(Long session, Row row) {
        // 迁移不伪造作者、原输入摘要或受理时点；只在原同场授权 GET 读取保存的真实脱敏应答。
        String key = row.reply().reqId();
        if (row.sourceInput() != null) {
            var input = jdbc.query("""
                SELECT role,idempotency_key FROM interview_turn WHERE id=? AND session_id=? AND deleted=0
                """, (rs, i) -> new Original(rs.getString(1), rs.getString(2), null, null),
                    row.sourceInput(), session);
            if (input.size() != 1 || !"RESPONDENT".equals(input.get(0).role())
                    || !(key + ":in").equals(input.get(0).key())) throw invalidMigrationEvidence();
        }
        Original output = null;
        if (row.sourceReply() != null) {
            var rows = jdbc.query("""
                SELECT role,idempotency_key,sanitized_content,probe_move FROM interview_turn
                WHERE id=? AND session_id=? AND deleted=0
                """, (rs, i) -> new Original(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                    row.sourceReply(), session);
            if (rows.size() != 1 || !"INTERVIEWER".equals(rows.get(0).role())
                    || !key.equals(rows.get(0).key())) throw invalidMigrationEvidence();
            output = rows.get(0);
        }
        String sanitized = output == null ? null : output.sanitized();
        if (!Objects.equals(row.sourceReplyHash(), sanitized == null ? null : sha(sanitized)))
            throw invalidMigrationEvidence();
        // 原 ADVANCE 可能收尾，也可能转下一题；只有确凿动作能认定完整结果。
        boolean proved = output != null && sanitized != null && output.move() != null && CONFIRMED_MOVES.contains(output.move());
        Status status = proved ? Status.COMPLETED : Status.OUTCOME_UNKNOWN;
        Boolean closed = proved ? Boolean.valueOf("CLOSE".equals(output.move())) : null;
        String code = proved ? null : "INTERVIEW_TURN_OUTCOME_UNKNOWN";
        if (status != row.reply().status() || !Objects.equals(closed, row.reply().closed())
                || !Objects.equals(code, row.reply().errorCode())) throw invalidMigrationEvidence();
        return new Receipt(key, status, sanitized == null ? "" : Sanitizer.redactCredentials(sanitized), closed, code);
    }

    private static DataIntegrityViolationException invalidMigrationEvidence() {
        return new DataIntegrityViolationException("Interview historical receipt evidence unavailable");
    }

    private Receipt visible(Row row) {
        Receipt view = row.reply();
        if (view.status() == Status.PROCESSING && clock.millis() - row.acceptedMs() >= UNKNOWN_AFTER_MS)
            return failure(view.reqId(), Status.OUTCOME_UNKNOWN, "INTERVIEW_TURN_OUTCOME_UNKNOWN");
        return view;
    }

    public Receipt submit(Long session, long actor, String key, String content, Supplier<String> validateCurrent) {
        if (!validNewKey(key)) return failure(key, Status.FAILED, "INTERVIEW_REQUEST_ID_INVALID");
        String clean = Sanitizer.redactCredentials(content);
        String hash = sha(clean);
        Row existing = find(session, key);
        if (existing != null) return replay(existing, key, actor, hash);

        // 原历史没有可信请求绑定，只允许迁入账本后 GET；连无法迁入的旧键也禁止发起新执行。
        if (legacyInputExists(session, key)) return legacyReadOnly(key);
        if (clean.isBlank()) return failure(key, Status.FAILED, "INTERVIEW_REQUEST_ID_INVALID");

        try {
            transaction.executeWithoutResult(tx -> jdbc.update("""
                INSERT INTO interview_turn_receipt(session_id,request_key,actor_id,input_hash,receipt_status,accepted_at_ms)
                VALUES (?,?,?,?,'PROCESSING',?)
                """, session, key, actor, hash, clock.millis()));
        } catch (DuplicateKeyException race) {
            Row original = find(session, key);
            if (original == null) return failure(key, Status.OUTCOME_UNKNOWN, "INTERVIEW_TURN_OUTCOME_UNKNOWN");
            return replay(original, key, actor, hash);
        }

        try {
            return transaction.execute(tx -> {
                // 仅锁本场；另一同键读不等待模型、也不重新执行。不同请求同时占用不排无界队列。
                var ids = jdbc.queryForList("SELECT id FROM interview_session WHERE id=? AND deleted=0 FOR UPDATE NOWAIT",
                        Long.class, session);
                if (ids.size() != 1) throw new WorkFailed("INTERVIEW_SESSION_NOT_FOUND");
                String denied = validateCurrent.get();
                if (denied != null) throw new WorkFailed(denied);
                InterviewRuntimeService.TurnResult output;
                try {
                    output = runtime.handleRespondentTurn(session, clean, key);
                } catch (AuthzException deniedNow) {
                    throw new WorkFailed("INTERVIEW_AUTHORIZATION_DENIED");
                } catch (RuntimeException failed) {
                    // 业务事务能明确回滚；仅记录受控错误码，不复制异常参数或文本。
                    throw new WorkFailed("INTERVIEW_TURN_FAILED");
                }
                Receipt complete = result(key, output);
                finish(session, key, actor, hash, complete);
                return complete;
            });
        } catch (WorkFailed failed) {
            var failure = failure(key, Status.FAILED, failed.code);
            return durableFailure(session, key, actor, hash, failure);
        } catch (DataAccessException | org.springframework.transaction.TransactionException uncertain) {
            // 锁等待/提交或连接异常不能证明执行结果；先读原回执，不当失败重跑。
            return durableFailure(session, key, actor, hash,
                    failure(key, Status.OUTCOME_UNKNOWN, "INTERVIEW_TURN_OUTCOME_UNKNOWN"));
        }
    }

    private Receipt durableFailure(Long session, String key, long actor, String hash, Receipt failed) {
        try {
            transaction.executeWithoutResult(tx -> jdbc.update("""
                UPDATE interview_turn_receipt SET receipt_status=?,error_code=?
                WHERE session_id=? AND request_key=? AND actor_id=? AND input_hash=? AND receipt_origin='NATIVE' AND receipt_status='PROCESSING'
                """, failed.status().name(), failed.errorCode(), session, key, actor, hash));
            Row proven = find(session, key);
            if (proven != null) return replay(proven, key, actor, hash);
        } catch (DataAccessException | org.springframework.transaction.TransactionException uncertain) {
            // 连库故障时绝不对未证明的失败或成功作确认。
        }
        return failure(key, Status.OUTCOME_UNKNOWN, "INTERVIEW_TURN_OUTCOME_UNKNOWN");
    }

    private void finish(Long session, String key, long actor, String hash, Receipt response) {
        if (jdbc.update("""
            UPDATE interview_turn_receipt SET receipt_status=?,reply=?,closed=?
            WHERE session_id=? AND request_key=? AND actor_id=? AND input_hash=? AND receipt_origin='NATIVE' AND receipt_status='PROCESSING'
            """, response.status().name(), response.reply(), response.closed(), session, key, actor, hash) != 1)
            throw new WorkFailed("INTERVIEW_TURN_FAILED");
    }

    private Receipt replay(Row row, String key, long actor, String hash) {
        // SQL 键不区分大小写不会产生第二笔写入；历史回执不通过 POST 回显。
        if (!row.reply().reqId().equals(key)) throw new Conflict();
        if (row.historical()) return legacyReadOnly(key);
        if (!Objects.equals(row.actor(), actor) || !Objects.equals(row.hash(), hash)) throw new Conflict();
        return visible(row);
    }

    private static Receipt legacyReadOnly(String key) {
        return failure(key, Status.FAILED, "INTERVIEW_TURN_LEGACY_READ_ONLY");
    }

    private Row find(Long session, String key) {
        var rows = jdbc.query("""
            SELECT request_key,actor_id,input_hash,receipt_status,reply,closed,error_code,accepted_at_ms,
                   receipt_origin,source_input_turn_id,source_reply_turn_id,source_reply_hash
            FROM interview_turn_receipt WHERE session_id=? AND request_key=?
            """, (rs, i) -> new Row(new Receipt(rs.getString(1), Status.valueOf(rs.getString(4)),
                     rs.getString(5) == null ? "" : Sanitizer.redactCredentials(rs.getString(5)),
                     "MIGRATED_HISTORY".equals(rs.getString(9)) ? rs.getObject(6, Boolean.class) : Boolean.valueOf(rs.getBoolean(6)),
                     rs.getString(7)), rs.getObject(2, Long.class), rs.getString(3),
                     rs.getObject(8, Long.class), rs.getString(9), rs.getObject(10, Long.class),
                     rs.getObject(11, Long.class), rs.getString(12)),
                session, key);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean legacyInputExists(Long session, String key) {
        Integer n = jdbc.queryForObject("""
            SELECT COUNT(*) FROM interview_turn
             WHERE session_id=? AND deleted=0 AND idempotency_key IN (?,?)
            """, Integer.class, session, key, key + ":in");
        return n != null && n > 0;
    }

    private static Receipt result(String key, InterviewRuntimeService.TurnResult output) {
        return new Receipt(key, "WAIT".equals(output.move()) ? Status.WAIT : Status.COMPLETED,
                output.reply() == null ? "" : Sanitizer.redactCredentials(output.reply()), output.sessionClosed(), null);
    }

    private static Receipt failure(String key, Status status, String error) {
        return new Receipt(key, status, "", false, error);
    }

    private static String sha(String clean) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(clean.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
