package com.bkanent.marketing.campaign;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** 6.3 内部判定，无路由或写入；可信事实必须由同一次服务端核验提供。 */
final class PublicationApplicationAuthorization {
    private static final Duration WARNING_WINDOW = Duration.ofHours(72);
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");

    private PublicationApplicationAuthorization() {
    }

    static Decision evaluate(Input input, Reviewed reviewed, GrantSnapshot snapshot) {
        Objects.requireNonNull(input);
        Objects.requireNonNull(reviewed);
        Objects.requireNonNull(snapshot);
        Scope scope = reviewed.scope();
        // 正文、图版、渠道和目标取已核实的稿件；不让输入改挂使用范围。
        if (!input.draft().equals(reviewed.draft()) || !input.channel().equals(scope.channel())
                || !input.targetRef().equals(scope.targetRef()) || !scope.equals(snapshot.scope())) {
            throw new IllegalArgumentException("申请与可信核验范围不一致");
        }

        Instant checkedAt = snapshot.checkedAt();
        List<Authorization> allowed = new ArrayList<>();
        var missing = new LinkedHashSet<UUID>();
        var warnings = new LinkedHashSet<ExpiryWarning>();
        for (Material material : reviewed.materials()) {
            if (reviewed.unproved().contains(material.workUuid())) {
                missing.add(material.workUuid());
                continue;
            }
            // 本人正文权与业务来源证分别核；外部上传或他人作品不借此跳过。
            if (material.origin().kind() == OriginKind.INDEPENDENT_CREATION
                    && material.creatorUserId() == scope.applicantUserId()) {
                allowed.add(new Authorization(material, null));
                continue;
            }

            var grant = snapshot.activeGrants().get(material.workUuid());
            if (!matches(grant, material, scope, checkedAt)) {
                missing.add(material.workUuid());
                continue;
            }
            allowed.add(new Authorization(material, grant));
            if (grant.expiresAt() != null && Duration.between(checkedAt, grant.expiresAt()).compareTo(WARNING_WINDOW) <= 0) {
                warnings.add(new ExpiryWarning(grant.grantId(), material.workUuid(), grant.expiresAt()));
            }
        }

        // 失败不泄露通过的授权，也不生成可执行的部分受理证据。
        if (!missing.isEmpty()) {
            return new ReturnedToDraft(List.copyOf(missing));
        }
        return new ReadyForAtomicAcceptance(input, scope, checkedAt, List.copyOf(allowed), List.copyOf(warnings),
                reviewed.source(),reviewed.targetEvidence());
    }

    private static boolean matches(PublicationWorkGrantLedger.GrantEvidence grant, Material material,
                                   Scope scope, Instant checkedAt) {
        return grant != null && grant.grantId() != null && grant.grantVersion() > 0
                && grant.granteeUserId() == scope.applicantUserId() && material.workUuid().equals(grant.workUuid())
                && scope.channel().equals(grant.channel()) && grant.grantedAt() != null && grant.validFrom() != null
                && !grant.validFrom().isBefore(grant.grantedAt()) && !checkedAt.isBefore(grant.validFrom())
                && (grant.expiresAt() == null || checkedAt.isBefore(grant.expiresAt()));
    }

    enum Slot { BODY, IMAGE }

    enum OriginKind { BUSINESS_EXTRACT, INDEPENDENT_CREATION, EXTERNAL_UPLOAD }

    record Draft(String contentId, long revision, String contentHash) {
        Draft {
            requireRef(contentId);
            requireVersionAndHash(revision, contentHash);
        }
    }

    record Input(String requestId, Draft draft, String channel, String targetRef) {
        Input {
            requireRef(requestId);
            Objects.requireNonNull(draft);
            requireRef(targetRef);
            requireRef(channel);
        }
    }

    record Scope(long companyId, long applicantUserId, String channel, String targetRef) {
        Scope {
            requireRef(targetRef);
            if (companyId <= 0 || applicantUserId <= 0 || !PublicationWorkGrantLedger.CHANNEL.equals(channel)) {
                throw new IllegalArgumentException("当前主体或确认渠道无效");
            }
        }
    }

    record Origin(OriginKind kind, String businessSourceRef, Long businessSourceVersion) {
        Origin {
            Objects.requireNonNull(kind);
            if (kind == OriginKind.BUSINESS_EXTRACT) {
                requireRef(businessSourceRef);
                if (businessSourceVersion == null || businessSourceVersion <= 0) {
                    throw new IllegalArgumentException("业务提取缺少确切来源版本");
                }
            } else if (businessSourceRef != null || businessSourceVersion != null) {
                throw new IllegalArgumentException("非业务提取不能携带推测的来源版本");
            }
        }
    }

    record Material(Slot slot, UUID workUuid, long version, String contentHash, long creatorUserId, Origin origin) {
        Material {
            Objects.requireNonNull(slot);
            Objects.requireNonNull(workUuid);
            Objects.requireNonNull(origin);
            requireVersionAndHash(version, contentHash);
            if (creatorUserId <= 0) {
                throw new IllegalArgumentException("缺少已核实的素材创作者");
            }
        }
    }

    record BusinessSource(String listingId,String version,String digest) { }
    record TargetEvidence(long department,long targetVersion,long grantVersion,long confirmedBy) { }
    record Reviewed(Scope scope, Draft draft, List<Material> materials, List<UUID> unproved,
                    BusinessSource source,TargetEvidence targetEvidence) {
        Reviewed(Scope scope,Draft draft,List<Material> materials){this(scope,draft,materials,List.of(),null,null);}
        Reviewed {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(draft);
            materials = List.copyOf(materials);
            unproved = List.copyOf(unproved);
            var ids=materials.stream().map(Material::workUuid).collect(java.util.stream.Collectors.toSet());
            if(ids.size()!=materials.size()||!ids.containsAll(unproved))
                throw new IllegalArgumentException("申请素材必须完整且唯一");
            if (materials.stream().filter(item -> item.slot() == Slot.BODY).count() != 1) {
                throw new IllegalArgumentException("已审清单必须包含一份确切正文");
            }
        }
    }

    // 此处只消费账本有效快照，不从草稿、共享、客户端布尔值或旧许可补证。
    record GrantSnapshot(Scope scope, Instant checkedAt, Map<UUID, PublicationWorkGrantLedger.GrantEvidence> activeGrants) {
        GrantSnapshot {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(checkedAt);
            activeGrants = Map.copyOf(activeGrants);
        }
    }

    sealed interface Decision permits ReadyForAtomicAcceptance, ReturnedToDraft {
    }

    record ReadyForAtomicAcceptance(Input input, Scope scope, Instant checkedAt,
                                    List<Authorization> authorizations, List<ExpiryWarning> warnings,
                                    BusinessSource source,TargetEvidence targetEvidence) implements Decision {
    }

    record ReturnedToDraft(List<UUID> unauthorizedMaterialIds) implements Decision {
    }

    record Authorization(Material material, PublicationWorkGrantLedger.GrantEvidence grant) {
    }

    record ExpiryWarning(UUID grantId, UUID materialId, Instant expiresAt) {
    }

    private static void requireRef(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("业务引用不可为空");
        }
    }

    private static void requireVersionAndHash(long version, String hash) {
        if (version <= 0 || hash == null || !SHA256.matcher(hash).matches()) {
            throw new IllegalArgumentException("缺少确切版本或摘要");
        }
    }
}
