package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

import static com.bkanent.marketing.campaign.CampaignAuthorizationService.PLAN_CONFIRM;
import static com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Operation.PUBLISH;

/** Read-only inventory of the original publisher's unresolved attempts; no review or send authority is issued. */
@Service
public class PublicationVerificationQuery {
    private final PublicationTargetHistory history;
    private final DepartmentPublicationAuthority authority;

    PublicationVerificationQuery(PublicationTargetHistory history, DepartmentPublicationAuthority authority) {
        this.history = history;
        this.authority = authority;
    }

    public Page unverified(long accountId, String after, int limit) {
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        var context = AuthzRequestScope.requireCurrent().context();
        if (context.departmentId() == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if (accountId < 1 || limit < 1 || limit > 50 || after == null || !after.isEmpty()
                && !after.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        var channel = channel(accountId);
        var rows = history.unverified(Long.parseLong(context.actorId()), context.departmentId(), channel.accountId(),
                channel.version(), after, limit + 1);
        if (!channel.equals(channel(accountId))) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        AuthzRequestScope.requireOperation(PLAN_CONFIRM);
        var page = rows.stream().limit(limit).map(row -> new Item(row.attemptId(), row.receiptId(), row.attemptVersion(),
                row.planId(), row.planVersion(), row.contentId(), row.contentRevision(), row.recordedAt(),
                "OUTCOME_UNKNOWN")).toList();
        return new Page(page, rows.size() > limit ? page.get(page.size() - 1).attemptId() : null);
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
}
