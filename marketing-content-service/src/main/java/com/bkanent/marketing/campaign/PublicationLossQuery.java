package com.bkanent.marketing.campaign;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Operation;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.LossChannel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** The loss ID is a locator, never authority to another person's marketing history. */
@Service
public class PublicationLossQuery {
    private final PublicationRightsDispositionLedger ledger;
    private final DepartmentPublicationAuthority authority;
    private final ObjectProvider<PublicationLossWorker.ConfirmedFollowUp> followUp;

    PublicationLossQuery(PublicationRightsDispositionLedger ledger, DepartmentPublicationAuthority authority,
                         ObjectProvider<PublicationLossWorker.ConfirmedFollowUp> followUp) {
        this.ledger = ledger;
        this.authority = authority;
        this.followUp = followUp;
    }

    public Optional<Details> find(String lossId) {
        var caller = caller();
        if (lossId == null || !lossId.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")) return Optional.empty();
        return ledger.find(lossId).filter(item -> {
            var use = item.use();
            if (use.departmentId() != caller.department()) return false;
            if (caller.actor() != use.originalPublisherId()) {
                var handoff = followUp.getIfUnique();
                if (handoff == null || handoff.currentRecipient(use).orElse(0) != caller.actor()) return false;
            }
            return (caller.canPublish() && scoped(use, Operation.PUBLISH))
                    || (caller.canManage() && scoped(use, Operation.MANAGE));
        }).map(item -> {
            AuthzRequestScope.requireCurrent();
            return details(item);
        });
    }

    /** 只列本人历史；已确认的接手人另走逐项核实后的详情。 */
    public Page listMine(long accountId, String after, int limit) {
        var rows = list(accountId, after, limit, false);
        return new Page(rows.stream().limit(limit).map(PublicationLossQuery::details).toList(), next(rows, limit));
    }

    public InventoryPage openInventory(long accountId, String after, int limit) {
        var rows = list(accountId, after, limit, true);
        return new InventoryPage(rows.stream().limit(limit).map(item -> {
            var use = item.use();
            // 账本状态仅用来安排复核；该读取不重判连续失权或当前展示状态。
            return new OpenItem(item.lossId(), use.planId(), use.planVersion(), use.contentId(), use.contentRevision(),
                    use.imageUuid(), use.imageVersion(), use.attemptId(), use.receiptId(), item.lossInstant(), item.deadline(),
                    item.status().name(), "RECHECK_REQUIRED");
        }).toList(), next(rows, limit));
    }

    private List<PublicationRightsDispositionLedger.Loss> list(long accountId, String after, int limit, boolean openOnly) {
        var caller = caller();
        if (accountId < 1 || limit < 1 || limit > 50 || after == null
                || !after.isEmpty() && !after.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        var bound = caller.canPublish() ? binding(accountId, caller.department(), Operation.PUBLISH) : null;
        if (bound == null && caller.canManage()) bound = binding(accountId, caller.department(), Operation.MANAGE);
        if (bound == null) throw denied();
        var channel = bound.scope().channel();
        var rows = openOnly
                ? ledger.listPublisherOpenLosses(caller.actor(), caller.department(), channel.accountId(), channel.version(),
                        bound.scope().platform(), after, limit + 1)
                : ledger.listPublisherHistory(caller.actor(), caller.department(), channel.accountId(), channel.version(),
                        bound.scope().platform(), after, limit + 1);
        if (!bound.equals(binding(accountId, caller.department(), bound.operation()))) throw denied();
        AuthzRequestScope.requireCurrent();
        return rows;
    }

    private static String next(List<PublicationRightsDispositionLedger.Loss> rows, int limit) {
        return rows.size() > limit ? rows.get(limit - 1).lossId() : null;
    }

    private BoundChannel binding(long accountId, long departmentId, Operation operation) {
        try {
            var scope = authority.requireLossChannel(accountId, operation);
            var channel = scope.channel();
            return channel.active() && channel.accountId() == accountId && channel.departmentId() == departmentId
                    ? new BoundChannel(scope, operation) : null;
        } catch (CampaignDomainException unavailable) {
            return null;
        }
    }

    private static Caller caller() {
        var context = VerifiedDomainAuthorization.requireVerifiedContext().context();
        long actor = Long.parseLong(context.actorId());
        if (context.departmentId() == null) throw denied();
        boolean canManage = AuthzRequestScope.hasOperation(DepartmentPublicationAuthority.MANAGE);
        boolean canPublish = AuthzRequestScope.hasOperation(CampaignAuthorizationService.PLAN_CONFIRM);
        if (!canManage && !canPublish) throw denied();
        return new Caller(actor, context.departmentId(), canManage, canPublish);
    }

    private static Details details(PublicationRightsDispositionLedger.Loss item) {
        var use = item.use();
        return new Details(item.lossId(), item.lossRightId(), use.planId(), use.planVersion(), use.contentId(),
                use.contentRevision(), use.imageUuid(), use.imageVersion(), use.platform(), use.accountId(),
                use.externalId(), use.attemptId(), use.receiptId(), item.lossInstant(), item.deadline(), item.status().name(), item.dispositionEvidence(), item.disposedAt());
    }

    private boolean scoped(PublicationRightsDispositionLedger.ExactUse use, Operation operation) {
        var bound = binding(use.accountId(), use.departmentId(), operation);
        return bound != null && bound.scope().channel().version() == use.bindingVersion()
                && bound.scope().platform().equals(use.platform());
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    private record Caller(long actor, long department, boolean canManage, boolean canPublish) { }
    private record BoundChannel(LossChannel scope, Operation operation) { }
    public record Page(List<Details> items, String nextAfter) { }
    public record InventoryPage(List<OpenItem> items, String nextAfter) { }
    public record OpenItem(String lossId, String planId, long planVersion, String contentId, long contentRevision,
                           String imageUuid, long imageVersion, String attemptId, String receiptId,
                           Instant lostAt, Instant deadline, String status, String evidenceStatus) { }


    public record Details(String lossId, String rightId, String planId, long planVersion, String contentId, long contentRevision,
                          String imageUuid, long imageVersion, String platform, long accountId, String targetId, String attemptId,
                          String receiptId, Instant lostAt, Instant deadline,
                          String status, String evidence, Instant disposedAt) { }
}
