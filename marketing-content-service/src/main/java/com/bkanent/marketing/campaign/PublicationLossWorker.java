package com.bkanent.marketing.campaign;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

import static com.bkanent.marketing.campaign.PublicationLossScanStore.Position;
import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.*;

/** Local scans only. A cursor locates work; the ledger establishes the loss and its deadline. */
@Component
@ConditionalOnProperty(prefix = "marketing.publication-loss", name = "worker-enabled", havingValue = "true")
class PublicationLossWorker {
    private static final Logger LOG = LoggerFactory.getLogger(PublicationLossWorker.class);
    private static final String RIGHTS = "rights";
    private static final String NOTICES = "notices";
    private static final String DISPLAY = "display";
    private static final Position START = new Position(0, null, "", "", "");

    private final PublicationLossScanStore positions;
    private final PublicationRightsReviewLedger rights;
    private final PublicationRightsDispositionLedger loss;
    private final ObjectProvider<PublicationLossNoticeSender> notices;
    private final ObjectProvider<OnSiteDisplay> display;
    private final ObjectProvider<ConfirmedFollowUp> followUp;
    private final JdbcTemplate jdbc;
    @Value("${marketing.publication-loss.external-notice-completion-enabled:false}")
    private boolean externalNoticeCompletionEnabled;

    PublicationLossWorker(PublicationLossScanStore positions, PublicationRightsReviewLedger rights,
                          PublicationRightsDispositionLedger loss, ObjectProvider<PublicationLossNoticeSender> notices,
                          ObjectProvider<OnSiteDisplay> display, ObjectProvider<ConfirmedFollowUp> followUp, JdbcTemplate jdbc) {
        this.positions = positions;
        this.rights = rights;
        this.loss = loss;
        this.notices = notices;
        this.display = display;
        this.followUp = followUp;
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelayString = "${marketing.publication-loss.scan-delay-ms:30000}")
    public void tick() {
        run("rights", () -> scanRights(Instant.now()));
        run("notices", this::scanNotices);
        run("display", () -> scanDue(Instant.now()));
    }

    void scanRights(Instant observedAt) {
        var current = positions.get(RIGHTS);
        if (current.revokedAt() != null) {
            var page = rights.findPublishedUses(current.rightId(), current.attemptId(), 40);
            if (!page.isEmpty()) {
                // Each operation owns its write transaction. Replays are safe after a crash before the cursor CAS.
                for (var item : page) loss.trackFromHistory(item.attemptId(), item.imageUuid(), observedAt);
                positions.advance(RIGHTS, current, current.afterAttempt(page.get(page.size() - 1).attemptId()));
                return;
            }
        }
        var from = new PublicationRightsReviewLedger.Cursor(current.revokedAt() == null ? Instant.EPOCH : current.revokedAt(), current.rightId());
        var next = rights.readRevokedAfter(from, 1);
        // Periodic sweep catches revocation rows committed out of timestamp order.
        positions.advance(RIGHTS, current, next.isEmpty() ? START : current.afterRevocation(next.get(0)));
    }

    void scanNotices() {
        var sender = notices.getIfUnique();
        if (sender == null) return;
        var current = positions.get(NOTICES);
        var page = loss.listActiveAfter(current.lossId(), 20);
        for (var item : page) {
            run("notice row", () -> notifyEligible(item, item.use().originalPublisherId(), sender, false));
            var handoff = followUp.getIfUnique();
            if (handoff != null) {
                run("follow-up notice", () -> handoff.currentRecipient(item.use()).ifPresent(recipient ->
                        notifyEligible(item, recipient, sender, true)));
            }
        }
        positions.advance(NOTICES, current, page.isEmpty() ? START : current.afterLoss(page.get(page.size() - 1).lossId()));
    }

    private void notifyEligible(Loss candidate, long recipient, PublicationLossNoticeSender sender, boolean transferred) {
        if (recipient < 1 || positions.acknowledged(candidate.lossId(), recipient)) return;
        boolean completeExternal = externalNoticeCompletionEnabled && !transferred && isExternalNoticeCandidate(candidate);
        var current = loss.revalidateActive(candidate.lossId(), Instant.now());
        if (current.isEmpty() || !current.get().use().equals(candidate.use())) return;
        var use = current.get().use();
        var verified = verifyNoticePermission(use, recipient, transferred, sender);
        if (verified == null) return;
        if (transferred) {
            var handoff = followUp.getIfUnique();
            if (handoff == null || handoff.currentRecipient(use).orElse(0) != recipient) return;
        }
        // 跨服务核验后复查同一失权事件和已核的渠道权限；不能临时换成另一项未核权限。
        var forNotice = loss.revalidateActive(candidate.lossId(), Instant.now());
        if (forNotice.isEmpty() || !current.get().equals(forNotice.get())
                || !activeNoticeGrants(use, recipient).contains(verified.name())) return;
        // 发送仍由通知服务按原事件和收件人去重；不跨 RPC 持业务数据库锁。
        if (completeExternal) {
            var notificationId = sender.sendForReceipt(forNotice.get(), recipient, Instant.now());
            if (notificationId != null && notificationId > 0
                    && verified == verifyNoticePermission(use, recipient, false, sender)) {
                loss.completeExternalNotice(forNotice.get(), recipient, notificationId, verified.name(), Instant.now());
            }
            return;
        }
        sender.send(forNotice.get(), recipient, Instant.now());
        positions.acknowledge(candidate.lossId(), recipient);
    }

    private DepartmentPublicationAuthority.Operation verifyNoticePermission(ExactUse use, long actor, boolean transferred,
            PublicationLossNoticeSender sender) {
        if (!transferred && actor != use.originalPublisherId()) return null;
        var grants = activeNoticeGrants(use, actor);
        if (grants.contains("PUBLISH") && sender.eligible(actor, use.departmentId(), CampaignAuthorizationService.PLAN_CONFIRM)) {
            return DepartmentPublicationAuthority.Operation.PUBLISH;
        }
        if (grants.contains("MANAGE") && sender.eligible(actor, use.departmentId(), DepartmentPublicationAuthority.MANAGE)) {
            return DepartmentPublicationAuthority.Operation.MANAGE;
        }
        return null;
    }

    private java.util.List<String> activeNoticeGrants(ExactUse use, long actor) {
        return jdbc.query("""
                SELECT g.operation,a.external_account_ref,c.external_user_id,a.platform FROM marketing_department_channel_grant g
                JOIN marketing_department_channel c ON c.account_id=g.account_id AND c.binding_version=g.binding_version
                JOIN marketing_campaign_account a ON a.id=c.account_id
                WHERE g.actor_user_id=? AND c.account_id=? AND c.department_id=? AND c.binding_version=?
                    AND a.platform=? AND a.data_mode='REAL' AND a.active=1 AND c.active=1 AND g.active=1
                    AND g.operation IN ('PUBLISH','MANAGE')
                """, (rs, n) -> java.util.Objects.equals(rs.getString(2), rs.getString(3)) && use.platform().equals(rs.getString(4))
                ? rs.getString(1) : "", actor, use.accountId(), use.departmentId(), use.bindingVersion(), use.platform());
    }

    void scanDue(Instant now) {
        var onSite = display.getIfUnique();
        if (onSite == null) return;
        var current = positions.get(DISPLAY);
        var page = loss.listDueAfter(current.lossId(), 20, now);
        for (var item : page) {
            if (ON_SITE.equals(item.use().platform())) run("due row", () -> loss.disposeDue(item.lossId(), now, onSite));
        }
        positions.advance(DISPLAY, current, page.isEmpty() ? START : current.afterLoss(page.get(page.size() - 1).lossId()));
    }

    private static void run(String phase, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException unavailable) {
            LOG.warn("Publication loss {} will be retried: {}", phase, unavailable.getClass().getSimpleName());
        }
    }

    /** A later handoff implementation must return only a currently authorized, explicitly accepted successor. */
    interface ConfirmedFollowUp { OptionalLong currentRecipient(ExactUse use); }
}
