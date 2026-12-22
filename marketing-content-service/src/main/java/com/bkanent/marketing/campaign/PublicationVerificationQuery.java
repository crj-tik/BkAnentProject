package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

import static com.bkanent.marketing.campaign.CampaignAuthorizationService.PLAN_CONFIRM;
import static com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Operation.PUBLISH;

/** Read-only inventory of the original publisher's unresolved attempts; no review or send authority is issued. */
@Service
public class PublicationVerificationQuery {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private MarketingHrInternalCaseMq internalCaseMq;
    private final PublicationTargetHistory history;
    private final DepartmentPublicationAuthority authority;

    PublicationVerificationQuery(PublicationTargetHistory history, DepartmentPublicationAuthority authority) {
        this.history = history;
        this.authority = authority;
    }

    private static final String UUID = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";

    public Optional<CaseQueueReceipt> caseQueueReceiptForRevision(String draft, long revision) {
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        var context = AuthzRequestScope.requireCurrent().context();
        if (context.companyId() == null || context.departmentId() == null) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if (draft == null || !draft.matches("mtd-" + UUID) || revision < 1) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        long actor = AuthzRequestScope.actorId(), company = context.companyId(), department = context.departmentId();
        try {
            if(internalCaseMq!=null){
                var internal=internalCaseMq.readByOriginalDepartment(draft,revision);
                if(internal.isPresent()){
                    var v=internal.get();
                    return Optional.of(new CaseQueueReceipt(v.receiptId(),v.messageKey(),v.status(),false,v.originalDeadline()));
                }
            }
            var candidates = history.locateCaseQueueReceipt(actor, company, department, draft, revision);
            if (candidates.isEmpty()) return Optional.empty();
            if (candidates.size() != 1) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            var original = candidates.get(0);
            if (original.account() < 1 || original.binding() < 1
                    || original.decision() == null || !original.decision().matches("(?:mgd-)?" + UUID)) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
            // 保留原精确查回规则：仍要当前本人渠道授权、原绑定以及原首投账本，不能凭稿状态造回执。
            var receipt = caseQueueReceipt(original.account(), original.binding(), draft, original.decision())
                    .orElseThrow(() -> new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE));
            if (!receipt.queueMessageKey().equals(original.messageKey()) || !receipt.receiptId().equals(original.receiptId())
                    || !candidates.equals(history.locateCaseQueueReceipt(actor, company, department, draft, revision))) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
            if (scope(original.account(), "", 1).channel().version() != original.binding()) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            return Optional.of(receipt);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    public Optional<CaseQueueReceipt> caseQueueReceipt(long accountId, long expectedBindingVersion,
                                                        String draftId, String decisionId) {
        var original = scope(accountId, "", 1);
        if (expectedBindingVersion < 1 || draftId == null || !draftId.matches("mtd-" + UUID)
                || decisionId == null || !decisionId.matches("(?:mgd-)?" + UUID)) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        if (original.channel().version() != expectedBindingVersion) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        var key = CasePublicationQueueWorkflow.firstSendKey(accountId, draftId);
        try {
            var rows = history.caseQueueReceipt(original.actor(), original.department(), accountId,
                    original.channel().version(), draftId, decisionId, key);
            if (!original.equals(scope(accountId, "", 1))) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            if (rows.isEmpty()) return Optional.empty();
            if (rows.size() != 1) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            var row = rows.get(0);
            // 避免数据库排序规则把不规范的系列、稿号或决定当成同一条；已经外发的其他台账不是 MQ 回执。
            if (!key.taskId().equals(row.taskId()) || !key.messageId().equals(row.messageId())
                    || !VerifiedPublicationPort.Queue.LEDGER_PLATFORM.equals(row.platform())
                    || !draftId.equals(row.draftId()) || !decisionId.equals(row.decisionId()) || row.externalId() != null
                    || row.messageKey() == null || !row.messageKey().matches(UUID)
                    || row.receiptId() == null || !row.receiptId().matches(UUID) || row.status() == null) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
            // 历史回执与本次素材权分开，未知结果只作核对，不赋予发送或补投权限。
            String status = switch (row.status()) {
                case "ENQUEUED", "FAILED" -> row.status();
                case "PENDING", "CLAIMED", "OUTCOME_UNKNOWN" -> "QUEUE_OUTCOME_UNKNOWN";
                default -> throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            };
            return Optional.of(new CaseQueueReceipt(row.receiptId(), row.messageKey(), status, false));
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    public record CaseQueueReceipt(String receiptId,String queueMessageKey,String status,boolean externalPublished,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Instant originalDeadline) {
        public CaseQueueReceipt(String r,String k,String s,boolean e){this(r,k,s,e,null);}
    }

    public Page unverified(long accountId, String after, int limit) {
        var scope = scope(accountId, after, limit);
        var rows = history.unverified(scope.actor(), scope.department(), scope.channel().accountId(),
                scope.channel().version(), after, limit + 1);
        revalidate(scope.channel());
        var page = rows.stream().limit(limit).map(row -> new Item(row.attemptId(), row.receiptId(), row.attemptVersion(),
                row.planId(), row.planVersion(), row.contentId(), row.contentRevision(), row.recordedAt(),
                "OUTCOME_UNKNOWN")).toList();
        return new Page(page, rows.size() > limit ? page.get(page.size() - 1).attemptId() : null);
    }

    public CorrectedPage unlinkedNotPublished(long accountId, String after, int limit) {
        var scope = scope(accountId, after, limit);
        var rows = history.unlinkedNotPublished(scope.actor(), scope.department(), scope.channel().accountId(),
                scope.channel().version(), after, limit + 1);
        revalidate(scope.channel());
        var page = rows.stream().limit(limit).map(row -> new CorrectedItem(row.correctionId(), row.attemptId(),
                row.receiptId(), row.attemptVersion(), row.planId(), row.planVersion(), row.contentId(),
                row.contentRevision(), row.correctedAt(), "NOT_PUBLISHED")).toList();
        return new CorrectedPage(page, rows.size() > limit ? page.get(page.size() - 1).correctionId() : null);
    }

    // 仅内部盘点；不能充当正式交接清单、准许补投或签发核实结论。
    QueuePage unresolvedQueue(long accountId, String after, int limit) {
        var scope = scope(accountId, after, limit);
        try {
            var channel = scope.channel();
            var rows = history.unresolvedQueue(scope.actor(), scope.department(), channel.accountId(),
                    channel.version(), after, limit + 1);
            if (!scope.equals(scope(accountId, after, limit))) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var items = rows.stream().limit(limit).map(row -> new QueueItem(row.attemptId(), row.receiptId(),
                    row.attemptVersion(), row.planId(), row.planVersion(), row.contentId(), row.contentRevision(),
                    "QUEUE_OUTCOME_UNKNOWN")).toList();
            return new QueuePage(items, rows.size() > limit ? rows.get(limit - 1).attemptId() : null);
        } catch (DataAccessException unavailable) {
            // 台账获取失败必须显式失败，不能被上游当作没有未结项。
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    record QueueItem(String queueMessageKey, String receiptId, long attemptVersion, String planId,
                     long planVersion, String contentId, long contentRevision, String status) { }
    record QueuePage(List<QueueItem> items, String nextAfter) { }

    // 案例的预检不建计划；此读面给终审与原稿头的引用，不会把终审当成有效用权或明确确认。
    CasePage unconfirmedCases(long accountId, String after, int limit) {
        var scope = scope(accountId, after, limit);
        try {
            var channel = scope.channel();
            var rows = history.unconfirmedCases(scope.actor(), scope.department(), channel.accountId(),
                    channel.version(), after, limit + 1);
            var items = rows.stream().limit(limit).map(row -> {
                if (!matchesHash(row.previewHash(), row.packetHash()) || !matchesHash(row.bodyHash(), row.revisionHash())
                        || row.frozenHash() == null || !row.frozenHash().matches("[a-f0-9]{64}")) {
                    // 终审与冻结稿不一致不是「没有未结项」；明确阻断这一页，避免悄悄漏项。
                    throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                }
                return new CaseItem(row.decisionId(), row.draftId(), row.revision(), row.packetId(), row.previewHash(),
                        row.frozenHash(), "FINAL_APPROVAL_RECHECK_REQUIRED");
            }).toList();
            if (!scope.equals(scope(accountId, after, limit))) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            return new CasePage(items, rows.size() > limit ? rows.get(limit - 1).decisionId() : null);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    public Optional<GroupQueueLossView> groupQueueImageLosses(long accountId, String queueMessageKey) {
        var scope = scope(accountId, queueMessageKey, 1);
        if (queueMessageKey.isEmpty()) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        try {
            long now = Instant.now().getEpochSecond();
            var channel = scope.channel();
            var rows = history.groupQueueImageEvidence(scope.actor(), scope.department(), channel.accountId(),
                    channel.version(), queueMessageKey, now);
            if (!scope.equals(scope(accountId, queueMessageKey, 1))) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            return rows.isEmpty() ? Optional.empty() : Optional.of(projectGroupQueueLoss(rows, channel.accountId(), channel.version(), now));
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    public GroupQueueLossPage groupQueueImageLossPage(long accountId, String after, int limit) {
        var original = scope(accountId, after, limit);
        var channel = original.channel();
        long now = Instant.now().getEpochSecond();
        try {
            var rows = history.groupQueueImageLossPage(original.actor(), original.department(), channel.accountId(),
                    channel.version(), after, limit + 1, now);
            var byAttempt = new LinkedHashMap<String, List<PublicationTargetHistory.GroupQueueImageEvidence>>();
            for (var row : rows) {
                byAttempt.computeIfAbsent(row.messageKey(), key -> new ArrayList<>(2)).add(row);
            }
            var items = byAttempt.values().stream().limit(limit).map(parts -> {
                var item = projectGroupQueueLoss(parts, channel.accountId(), channel.version(), now);
                if (item.affectedImages().isEmpty()) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                return item;
            }).toList();
            if (!original.equals(scope(accountId, after, limit))) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            return new GroupQueueLossPage(items, byAttempt.size() > limit ? items.get(limit - 1).queueMessageKey() : null);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    /** 交接层复核公司、部门和在岗后，只在同一只读快照内读原双图回执，不使用本人分页。 */
    public static List<GroupQueueLossView> readGroupQueueLossHandoff(JdbcTemplate jdbc, long actor, long department, Instant asOf) {
        return readGroupQueueLossHandoff(jdbc, actor, department, asOf, null);
    }

    public static List<GroupQueueLossView> readGroupQueueLossForReceipt(JdbcTemplate jdbc, long actor, long department,
            Instant asOf, String key) {
        return readGroupQueueLossHandoff(jdbc, actor, department, asOf, QueueLossHandoffRead.receiptKey(key));
    }

    private static List<GroupQueueLossView> readGroupQueueLossHandoff(JdbcTemplate jdbc, long actor, long department,
            Instant asOf, String key) {
        QueueLossHandoffRead.require(jdbc, actor, department, asOf, key);
        final int attemptLimit = 500;
        long now = asOf.getEpochSecond();
        try {
            var byAttempt = new LinkedHashMap<String, List<PublicationTargetHistory.GroupQueueImageEvidence>>();
            for (var row : new PublicationTargetHistory(jdbc).groupQueueEvidenceForHandoff(actor, department, attemptLimit + 1, now, key)) {
                if (row.requesterUserId() != actor) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                byAttempt.computeIfAbsent(row.messageKey(), ignored -> new ArrayList<>(2)).add(row);
            }
            if (byAttempt.size() > attemptLimit) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return byAttempt.values().stream().map(parts -> {
                var first = parts.get(0);
                return projectGroupQueueLoss(parts, first.accountId(), first.bindingVersion(), now);
            }).filter(item -> !item.affectedImages().isEmpty()).toList();
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private static GroupQueueLossView projectGroupQueueLoss(List<PublicationTargetHistory.GroupQueueImageEvidence> rows,
            long accountId, long bindingVersion, long now) {
        if (accountId < 1 || bindingVersion < 1 || rows.size() != 2 || rows.get(0).position() != 1 || rows.get(1).position() != 2
                || rows.get(0).imageUuid().equals(rows.get(1).imageUuid())) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        var first = rows.get(0);
        var impacts = new ArrayList<GroupQueueImageLoss>();
        for (var row : rows) {
            if (row.accountId() != accountId || row.bindingVersion() != bindingVersion
                    || !first.messageKey().equals(row.messageKey()) || !first.receiptId().equals(row.receiptId())
                    || !first.decisionId().equals(row.decisionId()) || !first.groupId().equals(row.groupId())
                    || !first.draftId().equals(row.draftId()) || row.revision() != first.revision()
                    || row.requesterUserId() != first.requesterUserId()
                    || !matchesHash(row.queueGroupHash(), row.confirmedGroupHash()) || row.previewHash() == null
                    || row.previewHash().length != 32) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
            String part = AuthzCanonicalHash.bodyHash(String.join("\n", "trade-case:group-image-right:v1",
                    row.queueGroupHash(), Integer.toString(row.position()), row.candidateId(), row.imageUuid(),
                    Long.toString(row.imageVersion()), row.imageHash(), HexFormat.of().formatHex(row.previewHash()))
                    .getBytes(StandardCharsets.UTF_8));
            if (!part.equals(row.partHash())) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);

            // 只列确切许可已结束的图片。替代登记必须同源同位置同摘要，仍需核实，不复活原终审。
            boolean revokedFirst = row.revokedEpoch() != null && row.revokedEpoch() <= row.expiresEpoch();
            long ended = revokedFirst ? row.revokedEpoch() : row.expiresEpoch();
            if (ended > now) continue;
            impacts.add(new GroupQueueImageLoss(row.position(), row.imageUuid(), row.imageVersion(), row.rightId(),
                    Instant.ofEpochSecond(row.expiresEpoch()), Instant.ofEpochSecond(ended), revokedFirst ? "REVOKED" : "EXPIRED",
                    row.alternativeExists() ? "ALTERNATE_RIGHT_RECHECK_REQUIRED" : "NO_CURRENT_EXACT_RIGHT"));
        }
        return new GroupQueueLossView(first.messageKey(), first.receiptId(), first.requesterUserId(),
                accountId, bindingVersion, first.draftId(), first.revision(), first.groupId(),
                first.decisionId(), "ENQUEUED", "NOT_VERIFIED", List.copyOf(impacts));
    }

    public record GroupQueueLossPage(List<GroupQueueLossView> items, String nextAfter) { }

    public record GroupQueueLossView(String queueMessageKey, String receiptId, long requesterUserId, long accountId,
                                    long bindingVersion, String draftId, long revision, String groupId, String decisionId,
                                    String queueStatus, String externalStatus, List<GroupQueueImageLoss> affectedImages) { }

    public record GroupQueueImageLoss(int position, String imageUuid, long imageVersion, String originalRightId,
                                     Instant originalRightExpiresAt, Instant originalRightEndedAt, String lossReason,
                                     String coverageStatus) { }

    private static boolean matchesHash(String expected, byte[] digest) {
        return digest != null && digest.length == 32 && HexFormat.of().formatHex(digest).equals(expected);
    }

    record CaseItem(String decisionId, String draftId, long revision, String packetId, String previewHash,
                    String frozenHash, String status) { }
    record CasePage(List<CaseItem> items, String nextAfter) { }

    private ReadScope scope(long accountId, String after, int limit) {
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        var context = AuthzRequestScope.requireCurrent().context();
        if (context.departmentId() == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if (accountId < 1 || limit < 1 || limit > 50 || after == null || !after.isEmpty()
                && !after.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        return new ReadScope(Long.parseLong(context.actorId()), context.departmentId(), channel(accountId));
    }

    private void revalidate(DepartmentPublicationAuthority.Channel original) {
        if (!original.equals(channel(original.accountId()))) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
    }

    private DepartmentPublicationAuthority.Channel channel(long accountId) {
        try {
            return authority.require(accountId, PUBLISH);
        } catch (CampaignDomainException forbidden) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    public record Item(String attemptId, String receiptId, long attemptVersion, String planId, long planVersion,
                       String contentId, long contentRevision, Instant recordedAt, String status) { }
    public record Page(List<Item> items, String nextAfter) { }
    private record ReadScope(long actor, long department, DepartmentPublicationAuthority.Channel channel) { }
    public record CorrectedItem(String correctionId, String attemptId, String receiptId, long attemptVersion,
                                String planId, long planVersion, String contentId, long contentRevision,
                                Instant correctedAt, String status) { }
    public record CorrectedPage(List<CorrectedItem> items, String nextAfter) { }
}
