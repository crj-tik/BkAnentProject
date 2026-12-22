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
import java.util.Comparator;
import java.util.ArrayList;
import java.util.function.Supplier;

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
        return accept(input,reviewed,grantReferences,false,"1.0",()->null);
    }

    Result acceptVerified(Input input,Reviewed reviewed,Map<UUID,UUID> bodyReferences,String version,Supplier<Draft> returnToWorking) {
        if(reviewed.targetEvidence()==null)throw new IllegalArgumentException("缺少受签站内目标");
        return accept(input,reviewed,bodyReferences,true,version,returnToWorking);
    }

    private Result accept(Input input, Reviewed reviewed, Map<UUID, UUID> grantReferences,
                          boolean resolveImages,String version,Supplier<Draft> returnToWorking) {
        final boolean contract2="2.0".equals(version);
        if (!contract2 && !"1.0".equals(version)) throw new IllegalArgumentException("未知申请合同版本");
        Objects.requireNonNull(input);
        Objects.requireNonNull(reviewed);
        var references = Map.copyOf(grantReferences);
        if (input.requestId().length() > 128) {
            throw new IllegalArgumentException("申请请求标识超出长度");
        }
        var scope = reviewed.scope();
        var scopeKey = digest(input.requestId());
        // 绑定确切审核事实而非授权选择；后续撤权或重新选择不改已经返回的结果。
        // 唯一请求范围与旧版相同，摘要分域：回退旧包也不能把 2.0 原件当作 1.0 重新受理。
        var facts = encode(new RequestFacts(input, reviewed));
        var fingerprint = digest(contract2 ? "marketing-publication-application:2.0\n"+facts : facts);
        var applicationId = UUID.randomUUID();
        return Objects.requireNonNull(transactions.execute(status -> {
            // 先用唯一请求占位串行化；占位及终态同事务提交，异常时不会留下半张申请。
            if (contract2) jdbc.update("""
                    INSERT INTO marketing_v2_publication_application
                        (company_id,applicant_user_id,request_key,request_fingerprint,application_id,state,contract_version)
                    VALUES (?,?,?,?,?,'PENDING','2.0')
                    ON DUPLICATE KEY UPDATE application_id=application_id
                    """,scope.companyId(),scope.applicantUserId(),scopeKey,fingerprint,applicationId.toString());
            else jdbc.update("""
                    INSERT INTO marketing_v2_publication_application
                        (company_id, applicant_user_id, request_key, request_fingerprint, application_id, state)
                    VALUES (?,?,?,?,?,'PENDING')
                    ON DUPLICATE KEY UPDATE application_id = application_id
                    """, scope.companyId(), scope.applicantUserId(), scopeKey, fingerprint, applicationId.toString());
            var row = jdbc.queryForObject("""
                    SELECT application_id, request_fingerprint, state, outcome_json,%s
                    FROM marketing_v2_publication_application
                    WHERE company_id=? AND applicant_user_id=? AND request_key=? FOR UPDATE
                    """.formatted(contract2?"contract_version":"NULL"), (rs, index) -> new Row(UUID.fromString(rs.getString(1)), rs.getBytes(2), rs.getString(3),
                    rs.getString(4),rs.getString(5)), scope.companyId(), scope.applicantUserId(), scopeKey);
            if (row == null || !MessageDigest.isEqual(fingerprint, row.fingerprint()) || (contract2 && !"2.0".equals(row.version()))) {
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
            var locked = readAndLockGrants(reviewed,references,resolveImages);
            // 最后一把许可锁取得后才读时间；在当前同一事务筛掉刚到期或任何撤回的许可。
            var now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
            var current=new HashMap<UUID,PublicationWorkGrantLedger.GrantEvidence>();
            locked.forEach((id,grants)->grants.stream().filter(grant->!now.isBefore(grant.validFrom())
                    &&(grant.expiresAt()==null||now.isBefore(grant.expiresAt())))
                    .max(Comparator.comparing(PublicationWorkGrantLedger.GrantEvidence::expiresAt,
                            Comparator.nullsLast(Comparator.naturalOrder())))
                    .ifPresent(grant->current.put(id,grant)));
            var decision = evaluate(input, reviewed, new GrantSnapshot(scope, now, current));
            Result result;
            String state;
            if (decision instanceof ReadyForAtomicAcceptance complete) {
                result = new Accepted(applicationId, 1, complete);
                state = "ACCEPTED";
            } else {
                result = new Returned(((ReturnedToDraft) decision).unauthorizedMaterialIds(),returnToWorking.get());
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

    /** 只给当前投递边界读已封存的真实申请，不用历史授权重做受理，更不把退回件重开。 */
    StoredAcceptance readAccepted(UUID id,long company) {
        return jdbc.query("""
                SELECT applicant_user_id,checked_at_ms,outcome_json FROM marketing_v2_publication_application
                WHERE application_id=? AND company_id=? AND state='ACCEPTED'
                """,(rs,n)->{
                    String raw=rs.getString(3);
                    var value=decode(raw,Accepted.class);
                    var proof=value.evidence();
                    if(!id.equals(value.applicationId())||value.applicationVersion()!=1||proof==null
                            ||proof.source()==null||proof.targetEvidence()==null||proof.scope().companyId()!=company
                            ||proof.scope().applicantUserId()!=rs.getLong(1)||proof.checkedAt().toEpochMilli()!=rs.getLong(2))
                        throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
                    return new StoredAcceptance(value,java.util.HexFormat.of().formatHex(digest(raw)));
                },id.toString(),company).stream().findFirst().orElseThrow(()->new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED));
    }

    record StoredAcceptance(Accepted value,String digest) { }

    private Map<UUID,List<PublicationWorkGrantLedger.GrantEvidence>> readAndLockGrants(Reviewed review,
                                                Map<UUID,UUID> references,boolean resolveImages) {
        var scope=review.scope();
        var result=new HashMap<UUID,List<PublicationWorkGrantLedger.GrantEvidence>>();
        // 作品、许可主键固定排序；无证旧行、错受授人、渠道、作品及已撤回行均不能作为有效许可。
        for(var item:review.materials().stream().sorted(Comparator.comparing(Material::workUuid)).toList()) {
            var work=item.workUuid();var exact=references.get(work);
            if(review.unproved().contains(work)||(item.creatorUserId()==scope.applicantUserId()
                    &&item.origin().kind()==OriginKind.INDEPENDENT_CREATION))continue;
            if(exact==null&&(!resolveImages||item.slot()==Slot.BODY))continue;
            var params=new ArrayList<Object>(List.of(scope.companyId(),scope.applicantUserId(),work.toString(),scope.channel()));
            String predicate=exact==null?"":" AND g.grant_id=?";
            if(exact!=null)params.add(exact.toString());
            if(resolveImages&&item.slot()==Slot.BODY) {
                // 另一个人的正文只能用所引用作品确切正文版本的许可，不拿同 UUID 图片或模糊正文顶替。
                predicate+=" AND p.grant_source_ref=? AND p.granted_by_user_id=?";params.add("body:"+item.contentHash());params.add(item.creatorUserId());
            } else if(resolveImages) predicate+=" AND p.grant_source_ref NOT LIKE 'body:%'";
            result.put(work,jdbc.query("""
                SELECT g.grant_id,g.grant_version,g.granted_at_ms,g.valid_from_ms,g.expires_at_ms
                FROM marketing_publication_work_grant g JOIN marketing_publication_work_grant_proof p
                  ON p.grant_id=g.grant_id AND p.company_id=g.company_id AND p.granted_by_user_id=g.approver_user_id
                WHERE g.company_id=? AND g.grantee_user_id=? AND g.work_uuid=? AND g.channel=?
                  AND g.revoked_at_ms IS NULL AND p.revoked_at_ms IS NULL
                  AND p.grant_authority_version>0 AND CHAR_LENGTH(TRIM(p.grant_source_ref))>0
                """+predicate+" ORDER BY g.grant_id FOR UPDATE",(rs,n)->{
                    Long expiry=rs.getObject("expires_at_ms",Long.class);
                    return new PublicationWorkGrantLedger.GrantEvidence(UUID.fromString(rs.getString("grant_id")),
                            rs.getLong("grant_version"),scope.applicantUserId(),work,scope.channel(),
                            Instant.ofEpochMilli(rs.getLong("granted_at_ms")),Instant.ofEpochMilli(rs.getLong("valid_from_ms")),
                            expiry==null?null:Instant.ofEpochMilli(expiry));
                },params.toArray()));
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

    private record Row(UUID applicationId, byte[] fingerprint, String state, String json,String version) {
    }

    sealed interface Result permits Accepted, Returned {
    }

    record Accepted(UUID applicationId, long applicationVersion, ReadyForAtomicAcceptance evidence) implements Result {
    }

    record Returned(List<UUID> unauthorizedMaterialIds,Draft workingDraft) implements Result {
        Returned(List<UUID> ids){this(ids,null);}
    }
}
