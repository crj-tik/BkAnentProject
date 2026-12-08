package com.bkanent.marketing.campaign;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Instant;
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
        var context = VerifiedDomainAuthorization.requireVerifiedContext().context();
        long actor = Long.parseLong(context.actorId());
        if (context.departmentId() == null) throw denied();
        boolean canManage = AuthzRequestScope.hasOperation(DepartmentPublicationAuthority.MANAGE);
        boolean canPublish = AuthzRequestScope.hasOperation(CampaignAuthorizationService.PLAN_CONFIRM);
        if (!canManage && !canPublish) throw denied();
        if (lossId == null || !lossId.matches("[0-9a-f-]{36}")) return Optional.empty();
        return ledger.find(lossId).filter(item -> {
            var use = item.use();
            if (use.departmentId() != context.departmentId()) return false;
            if (actor != use.originalPublisherId()) {
                var handoff = followUp.getIfUnique();
                if (handoff == null || handoff.currentRecipient(use).orElse(0) != actor) return false;
            }
            return (canPublish && scoped(use, DepartmentPublicationAuthority.Operation.PUBLISH))
                    || (canManage && scoped(use, DepartmentPublicationAuthority.Operation.MANAGE));
        }).map(item -> {
            AuthzRequestScope.requireCurrent();
            var use = item.use();
            return new Details(item.lossId(), item.lossRightId(), use.planId(), use.planVersion(), use.contentId(),
                    use.contentRevision(), use.imageUuid(), use.imageVersion(), use.platform(), use.accountId(),
                    item.lossInstant(), item.deadline(), item.status().name(), item.dispositionEvidence(), item.disposedAt());
        });
    }

    private boolean scoped(PublicationRightsDispositionLedger.ExactUse use, DepartmentPublicationAuthority.Operation operation) {
        try {
            return authority.require(use.accountId(), operation).version() == use.bindingVersion();
        } catch (CampaignDomainException denied) {
            return false;
        }
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    public record Details(String lossId, String rightId, String planId, long planVersion, String contentId, long contentRevision,
                          String imageUuid, long imageVersion, String platform, long accountId, Instant lostAt, Instant deadline,
                          String status, String evidence, Instant disposedAt) { }
}
