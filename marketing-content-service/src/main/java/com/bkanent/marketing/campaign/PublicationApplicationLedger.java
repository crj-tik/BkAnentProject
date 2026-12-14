package com.bkanent.marketing.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.bkanent.marketing.campaign.PublicationApplicationAuthorization.*;

/** 内部证据账本。调用方须提供可信、当前且确切的审批和账号事实；不是用户或审批入口。 */
final class PublicationApplicationLedger {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    PublicationApplicationLedger(DataSource source, Clock clock) {
        this.jdbc = new JdbcTemplate(source);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        this.clock = Objects.requireNonNull(clock);
    }

    Result accept(Input input, Reviewed reviewed, Map<UUID, UUID> grantReferences) {
        Objects.requireNonNull(input);
        Objects.requireNonNull(reviewed);
        var references = Map.copyOf(grantReferences);
        if (input.requestId().length() > 128) {
            throw new IllegalArgumentException("申请请求标识超出长度");
        }
        var scope = reviewed.scope();
        var scopeKey = digest(input.requestId());
        // 绑定确切审核事实而非授权选择；后续撤权或重新选择不改已经返回的结果。
        var fingerprint = digest(encode(new RequestFacts(input, reviewed)));
        var applicationId = UUID.randomUUID();
        return Objects.requireNonNull(transactions.execute(status -> {
            // 先用唯一请求占位串行化；占位及终态同事务提交，异常时不会留下半张申请。
            jdbc.update("""
                    INSERT INTO marketing_v2_publication_application
                        (company_id, applicant_user_id, request_key, request_fingerprint, application_id, state)
                    VALUES (?,?,?,?,?,'PENDING')
                    ON DUPLICATE KEY UPDATE application_id = application_id
                    """, scope.companyId(), scope.applicantUserId(), scopeKey, fingerprint, applicationId.toString());
            var row = jdbc.queryForObject("""
                    SELECT application_id, request_fingerprint, state, outcome_json
                    FROM marketing_v2_publication_application
                    WHERE company_id=? AND applicant_user_id=? AND request_key=? FOR UPDATE
                    """, (rs, index) -> new Row(UUID.fromString(rs.getString(1)), rs.getBytes(2), rs.getString(3),
                    rs.getString(4)), scope.companyId(), scope.applicantUserId(), scopeKey);
            if (row == null || !MessageDigest.isEqual(fingerprint, row.fingerprint())) {
                throw new IllegalArgumentException("同一申请请求不能换稿、换图、换目标或换渠道");
            }
            if ("ACCEPTED".equals(row.state())) {
                return decode(row.json(), Accepted.class);
            }
            if ("RETURNED_TO_DRAFT".equals(row.state())) {
                return decode(row.json(), Returned.class);
            }
            if (!"PENDING".equals(row.state()) || !applicationId.equals(row.applicationId())) {
                throw new IllegalStateException("申请占位没有归属当前事务");
            }
            var current = readAndLockGrants(reviewed, references);
            // 所有候选授权锁定后再取时间，防止等待锁期间到期或撤权还被写成通过。
            var now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
            var decision = evaluate(input, reviewed, new GrantSnapshot(scope, now, current));
            Result result;
            String state;
            if (decision instanceof ReadyForAtomicAcceptance complete) {
                result = new Accepted(applicationId, 1, complete);
                state = "ACCEPTED";
            } else {
                result = new Returned(((ReturnedToDraft) decision).unauthorizedMaterialIds());
                state = "RETURNED_TO_DRAFT";
            }
            if (jdbc.update("""
                    UPDATE marketing_v2_publication_application SET state=?, checked_at_ms=?, outcome_json=?
                    WHERE application_id=? AND state='PENDING'
                    """, state, now.toEpochMilli(), encode(result), applicationId.toString()) != 1) {
                throw new IllegalStateException("申请终态写入失败");
            }
            return result;
        }));
    }

    private Map<UUID, PublicationWorkGrantLedger.GrantEvidence> readAndLockGrants(Reviewed review,
                                                                                  Map<UUID, UUID> references) {
        var scope = review.scope();
        var result = new HashMap<UUID, PublicationWorkGrantLedger.GrantEvidence>();
        // 固定顺序加锁；不为额外引用或本人自用的独立作品读取无关授权。
        var materials = review.materials().stream()
                .filter(item -> item.creatorUserId() != scope.applicantUserId()
                        || item.origin().kind() != OriginKind.INDEPENDENT_CREATION)
                .map(Material::workUuid).distinct().filter(references::containsKey)
                .sorted((a, b) -> {
                    int byGrantId = references.get(a).compareTo(references.get(b));
                    return byGrantId == 0 ? a.compareTo(b) : byGrantId;
                }).toList();
        for (var work : materials) {
            var id = references.get(work);
            jdbc.query("""
                    SELECT grant_version, granted_at_ms, valid_from_ms, expires_at_ms, revoked_at_ms
                    FROM marketing_publication_work_grant
                    WHERE grant_id=? AND company_id=? AND grantee_user_id=? AND work_uuid=? AND channel=?
                    FOR UPDATE
                    """, rs -> {
                        if (rs.getObject("revoked_at_ms", Long.class) == null) {
                            Long expiry = rs.getObject("expires_at_ms", Long.class);
                            result.put(work, new PublicationWorkGrantLedger.GrantEvidence(id, rs.getLong("grant_version"),
                                    scope.applicantUserId(), work, scope.channel(),
                                    Instant.ofEpochMilli(rs.getLong("granted_at_ms")),
                                    Instant.ofEpochMilli(rs.getLong("valid_from_ms")),
                                    expiry == null ? null : Instant.ofEpochMilli(expiry)));
                        }
                    }, id.toString(), scope.companyId(), scope.applicantUserId(), work.toString(), scope.channel());
        }
        return result;
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("不能编码申请证据", e);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("不能读取已保存的申请证据", e);
        }
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("申请摘要算法不可用", e);
        }
    }

    private record RequestFacts(Input input, Reviewed approved) {
    }

    private record Row(UUID applicationId, byte[] fingerprint, String state, String json) {
    }

    sealed interface Result permits Accepted, Returned {
    }

    record Accepted(UUID applicationId, long applicationVersion, ReadyForAtomicAcceptance evidence) implements Result {
    }

    record Returned(List<UUID> unauthorizedMaterialIds) implements Result {
    }
}
