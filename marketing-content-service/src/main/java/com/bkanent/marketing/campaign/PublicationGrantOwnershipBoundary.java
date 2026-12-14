package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** 仅定义可信权属和事务写入边界；没有注册、默认实现或 HTTP 入口。 */
final class PublicationGrantOwnershipBoundary {
    private final LockedOwnershipSource ownership;
    private final ScopedMutationStore store;
    private final Clock clock;

    PublicationGrantOwnershipBoundary(LockedOwnershipSource ownership, ScopedMutationStore store, Clock clock) {
        this.ownership = Objects.requireNonNull(ownership);
        this.store = Objects.requireNonNull(store);
        this.clock = Objects.requireNonNull(clock);
    }

    UUID grant(GrantRequest request) {
        var actor = requireActor();
        var work = new WorkKey(actor.companyId(), request.workUuid());
        return ownership.withCurrentLocked(work, evidence -> {
            var checkedAt = requireCurrentActorAndOwnership(actor, work, evidence);
            var validFrom = request.validFrom() == null ? checkedAt : request.validFrom();
            if (request.granteeUserId() <= 0 || request.granteeUserId() == actor.userId()
                    || !PublicationWorkGrantLedger.CHANNEL.equals(request.channel()) || validFrom.isBefore(checkedAt)
                    || (request.expiresAt() != null && !validFrom.isBefore(request.expiresAt()))
                    || (request.purposeNote() != null && request.purposeNote().codePointCount(0,
                            request.purposeNote().length()) > 1000)) {
                throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            }
            return Objects.requireNonNull(store.create(new AuthorizedGrant(work, actor.userId(), evidence,
                    request.granteeUserId(), request.channel(), checkedAt, validFrom, request.expiresAt(), request.purposeNote())));
        }).orElseThrow(PublicationGrantOwnershipBoundary::denied);
    }

    boolean revoke(RevokeRequest request) {
        var actor = requireActor();
        var work = new WorkKey(actor.companyId(), request.workUuid());
        return ownership.withCurrentLocked(work, evidence -> {
            requireCurrentActorAndOwnership(actor, work, evidence);
            // 按确切 ID 锁定许可，并二次核对范围；持有其他作品不等于可撤回本笔授权。
            var grant = store.lockExactGrant(work, request.grantId()).orElseThrow(PublicationGrantOwnershipBoundary::denied);
            if (!work.equals(grant.work()) || !request.grantId().equals(grant.grantId())
                    || !PublicationWorkGrantLedger.CHANNEL.equals(grant.channel())) {
                throw denied();
            }
            // 查账等待期间证据或会话可能到期；以实际写入前的当前权利人重新核验。
            var checkedAt = requireCurrentActorAndOwnership(actor, work, evidence);
            return store.revoke(new AuthorizedRevocation(grant, actor.userId(), evidence, checkedAt));
        }).orElseThrow(PublicationGrantOwnershipBoundary::denied);
    }

    private Instant requireCurrentActorAndOwnership(Actor original, WorkKey work, OwnershipEvidence claim) {
        var current = requireActor();
        var checkedAt = clock.instant();
        // 作者、归档人和管理员均无兜底权；仅可信来源的当前权利人可操作。
        if (!original.equals(current) || claim == null || !work.equals(claim.work())
                || claim.status() != Verification.VERIFIED || claim.currentHolderUserId() != current.userId()
                || claim.version() <= 0 || claim.sourceRef() == null || claim.sourceRef().isBlank()
                || claim.validFrom() == null || checkedAt.isBefore(claim.validFrom())
                || (claim.expiresAt() != null && !checkedAt.isBefore(claim.expiresAt()))) {
            throw denied();
        }
        return checkedAt;
    }

    private static Actor requireActor() {
        var context = AuthzRequestScope.requireCurrent().context();
        Long companyId = context.companyId();
        if (!"marketing-content-service".equals(context.audience()) || companyId == null || companyId <= 0) throw denied();
        return new Actor(companyId, Long.parseLong(context.actorId()));
    }

    private static AuthzException denied() {
        return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }

    interface LockedOwnershipSource {
        // 必须从权属登记读取已核实的当前版本，并持锁至回调里的同事务写入提交；无权属返回空。
        <T> Optional<T> withCurrentLocked(WorkKey work, Function<OwnershipEvidence, T> mutation);
    }

    interface ScopedMutationStore {
        // 实现须保存本次签名主体及权属来源/版本，不得默默退回旧账本的原审批人撤回条件。
        UUID create(AuthorizedGrant command);
        Optional<GrantTarget> lockExactGrant(WorkKey work, UUID grantId);
        boolean revoke(AuthorizedRevocation command);
    }

    enum Verification { VERIFIED, UNVERIFIED }

    record WorkKey(long companyId, UUID workUuid) {
        WorkKey {
            Objects.requireNonNull(workUuid);
        }
    }

    record OwnershipEvidence(WorkKey work, long currentHolderUserId, long version, String sourceRef,
                             Instant validFrom, Instant expiresAt, Verification status) {
    }

    record GrantRequest(UUID workUuid, long granteeUserId, String channel,
                        Instant validFrom, Instant expiresAt, String purposeNote) {
        GrantRequest {
            Objects.requireNonNull(workUuid);
        }
    }

    record RevokeRequest(UUID workUuid, UUID grantId) {
        RevokeRequest {
            Objects.requireNonNull(workUuid);
            Objects.requireNonNull(grantId);
        }
    }

    record GrantTarget(UUID grantId, WorkKey work, String channel) {
    }

    record AuthorizedGrant(WorkKey work, long actorUserId, OwnershipEvidence ownership, long granteeUserId,
                           String channel, Instant grantedAt, Instant validFrom, Instant expiresAt, String purposeNote) {
    }

    record AuthorizedRevocation(GrantTarget target, long actorUserId, OwnershipEvidence ownership, Instant revokedAt) {
    }

    private record Actor(long companyId, long userId) {
    }
}
