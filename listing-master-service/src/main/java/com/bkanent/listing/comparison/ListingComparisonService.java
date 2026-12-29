package com.bkanent.listing.comparison;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.listing.ListingBusinessResponse;
import com.bkanent.common.listing.ListingComparisonCreateRequest;
import com.bkanent.common.listing.ListingDataMode;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.common.listing.ListingSnapshotBatchReadItem;
import com.bkanent.common.listing.ListingSnapshotBatchReadRequest;
import com.bkanent.common.listing.ListingSnapshotCheckItem;
import com.bkanent.common.listing.ListingSnapshotCheckRequest;
import com.bkanent.common.listing.ListingSourceSnapshot;
import com.bkanent.common.listing.ListingSourceStatus;
import com.bkanent.common.listing.ListingSourceVersionRef;
import com.bkanent.common.model.ListingComparisonFacts;
import com.bkanent.listing.comparison.model.ListingComparisonMetric;
import com.bkanent.listing.comparison.model.ListingComparisonReportResponse;
import com.bkanent.listing.comparison.model.ListingComparisonRow;
import com.bkanent.listing.source.ListingBusinessSourceService;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Owner-scoped compare/report lifecycle in the Listing domain. */
@Service
public class ListingComparisonService {
    public static final String RULES_VERSION = "listing-comparison-v1";
    private static final String CONTRACT = ListingBusinessResponse.VERSION;
    private final ListingBusinessSourceService sources;
    private final ListingComparisonReportStore store;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.listing.source.ListingBuyerMatchSource buyerSource;

    public ListingComparisonService(ListingBusinessSourceService sources, ListingComparisonReportStore store) {
        this.sources = sources;
        this.store = store;
    }

    public ListingComparisonReportResponse create(ListingComparisonCreateRequest request) {
        return create(request,null);
    }

    /** Studio 通用比较保持原 2–6 套及来源权限，另核原工件内容摘要和用户选择顺序。 */
    public ListingComparisonReportResponse createForStudio(List<com.bkanent.common.listing.RecommendationSelectionSource.HistorySource> expected){
        if(expected==null)throw ListingComparisonException.invalidRequest();
        VerifiedDomainAuthorization.requirePermission("compare.report.read.own");
        return create(new ListingComparisonCreateRequest(CONTRACT,expected.stream().map(ref->
            new ListingSourceVersionRef(ref.listingRef(),ref.revision())).toList(),false),expected);
    }

    private ListingComparisonReportResponse create(ListingComparisonCreateRequest request,
            List<com.bkanent.common.listing.RecommendationSelectionSource.HistorySource> expected) {
        validateRequest(request);
        requireReportOperation("compare.report.create");
        String actor = Long.toString(VerifiedDomainAuthorization.requireActorId());
        ListingSnapshotBatchReadRequest readRequest = new ListingSnapshotBatchReadRequest(CONTRACT, request.refs());
        List<ListingSnapshotBatchReadItem> read = sources.comparisonBatchRead(readRequest).items();
        List<ListingSourceSnapshot> snapshots = requireSnapshots(read, request.refs());
        if(expected!=null&&!expected.equals(snapshots.stream().map(s->new com.bkanent.common.listing.RecommendationSelectionSource.HistorySource(
                s.listingRef(),s.revision(),s.contentHash())).toList()))throw ListingComparisonException.staleSource();
        verifyCurrent(snapshots);

        requireReportOperation("compare.report.create");
        if (!actor.equals(Long.toString(VerifiedDomainAuthorization.requireActorId()))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        String sourceHash = ListingComparisonFingerprint.sourceVersionHash(snapshots);
        String cacheKey = ListingComparisonFingerprint.cacheKey(snapshots, RULES_VERSION, request.includeConclusion());
        // 通用领域旧缓存按集合；Studio 缓存另绑定明确选择顺序，不回错旧列顺序。来源标识禁止控制字符。
        if(expected!=null)cacheKey=com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(
            ("studio-comparison-v1:"+cacheKey+":"+expected.stream().map(s->s.listingRef().sourceSystem()+"\u0000"+s.listingRef().sourceId())
                .collect(java.util.stream.Collectors.joining("\u0001"))).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ListingComparisonReportResponse candidate = buildReport(UUID.randomUUID().toString().replace("-", ""),
                snapshots, request.includeConclusion());
        return ListingComparisonCardProjection.fill(store.createIfAbsent(actor, cacheKey, sourceHash, candidate));
    }

    /**
     * 新互动入口恰好两套。已核条件下的买方在售使用权限与旧通用管理快照权限独立；
     * 复用原报告领域方法、规则、卡片与持久存储，不再由 Studio 拼一套报告。
     */
    public ListingComparisonReportResponse createPair(ListingComparisonCreateRequest request,
            com.fasterxml.jackson.databind.JsonNode criteria,com.fasterxml.jackson.databind.JsonNode recommendationRef,
            java.util.function.Function<ListingRef,ListingSourceSnapshot> current) {
        validateRequest(request);
        if(request.refs().size()!=2||criteria==null||recommendationRef==null||current==null)
            throw ListingComparisonException.invalidRequest();
        requireReportOperation("compare.report.create");
        String actor=Long.toString(VerifiedDomainAuthorization.requireActorId());
        var verified=new ArrayList<ListingSourceSnapshot>();
        for(var selected:request.refs()){
            var actual=current.apply(selected.listingRef());
            if(actual==null||!selected.listingRef().equals(actual.listingRef())
                    ||!selected.expectedRevision().equals(actual.revision()))throw ListingComparisonException.staleSource();
            verified.add(actual);
        }
        // 两套同一轮真实源复查；任一版本或内容变化都不能生成旧选择报告。
        for(var source:verified){
            var latest=current.apply(source.listingRef());
            if(latest==null||!source.listingRef().equals(latest.listingRef())||!source.revision().equals(latest.revision())
                    ||!source.contentHash().equals(latest.contentHash()))throw ListingComparisonException.staleSource();
        }
        requireReportOperation("compare.report.create");
        if(!actor.equals(Long.toString(VerifiedDomainAuthorization.requireActorId())))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var report=buildReport(UUID.randomUUID().toString().replace("-",""),verified,request.includeConclusion());
        var candidate=new ListingComparisonReportResponse(report.reportId(),report.contractVersion(),report.rulesVersion(),
                report.createdAt(),report.dataMode(),report.sources(),report.rows(),report.metrics(),report.comparisonTableMarkdown(),
                report.conclusion(),report.pdfDownloadPath(),null,null,criteria.deepCopy(),recommendationRef.deepCopy());
        // 原缓存维度之外绑定本次条件、推荐版本和明确选择顺序；不混入旧2–6入口。
        String key=com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(("pair-v1:"+ListingComparisonFingerprint.cacheKey(verified,RULES_VERSION,request.includeConclusion())
                +":"+com.bkanent.common.a2a.workflow.MatchingCandidateProjection.criteriaHash(criteria)
                +":"+recommendationRef.toString()+":"+verified.stream().map(x->x.listingRef().sourceId()).toList())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return ListingComparisonCardProjection.fill(store.createIfAbsent(actor,key,ListingComparisonFingerprint.sourceVersionHash(verified),candidate));
    }

    /** 明确重新生成：原两套身份不变，每次独立操作保存一份新报告。 */
    public ListingComparisonReportResponse regeneratePair(String previousReportId,String generationRequestId,String inputHash,
            com.fasterxml.jackson.databind.JsonNode criteria,
            java.util.function.Function<ListingRef,ListingSourceSnapshot> current){
        requireReportOperation("compare.report.create");
        VerifiedDomainAuthorization.requirePermission("compare.report.read.own");
        String actor=Long.toString(VerifiedDomainAuthorization.requireActorId());
        var previous=store.findOwned(previousReportId,actor);
        if(previous.sources().size()!=2||previous.recommendationRef()==null||previous.criteria()==null||criteria==null||current==null)
            throw ListingComparisonException.invalidRequest();
        // 先重核历史权；真正撤权不允许回放旧数据，来源失去在售资格则由新生成入口判断。
        authorizeHistory(previous);requireSameReader(actor);
        boolean formal=previous.criteria().has("provenanceRefs");
        if(formal!=criteria.has("provenanceRefs")||!formal&&!previous.criteria().equals(criteria))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var repeated=store.findGeneration(actor,generationRequestId,inputHash);
        if(repeated!=null){
            var observation=authorizeHistory(repeated);requireSameReader(actor);requireReportOperation("compare.report.create");
            return ListingComparisonCardProjection.fill(repeated).withFreshness(
                com.bkanent.common.listing.ComparisonFreshness.now(observation));
        }
        var snapshots=new ArrayList<ListingSourceSnapshot>();
        for(var original:previous.sources()){
            var latest=current.apply(original.listingRef());
            if(latest==null||!original.listingRef().equals(latest.listingRef()))throw ListingComparisonException.sourceUnavailable();
            snapshots.add(latest);
        }
        // 双读同轮的当前事实；两套间出现版本/内容变化不提交不一致的新报告。
        for(var selected:snapshots){
            var latest=current.apply(selected.listingRef());
            if(latest==null||!selected.listingRef().equals(latest.listingRef())||!selected.revision().equals(latest.revision())
                    ||!selected.contentHash().equals(latest.contentHash()))throw ListingComparisonException.staleSource();
        }
        requireSameReader(actor);requireReportOperation("compare.report.create");
        boolean includeConclusion=!"未请求比较结论。".equals(previous.conclusion());
        var generated=buildReport(UUID.randomUUID().toString().replace("-",""),snapshots,includeConclusion);
        var candidate=new ListingComparisonReportResponse(generated.reportId(),generated.contractVersion(),generated.rulesVersion(),
            generated.createdAt(),generated.dataMode(),generated.sources(),generated.rows(),generated.metrics(),generated.comparisonTableMarkdown(),
            generated.conclusion(),generated.pdfDownloadPath(),null,null,criteria.deepCopy(),previous.recommendationRef().deepCopy(),
            null,previousReportId);
        String computationKey=ListingComparisonFingerprint.cacheKey(snapshots,RULES_VERSION,includeConclusion);
        // 计算指纹可以相同；独立生成请求的实例绝不采用旧计算缓存对应 reportId。
        var saved=store.createGeneration(actor,generationRequestId,inputHash,computationKey,
            ListingComparisonFingerprint.sourceVersionHash(snapshots),candidate);
        var observation=authorizeHistory(saved);requireSameReader(actor);
        return ListingComparisonCardProjection.fill(saved).withFreshness(com.bkanent.common.listing.ComparisonFreshness.now(observation));
    }

    public ListingComparisonReportResponse getOwned(String reportId) {
        String actor = requireReportReader();
        ListingComparisonReportResponse report = store.findOwned(reportId, actor);
        var observation=authorizeHistory(report);
        requireSameReader(actor);
        var freshness=com.bkanent.common.listing.ComparisonFreshness.now(observation);
        var view=ListingComparisonCardProjection.fill(report);
        // 此域只授予房源历史内容；正式买方私有运行态条件由原 Customer 源另核，原存储条件不改写。
        if(view.criteria()!=null&&view.criteria().has("provenanceRefs"))return new ListingComparisonReportResponse(
            view.reportId(),view.contractVersion(),view.rulesVersion(),view.createdAt(),view.dataMode(),view.sources(),view.rows(),view.metrics(),
            view.comparisonTableMarkdown(),view.conclusion(),view.pdfDownloadPath(),view.cards(),view.metricWinners(),null,view.recommendationRef(),freshness,view.previousReportId());
        return view.withFreshness(freshness);
    }

    public Resource loadPdf(String reportId) {
        String actor = requireReportReader();
        ListingComparisonReportResponse report = store.findOwned(reportId, actor);
        authorizeHistory(report);
        requireSameReader(actor);
        return store.loadPdf(reportId, actor);
    }

    /** 历史授权与来源观察独立；报告读取时附上当次观察元数据，不改写原快照。 */
    public com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation history(
            String reportId,List<com.bkanent.common.listing.RecommendationSelectionSource.HistorySource> expected){
        String actor=requireReportReader();
        var report=store.findOwned(reportId,actor);
        if(!historySources(report).equals(expected))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var observation=authorizeHistory(report);requireSameReader(actor);return observation;
    }
    private static List<com.bkanent.common.listing.RecommendationSelectionSource.HistorySource> historySources(ListingComparisonReportResponse report){
        return report.sources().stream().map(s->new com.bkanent.common.listing.RecommendationSelectionSource.HistorySource(
            s.listingRef(),s.revision(),s.contentHash())).toList();
    }
    private com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation authorizeHistory(ListingComparisonReportResponse report){
        if(report.recommendationRef()==null)return sources.comparisonHistory(historySources(report));
        if(buyerSource==null)throw ListingComparisonException.sourceUnavailable();
        return buyerSource.comparisonHistory(historySources(report));
    }

    private static void requireReportOperation(String operation){
        VerifiedDomainAuthorization.requireOperation(operation);
        // A2A 原角色可持多项权限，但本次主操作只能等于受签委派；MCP 已由工具精确绑定。
        if(!com.bkanent.common.authz.AuthzRequestScope.present()
                &&com.bkanent.common.mcp.authz.McpAuthorizationScope.current()==null
                &&com.bkanent.common.a2a.A2aCredentialContext.snapshot()!=null
                &&!operation.equals(com.bkanent.common.a2a.A2aCredentialContext.required().requireDelegatedOperation()))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }

    private String requireReportReader() {
        requireReportOperation("compare.report.read.own");
        return Long.toString(VerifiedDomainAuthorization.requireActorId());
    }

    private void requireSameReader(String actor) {
        VerifiedDomainAuthorization.requirePermission("compare.report.read.own");
        if (!actor.equals(Long.toString(VerifiedDomainAuthorization.requireActorId()))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
    }

    private void verifyCurrent(List<ListingSourceSnapshot> snapshots) {
        List<ListingSourceVersionRef> refs = snapshots.stream()
                .map(snapshot -> new ListingSourceVersionRef(snapshot.listingRef(), snapshot.revision())).toList();
        List<ListingSnapshotCheckItem> checks = sources.comparisonCheck(new ListingSnapshotCheckRequest(CONTRACT, refs)).items();
        if (checks == null || checks.size() != refs.size()) throw ListingComparisonException.sourceUnavailable();
        for (ListingSnapshotCheckItem check : checks) {
            switch (check.status()) {
                case CURRENT -> { }
                case STALE -> throw ListingComparisonException.staleSource();
                case NOT_ACCESSIBLE -> throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                case UNAVAILABLE -> throw ListingComparisonException.sourceUnavailable();
            }
        }
    }

    private List<ListingSourceSnapshot> requireSnapshots(List<ListingSnapshotBatchReadItem> read,
                                                         List<ListingSourceVersionRef> refs) {
        if (read == null || read.size() != refs.size()) throw ListingComparisonException.sourceUnavailable();
        List<ListingSourceSnapshot> result = new ArrayList<>(read.size());
        for (int i = 0; i < refs.size(); i++) {
            ListingSnapshotBatchReadItem item = read.get(i);
            if (item == null || !refs.get(i).listingRef().equals(item.listingRef())) {
                throw ListingComparisonException.sourceUnavailable();
            }
            if (item.status() == ListingSourceStatus.NOT_ACCESSIBLE) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            if (item.status() == ListingSourceStatus.UNAVAILABLE) throw ListingComparisonException.sourceUnavailable();
            if (item.status() != ListingSourceStatus.CURRENT || item.snapshot() == null) {
                throw ListingComparisonException.staleSource();
            }
            result.add(item.snapshot());
        }
        return List.copyOf(result);
    }

    private ListingComparisonReportResponse buildReport(String reportId,
                                                        List<ListingSourceSnapshot> snapshots,
                                                        boolean includeConclusion) {
        List<ListingComparisonRow> rows = snapshots.stream().map(this::toRow).toList();
        List<ListingComparisonMetric> metrics = ListingComparisonCardProjection.metrics(snapshots);
        return new ListingComparisonReportResponse(reportId, CONTRACT, RULES_VERSION, Instant.now(),
                dataMode(snapshots), snapshots, rows, metrics, markdown(rows),
                conclusion(snapshots, includeConclusion), "/listings/comparisons/" + reportId + "/pdf");
    }

    private ListingComparisonRow toRow(ListingSourceSnapshot snapshot) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("areaSquareMetres", text(snapshot.facts().areaSquareMetres()));
        // 非人民币金额保留卡片原币种，不能写成表格的人民币总价。
        values.put("totalPriceCny", ListingComparisonCardProjection.totalPriceOf(snapshot) == null ? "未知"
                : snapshot.facts().totalPrice().amount());
        BigDecimal unitPrice = ListingComparisonFacts.unitPriceYuan(snapshot);
        values.put("unitPriceCnyPerSquareMetre", unitPrice == null ? "未知" : unitPrice.toPlainString());
        for (String key : List.of("layout", "floorLevel", "decoration", "schoolZone", "traffic",
                "verificationStatus", "status")) {
            values.put(key, snapshot.facts().attributes().getOrDefault(key, "未知"));
        }
        return new ListingComparisonRow(snapshot.listingRef(), text(snapshot.facts().title()), values);
    }

    private String markdown(List<ListingComparisonRow> rows) {
        StringBuilder table = new StringBuilder("| 来源 | 房源 | 面积㎡ | 总价CNY | 单价CNY/㎡ | 户型 | 楼层 | 装修 | 学区 | 交通 | 状态 |\n")
                .append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |\n");
        for (ListingComparisonRow row : rows) {
            table.append("| ").append(escape(row.listingRef().sourceSystem() + "/" + row.listingRef().sourceId()))
                    .append(" | ").append(escape(row.title()));
            for (String key : List.of("areaSquareMetres", "totalPriceCny", "unitPriceCnyPerSquareMetre",
                    "layout", "floorLevel", "decoration", "schoolZone", "traffic", "status")) {
                table.append(" | ").append(escape(row.values().get(key)));
            }
            table.append(" |\n");
        }
        return table.toString();
    }

    private String conclusion(List<ListingSourceSnapshot> snapshots, boolean include) {
        if (!include) return "未请求比较结论。";
        var cheapest = snapshots.stream().filter(item -> ListingComparisonCardProjection.totalPriceOf(item) != null)
                .min(Comparator.comparing(ListingComparisonCardProjection::totalPriceOf)).orElse(null);
        var largest = snapshots.stream().filter(item -> area(item) != null)
                .max(Comparator.comparing(this::area)).orElse(null);
        if (cheapest == null && largest == null) return "总价和面积均缺少可比数据，暂不能得出排序结论。";
        return "共比较 " + snapshots.size() + " 套房源。总价最低："
                + (cheapest == null ? "未知" : text(cheapest.facts().title())) + "；面积最大："
                + (largest == null ? "未知" : text(largest.facts().title()))
                + "。所有结论均基于报告记录的当前来源版本。";
    }

    private ListingDataMode dataMode(List<ListingSourceSnapshot> snapshots) {
        List<ListingDataMode> modes = snapshots.stream().map(ListingSourceSnapshot::dataMode).distinct().toList();
        if (modes.contains(ListingDataMode.UNKNOWN)) return ListingDataMode.UNKNOWN;
        return modes.size() == 1 ? modes.get(0) : ListingDataMode.MIXED;
    }

    private void validateRequest(ListingComparisonCreateRequest request) {
        if (request == null || !CONTRACT.equals(request.contractVersion()) || request.refs() == null
                || request.refs().size() < 2 || request.refs().size() > 6) {
            throw ListingComparisonException.invalidRequest();
        }
        java.util.Set<ListingRef> unique = new java.util.HashSet<>();
        for (ListingSourceVersionRef ref : request.refs()) {
            if (ref == null || ref.listingRef() == null || !unique.add(ref.listingRef())
                    || ref.expectedRevision() == null || ref.expectedRevision().isBlank()) {
                throw ListingComparisonException.invalidRequest();
            }
        }
    }

    private BigDecimal area(ListingSourceSnapshot source) {
        return source.facts().areaSquareMetres() == null ? null : new BigDecimal(source.facts().areaSquareMetres());
    }

    private static String text(String value) { return value == null || value.isBlank() ? "未知" : value; }
    private static String escape(String value) { return text(value).replace("|", "\\|").replace("\r", " ").replace("\n", " "); }
}
