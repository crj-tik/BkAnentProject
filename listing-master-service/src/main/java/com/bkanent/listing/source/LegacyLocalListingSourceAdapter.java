package com.bkanent.listing.source;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.listing.ListingBusinessSearchRequest;
import com.bkanent.common.listing.ListingCompletedTransferBasis;
import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import com.bkanent.common.listing.ListingDataMode;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.common.listing.ListingSnapshotBatchReadItem;
import com.bkanent.common.listing.ListingSnapshotCheckItem;
import com.bkanent.common.listing.ListingSnapshotCheckRequest;
import com.bkanent.common.listing.ListingSnapshotBatchReadRequest;
import com.bkanent.common.listing.ListingSourceSnapshot;
import com.bkanent.common.listing.ListingSourceStatus;
import com.bkanent.common.listing.ListingSourceVersionRef;
import com.bkanent.common.listing.ListingSnapshotFacts;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.enums.ListingStatusEnum;
import com.bkanent.listing.mapper.ListingMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Read-only adapter over existing listing_info records. */
@Component
@ConditionalOnProperty(prefix = "listing.source", name = "provider", havingValue = "legacy-local", matchIfMissing = true)
public class LegacyLocalListingSourceAdapter implements ListingSourceAdapter {
    private static final String SOURCE = "legacy-local";
    private static final ZoneId DATABASE_ZONE = ZoneId.of("Asia/Shanghai");

    private final ListingMapper mapper;
    private final ListingSourceProperties properties;

    public LegacyLocalListingSourceAdapter(ListingMapper mapper, ListingSourceProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    @Override
    public ListingSourcePage search(ListingBusinessSearchRequest request, ListingAccessScope scope) {
        String keyword = request.keyword() == null ? null : request.keyword().strip();
        Long afterId = decodeCursor(request.cursor());
        LambdaQueryWrapper<ListingEntity> query = new LambdaQueryWrapper<>();
        query.and(StringUtils.hasText(keyword), nested -> nested
                .like(ListingEntity::getTitle, keyword)
                .or().like(ListingEntity::getAddress, keyword));
        query.gt(afterId != null, ListingEntity::getId, afterId);
        requireOnSaleScope(query, scope);
        query.orderByAsc(ListingEntity::getId).last("limit " + (request.limit() + 1));

        List<ListingEntity> rows = select(query);
        boolean hasMore = rows.size() > request.limit();
        if (hasMore) rows = new ArrayList<>(rows.subList(0, request.limit()));
        List<ListingSourceSnapshot> snapshots = rows.stream()
                .filter(entity -> readable(entity, scope))
                .map(this::snapshot)
                .toList();
        String next = hasMore && !rows.isEmpty() ? encodeCursor(rows.get(rows.size() - 1).getId()) : null;
        return new ListingSourcePage(snapshots, next);
    }

    /** In-sale and owner filters are SQL predicates before the page limit, not post-page visibility trimming. */
    ListingSourcePage searchForSaleMarketingCandidates(String cursor, int limit, ListingAccessScope scope) {
        Long afterId = decodeCursor(cursor);
        var query = workflowFactsQuery().eq(ListingEntity::getDeleted, 0).gt(afterId != null, ListingEntity::getId, afterId)
                .ge(ListingEntity::getVersion, 0)
                .and(price -> price.gt(ListingEntity::getAskingPriceYuan, 0)
                        .or(legacy -> legacy.isNull(ListingEntity::getAskingPriceYuan)
                                .gt(ListingEntity::getTotalPrice, 0)));
        requireForSaleMarketingScope(query, scope);
        query.orderByAsc(ListingEntity::getId).last("limit " + (limit + 1));
        var rows = select(query);
        boolean more = rows.size() > limit;
        var items = rows.stream().limit(limit).map(entity -> {
            if (!"ON_SALE".equals(entity.getStatus())) throw new IllegalArgumentException("Unexpected candidate status");
            return workflowFacts(new ListingRef(SOURCE, String.valueOf(entity.getId())), entity);
        }).toList();
        return new ListingSourcePage(items, more ? encodeCursor(rows.get(limit - 1).getId()) : null);
    }

    TradeCandidatePage searchTradeMarketingCandidates(boolean completed, String cursor, int limit, ListingAccessScope scope,
                                                   Set<String> includes, Set<String> excludes) {
        var rows = selectTradeMarketing(completed, decodeCursor(cursor), limit + 1, scope, null, includes, excludes);
        var items = rows.stream().limit(limit).map(row -> toTradeCandidate(completed, row)).toList();
        return new TradeCandidatePage(items, rows.size() > limit ? encodeCursor(rows.get(limit - 1).listingId()) : null);
    }

    ListingMarketingCandidatePage.Item checkMarketingCandidate(ListingRef ref, String use, ListingAccessScope scope) {
        Long id = localId(ref);
        if (id == null) return null;
        if ("FOR_SALE".equals(use)) {
            var item = readWorkflowSnapshot(ref, scope, true);
            if (item.status() != ListingSourceStatus.CURRENT) return null;
            var snapshot = item.snapshot();
            return new ListingMarketingCandidatePage.Item(ref, "ON_SALE", use, snapshot.revision(),
                    snapshot.observedAt().toString(), "listing-snapshot:" + snapshot.contentHash(), "ON_SALE");
        }
        boolean completed = "COMPLETED_CASE".equals(use);
        var rows = selectTradeMarketing(completed, null, 1, scope, id, Set.of(), Set.of());
        return rows.isEmpty() ? null : toTradeCandidate(completed, rows.get(0));
    }

    List<ListingSourceVersionRef> caseAlternatives(ListingMarketingCandidateCheckInput input, ListingAccessScope scope) {
        Long id = localId(input.listingRef());
        if (id == null) return null;
        var cases = selectTradeMarketing(true, null, 1, scope, id, Set.of(), Set.of());
        if (cases.isEmpty()) return null;
        var row = cases.get(0);
        var exact = toTradeCandidate(true, row);
        if (!input.expectedListingVersion().equals(exact.listingVersion()) || !input.expectedBasisRef().equals(exact.basisRef())) {
            throw ListingBusinessApiException.sourceVersionConflict();
        }
        // 同区只从当前已办结房源的权威行取；不向上游返回案例地区、价格或材料。
        String district = row.districtCode();
        List<ListingSourceVersionRef> candidates = List.of();
        if (district != null && district.matches("[A-Za-z0-9_-]{1,32}")) {
            var query = new LambdaQueryWrapper<ListingEntity>()
                    .select(ListingEntity::getId, ListingEntity::getVersion)
                    .eq(ListingEntity::getDeleted, 0).ge(ListingEntity::getVersion, 0)
                    .eq(ListingEntity::getDistrictCode, district).ne(ListingEntity::getId, id)
                    .and(price -> price.gt(ListingEntity::getAskingPriceYuan, 0)
                            .or(legacy -> legacy.isNull(ListingEntity::getAskingPriceYuan)
                                    .gt(ListingEntity::getTotalPrice, 0)));
            requireForSaleMarketingScope(query, scope);
            candidates = select(query.orderByAsc(ListingEntity::getId).last("limit 10")).stream()
                    .map(candidate -> new ListingSourceVersionRef(new ListingRef(SOURCE, String.valueOf(candidate.getId())),
                            "listing-v" + candidate.getVersion())).toList();
        }
        // 候选查询期间案例换版、改区或失效，只能要求重查，不能沿旧锚点推荐。
        if (!cases.equals(selectTradeMarketing(true, null, 1, scope, id, Set.of(), Set.of()))) {
            throw ListingBusinessApiException.sourceVersionConflict();
        }
        return candidates;
    }

    private List<ListingMapper.TradeCandidate> selectTradeMarketing(boolean completed, Long after, int limit,
                                                                  ListingAccessScope scope, Long exact,
                                                                  Set<String> includes, Set<String> excludes) {
        try {
            return mapper.selectTradeMarketingCandidates(completed, after, limit, scope.actorId(), scope.brokerId(), exact, includes, excludes);
        } catch (DataAccessException failure) {
            throw new ListingSourceUnavailableException();
        }
    }

    private static ListingMarketingCandidatePage.Item toTradeCandidate(boolean completed, ListingMapper.TradeCandidate row) {
        String use = completed ? "COMPLETED_CASE" : "SHOWCASE";
        String status = completed ? "SOLD" : "ON_SALE";
        String version = "listing-v" + row.listingVersion();
        // 只复用已获准本域查询的原完成依据；交接合同不能反向取得个人房源读取权限。
        String basis = completed ? ListingCompletedTransferBasis.of(row.listingId(), row.listingVersion(),
                row.basisId(), row.observedMs())
                : "signing-approval:" + AuthzCanonicalHash.bodyHash(String.join("\n", "listing-marketing-trade-candidate:v1",
                        SOURCE, String.valueOf(row.listingId()), version, use, row.basisId(),
                        String.valueOf(row.observedMs())).getBytes(StandardCharsets.UTF_8));
        return new ListingMarketingCandidatePage.Item(new ListingRef(SOURCE, String.valueOf(row.listingId())),
                status, use, version, Instant.ofEpochMilli(row.observedMs()).toString(), basis, row.actualListingStatus());
    }

    record TradeCandidatePage(List<ListingMarketingCandidatePage.Item> items, String nextCursor) { }

    private static LambdaQueryWrapper<ListingEntity> workflowFactsQuery() {
        return new LambdaQueryWrapper<ListingEntity>()
                .select(ListingEntity::getId, ListingEntity::getTitle, ListingEntity::getLayout, ListingEntity::getArea,
                        ListingEntity::getAskingPriceYuan, ListingEntity::getTotalPrice, ListingEntity::getStatus,
                        ListingEntity::getVersion);
    }

    @Override
    public List<ListingSnapshotBatchReadItem> batchRead(ListingSnapshotBatchReadRequest request,
                                                       ListingAccessScope scope) {
        List<Long> ids = request.refs().stream().map(ref -> localId(ref.listingRef()))
                .filter(java.util.Objects::nonNull).distinct().toList();
        Map<Long, ListingEntity> byId = new HashMap<>();
        if (!ids.isEmpty()) {
            selectBatch(ids).stream().filter(entity -> readable(entity, scope))
                    .forEach(entity -> byId.put(entity.getId(), entity));
        }
        List<ListingSnapshotBatchReadItem> result = new ArrayList<>(request.refs().size());
        for (var versionRef : request.refs()) {
            ListingRef ref = versionRef.listingRef();
            Long id = localId(ref);
            ListingEntity entity = id == null ? null : byId.get(id);
            if (entity == null) {
                result.add(new ListingSnapshotBatchReadItem(ref, ListingSourceStatus.NOT_ACCESSIBLE, null));
                continue;
            }
            ListingSourceSnapshot snapshot = snapshot(entity);
            if (versionRef.expectedRevision() != null
                    && !versionRef.expectedRevision().equals(snapshot.revision())) {
                throw ListingBusinessApiException.sourceVersionConflict();
            }
            result.add(new ListingSnapshotBatchReadItem(ref, ListingSourceStatus.CURRENT, snapshot));
        }
        return List.copyOf(result);
    }

    @Override
    public List<ListingSnapshotCheckItem> check(ListingSnapshotCheckRequest request, ListingAccessScope scope) {
        ListingSnapshotBatchReadRequest read = new ListingSnapshotBatchReadRequest(request.contractVersion(),
                request.refs().stream().map(ref -> new com.bkanent.common.listing.ListingSourceVersionRef(
                        ref.listingRef(), null)).toList());
        List<ListingSnapshotBatchReadItem> snapshots = batchRead(read, scope);
        List<ListingSnapshotCheckItem> result = new ArrayList<>(request.refs().size());
        for (int i = 0; i < request.refs().size(); i++) {
            var ref = request.refs().get(i);
            var item = snapshots.get(i);
            ListingSourceStatus status = item.snapshot() == null ? ListingSourceStatus.NOT_ACCESSIBLE
                    : ref.expectedRevision().equals(item.snapshot().revision())
                    ? ListingSourceStatus.CURRENT : ListingSourceStatus.STALE;
            result.add(new ListingSnapshotCheckItem(ref.listingRef(), ref.expectedRevision(), status));
        }
        return List.copyOf(result);
    }

    private List<ListingEntity> select(LambdaQueryWrapper<ListingEntity> query) {
        try {
            return mapper.selectList(query);
        } catch (DataAccessException failure) {
            throw new ListingSourceUnavailableException();
        }
    }

    private List<ListingEntity> selectBatch(List<Long> ids) {
        try {
            return mapper.selectBatchIds(ids);
        } catch (DataAccessException failure) {
            throw new ListingSourceUnavailableException();
        }
    }

    ListingSnapshotBatchReadItem readWorkflowSnapshot(ListingRef ref, ListingAccessScope scope) {
        return readWorkflowSnapshot(ref, scope, false);
    }

    ListingSnapshotBatchReadItem readContinuationSnapshot(ListingRef ref,long original,long exactVersion) {
        Long id=localId(ref);
        if(id==null||original<1||exactVersion<0)return new ListingSnapshotBatchReadItem(ref,ListingSourceStatus.NOT_ACCESSIBLE,null);
        var query=workflowFactsQuery().eq(ListingEntity::getId,id).eq(ListingEntity::getDeleted,0)
                .eq(ListingEntity::getOwnerUserId,original).eq(ListingEntity::getVersion,exactVersion)
                .eq(ListingEntity::getStatus,ListingStatusEnum.ON_SALE.name())
                .notExists("SELECT 1 FROM listing_signing_primary_hold h WHERE h.listing_id=listing_info.id")
                .notExists(ListingMapper.APPROVED_PRIMARY_SIGNING)
                .notExists("SELECT 1 FROM listing_transfer_completion c WHERE c.listing_id=listing_info.id");
        var rows=select(query);
        if(rows.size()!=1)return new ListingSnapshotBatchReadItem(ref,ListingSourceStatus.NOT_ACCESSIBLE,null);
        return new ListingSnapshotBatchReadItem(ref,ListingSourceStatus.CURRENT,workflowFacts(ref,rows.get(0)));
    }

    private ListingSnapshotBatchReadItem readWorkflowSnapshot(ListingRef ref, ListingAccessScope scope, boolean candidateCheck) {
        Long id = localId(ref);
        if (id == null) return new ListingSnapshotBatchReadItem(ref, ListingSourceStatus.NOT_ACCESSIBLE, null);
        var query = workflowFactsQuery().eq(ListingEntity::getId, id).eq(ListingEntity::getDeleted, 0);
        if (candidateCheck) {
            query.ge(ListingEntity::getVersion, 0)
                    .and(price -> price.gt(ListingEntity::getAskingPriceYuan, 0)
                            .or(legacy -> legacy.isNull(ListingEntity::getAskingPriceYuan)
                                    .gt(ListingEntity::getTotalPrice, 0)));
        }
        requireForSaleMarketingScope(query, scope);
        ListingEntity entity = select(query).stream().findFirst().orElse(null);
        if (entity == null) return new ListingSnapshotBatchReadItem(ref, ListingSourceStatus.NOT_ACCESSIBLE, null);
        return new ListingSnapshotBatchReadItem(ref, ListingSourceStatus.CURRENT, workflowFacts(ref, entity));
    }

    private static void requireForSaleMarketingScope(LambdaQueryWrapper<ListingEntity> query, ListingAccessScope scope) {
        requireOnSaleScope(query, scope);
        query.notExists(ListingMapper.APPROVED_PRIMARY_SIGNING)
                .notExists(ListingMapper.UNRESTORED_APPROVED_SIGNING)
                .notExists(ListingMapper.UNVERIFIED_SIGNING_FACTS)
                // 真正作废仅关闭旧成交；必须见原作废效果及其后的本房真实性复挂牌审核，才能再次作为在售房。
                .notExists("""
                    SELECT 1 FROM listing_transfer_completion c WHERE c.listing_id=listing_info.id
                    AND NOT EXISTS (
                      SELECT 1 FROM listing_transfer_void_effect e
                      JOIN listing_transfer_void_confirmation f ON f.confirmation_id=e.confirmation_id AND f.completion_id=e.completion_id
                      JOIN listing_status_record off_record ON off_record.id=e.status_record_id AND off_record.listing_id=e.listing_id
                        AND off_record.action='TRANSFER_VOID_OFFLINE' AND off_record.to_status='OFFLINE'
                        AND off_record.from_status IN ('ON_SALE','SOLD') AND off_record.operator_user_id=f.reviewer_user_id
                        AND off_record.request_id=f.confirmation_id
                      JOIN listing_signing_registration r ON r.signing_id=e.signing_id AND r.initial_hold_id=e.released_hold_id
                        AND r.status='CANCELLED' AND r.registration_revision=e.revision_after
                      JOIN listing_application a ON a.listing_id=e.listing_id AND a.type='RELIST' AND a.status='APPROVED'
                        AND a.delist_record_id=off_record.id AND a.submitted_version>=e.listing_version_after
                      JOIN listing_application_review v ON v.application_id=a.application_id AND v.listing_id=a.listing_id
                        AND v.reviewed_submitted_version=a.submitted_version AND v.resulting_version=a.submitted_version+1
                        AND v.decision='APPROVE' AND v.application_status='APPROVED' AND v.listing_status='ON_SALE'
                        AND v.resulting_version<=listing_info.version
                      JOIN listing_status_record on_record ON on_record.id=v.status_record_id AND on_record.listing_id=v.listing_id
                        AND on_record.action='LISTING_APPROVED' AND on_record.from_status='OFFLINE'
                        AND on_record.to_status='ON_SALE' AND on_record.request_id=v.review_id
                        AND on_record.operator_user_id=v.reviewer_user_id AND on_record.id>off_record.id
                      WHERE e.completion_id=c.completion_id AND e.listing_id=c.listing_id AND e.signing_id=c.signing_id
                        AND e.approval_id=c.approval_id AND e.released_hold_id=c.hold_id AND e.revision_before=c.signing_revision
                        AND e.revision_after=e.revision_before+1 AND e.listing_version_after=e.listing_version_before+1
                        AND TIMESTAMPDIFF(MICROSECOND, FROM_UNIXTIME(0), v.decided_at)>e.effected_ms*1000
                    )
                    """);
    }

    private ListingSourceSnapshot workflowFacts(ListingRef ref, ListingEntity entity) {
        if (entity.getVersion() == null || entity.getVersion() < 0) {
            throw new IllegalArgumentException("Invalid listing row version");
        }
        // This action projects fewer fields and uses the exact yuan price. Do not change older source references.
        Map<String, String> attributes = new HashMap<>();
        put(attributes, "layout", entity.getLayout());
        attributes.put("status", entity.getStatus());
        ListingSnapshotFacts facts = new ListingSnapshotFacts(entity.getTitle(),
                ListingSourceSnapshotFactory.decimal(entity.getArea()),
                ListingSourceSnapshotFactory.yuan(ListingConverter.askingPriceYuan(entity)), attributes, List.of());
        String revision = "listing-v" + entity.getVersion();
        return ListingSourceSnapshotFactory.create(ref, revision, Instant.now(),
                ListingDataMode.UNKNOWN, properties.getDatasetId(), facts);
    }

    private static void requireOnSaleScope(LambdaQueryWrapper<ListingEntity> query, ListingAccessScope scope) {
        if (!scope.businessWideRead()) {
            if (scope.brokerId() == null) {
                query.eq(ListingEntity::getOwnerUserId, scope.actorId());
            } else {
                query.and(owner -> owner.eq(ListingEntity::getOwnerUserId, scope.actorId())
                        .or(legacy -> legacy.isNull(ListingEntity::getOwnerUserId)
                                .eq(ListingEntity::getBrokerId, scope.brokerId())));
            }
        }
        query.eq(ListingEntity::getStatus, ListingStatusEnum.ON_SALE.name());
    }

    private boolean readable(ListingEntity entity, ListingAccessScope scope) {
        return entity!=null&&ListingStatusEnum.ON_SALE.name().equals(entity.getStatus())&&historyReadable(entity,scope);
    }

    // 历史快照沿用原本人/全域读权限，但不把下架误判为真实撤权。
    private boolean historyReadable(ListingEntity entity,ListingAccessScope scope) {
        if(entity==null||!Integer.valueOf(0).equals(entity.getDeleted()))return false;
        if (scope.businessWideRead()) return true;
        return entity.getOwnerUserId() != null
                ? entity.getOwnerUserId() == scope.actorId()
                : scope.brokerId() != null && scope.brokerId().equals(entity.getBrokerId());
    }

    void requireHistoryAccess(List<com.bkanent.common.listing.RecommendationSelectionSource.HistorySource> refs,ListingAccessScope scope){
        for(var expected:refs){
            Long id=localId(expected.listingRef());
            if(id==null)throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            var rows=selectBatch(List.of(id));
            if(rows.size()!=1||!id.equals(rows.get(0).getId())||!historyReadable(rows.get(0),scope))
                throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation observeHistory(
            List<com.bkanent.common.listing.RecommendationSelectionSource.HistorySource> refs) {
        boolean changed=false,unknown=false;
        for(var expected:refs){
            try {
                var rows=selectBatch(List.of(localId(expected.listingRef())));
                if(rows.size()!=1){unknown=true;continue;}
                var current=snapshot(rows.get(0));
                if(!expected.revision().equals(current.revision())||!expected.contentHash().equals(current.contentHash()))changed=true;
            }catch(ListingSourceUnavailableException|IllegalArgumentException unavailable){unknown=true;}
        }
        return unknown?com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.UNVERIFIED:
            changed?com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CHANGED:
                com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CURRENT;
    }

    private ListingSourceSnapshot snapshot(ListingEntity entity) {
        ListingRef ref = new ListingRef(SOURCE, String.valueOf(entity.getId()));
        Map<String, String> attributes = new HashMap<>();
        put(attributes, "layout", entity.getLayout());
        put(attributes, "floorLevel", entity.getFloorLevel());
        put(attributes, "decoration", entity.getDecoration());
        put(attributes, "schoolZone", entity.getSchoolZone());
        put(attributes, "traffic", entity.getTraffic());
        put(attributes, "verificationStatus", entity.getVerificationStatus());
        put(attributes, "status", entity.getStatus());
        List<String> unknown = new ArrayList<>();
        if (entity.getArea() == null) unknown.add("areaSquareMetres");
        if (entity.getTotalPrice() == null) unknown.add("totalPrice");
        for (String field : List.of("layout", "floorLevel", "decoration", "schoolZone", "traffic",
                "verificationStatus", "status")) {
            if (!attributes.containsKey(field)) unknown.add(field);
        }
        ListingSnapshotFacts facts = new ListingSnapshotFacts(entity.getTitle(),
                ListingSourceSnapshotFactory.decimal(entity.getArea()),
                ListingSourceSnapshotFactory.yuan(entity.getTotalPrice() == null ? null
                        : entity.getTotalPrice().multiply(new java.math.BigDecimal("10000"))),
                attributes, unknown);
        Instant observedAt = entity.getUpdatedAt() != null ? entity.getUpdatedAt().atZone(DATABASE_ZONE).toInstant()
                : entity.getCreatedAt() != null ? entity.getCreatedAt().atZone(DATABASE_ZONE).toInstant()
                : Instant.now();
        return ListingSourceSnapshotFactory.create(ref, null, observedAt, ListingDataMode.UNKNOWN,
                properties.getDatasetId(), facts);
    }

    private static void put(Map<String, String> target, String key, String value) {
        if (StringUtils.hasText(value)) target.put(key, value.strip());
    }

    private static Long localId(ListingRef ref) {
        if (ref == null || !SOURCE.equals(ref.sourceSystem()) || !ref.sourceId().matches("[1-9][0-9]{0,18}")) return null;
        try { return Long.valueOf(ref.sourceId()); }
        catch (NumberFormatException invalid) { return null; }
    }

    private static String encodeCursor(Long id) {
        return SOURCE + ":" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(String.valueOf(id).getBytes(StandardCharsets.UTF_8));
    }

    private static Long decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            if (!cursor.startsWith(SOURCE + ":")) throw new IllegalArgumentException();
            String raw = new String(Base64.getUrlDecoder().decode(cursor.substring(SOURCE.length() + 1)), StandardCharsets.UTF_8);
            if (!raw.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
            return Long.valueOf(raw);
        } catch (IllegalArgumentException invalid) {
            throw ListingBusinessApiException.invalidArgument();
        }
    }
}
