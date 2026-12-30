package com.bkanent.listing.source;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.listing.ListingBusinessResponse;
import com.bkanent.common.listing.ListingBusinessSearchRequest;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import com.bkanent.common.listing.ListingSnapshotBatchReadItem;
import com.bkanent.common.listing.ListingSnapshotBatchReadRequest;
import com.bkanent.common.listing.ListingSnapshotCheckItem;
import com.bkanent.common.listing.ListingSnapshotCheckRequest;
import com.bkanent.common.listing.ListingSourceStatus;
import com.bkanent.common.listing.ListingSourceVersionRef;
import com.bkanent.common.listing.ListingSourceSnapshot;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

@Service
public class ListingBusinessSourceService {
    private static final String CONTRACT = ListingBusinessResponse.VERSION;
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    private static final int MAX_REFS = 20;
    private final ListingSourceAdapter source;
    private com.bkanent.listing.service.ListingHrStoreContinuation hrContinuation;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrContinuation(com.bkanent.listing.service.ListingHrStoreContinuation source){hrContinuation=source;}

    public ListingBusinessSourceService(ListingSourceAdapter source) {
        this.source = source;
    }

    public ListingBusinessResponse<ListingSourceSnapshot> search(ListingBusinessSearchRequest request) {
        return search(request,this::requireReadScope);
    }

    /** 对比技能已明确委派创建动作；房源搜索只作为本次对比的独立来源读权。 */
    public ListingBusinessResponse<ListingSourceSnapshot> searchComparison(ListingBusinessSearchRequest request){
        return search(request,this::comparisonReadScope);
    }

    private ListingBusinessResponse<ListingSourceSnapshot> search(ListingBusinessSearchRequest request,Supplier<ListingAccessScope> verifiedScope) {
        if (request == null) throw ListingBusinessApiException.invalidArgument();
        requireContract(request.contractVersion());
        String keyword = request.keyword();
        if (keyword != null && (keyword.length() > 256 || keyword.chars().anyMatch(Character::isISOControl))) {
            throw ListingBusinessApiException.invalidArgument();
        }
        if (request.cursor() != null && request.cursor().length() > 512) throw ListingBusinessApiException.invalidArgument();
        int limit = request.limit() == null ? DEFAULT_LIMIT : request.limit();
        if (limit < 1 || limit > MAX_LIMIT) throw ListingBusinessApiException.invalidArgument();
        ListingAccessScope scope = verifiedScope.get();
        ListingSourcePage page = call(() -> source.search(
                new ListingBusinessSearchRequest(CONTRACT, keyword, request.cursor(), limit), scope));
        if(!scope.equals(verifiedScope.get()))throw ListingBusinessApiException.authenticationRequired();
        return new ListingBusinessResponse<>(CONTRACT, page.items(), page.nextCursor());
    }

    ListingAccessScope marketingReadScope() { return requireReadScope(); }

    ListingSourcePage searchForSaleMarketingCandidates(String cursor, int limit, ListingAccessScope scope) {
        if (!(source instanceof LegacyLocalListingSourceAdapter local)) throw ListingBusinessApiException.dependencyUnavailable();
        return call(() -> local.searchForSaleMarketingCandidates(cursor, limit, scope));
    }

    LegacyLocalListingSourceAdapter.TradeCandidatePage searchTradeMarketingCandidates(
            boolean completed, String cursor, int limit, ListingAccessScope scope,
            Set<String> includes, Set<String> excludes) {
        if (!(source instanceof LegacyLocalListingSourceAdapter local)) throw ListingBusinessApiException.dependencyUnavailable();
        return call(() -> local.searchTradeMarketingCandidates(completed, cursor, limit, scope, includes, excludes));
    }

    ListingMarketingCandidatePage.Item checkMarketingCandidate(ListingRef ref, String use, ListingAccessScope scope) {
        if (!(source instanceof LegacyLocalListingSourceAdapter local)) throw ListingBusinessApiException.dependencyUnavailable();
        return call(() -> local.checkMarketingCandidate(ref, use, scope));
    }

    public ListingBusinessResponse<ListingSnapshotBatchReadItem> batchRead(ListingSnapshotBatchReadRequest request) {
        return batchRead(request, this::requireReadScope);
    }

    /** 创建报告已由领域入口核实主操作，不把附属读取权限冒充另一 MCP 工具。 */
    public ListingBusinessResponse<ListingSnapshotBatchReadItem> comparisonBatchRead(ListingSnapshotBatchReadRequest request){
        return batchRead(request,this::comparisonReadScope);
    }

    /** Official A2A snapshot reads use the exact delegated scope and the local Listing authority. */
    public ListingSnapshotBatchReadItem readWorkflowSnapshot(ListingRef ref) {
        ListingAccessScope scope = requireWorkflowReadScope();
        if (!(source instanceof LegacyLocalListingSourceAdapter local)) {
            throw ListingBusinessApiException.dependencyUnavailable();
        }
        var versionRef = new ListingSourceVersionRef(ref, null);
        var item = call(() -> local.readWorkflowSnapshot(ref, scope));
        validateBatchReadResult(List.of(versionRef), List.of(item));
        if (!scope.equals(requireWorkflowReadScope())) throw ListingBusinessApiException.authenticationRequired();
        return item;
    }

    /** 营销 V3 本人纯生成：委托的精确业务读，复用原营销事实投影及在售/成交排除 SQL，不走宽泛检索快照。 */
    public ListingSnapshotBatchReadItem readStudioOwnWorkflowSnapshot(ListingRef ref){
        var auth=com.bkanent.common.authz.AuthzRequestScope.requireCurrent();
        com.bkanent.common.authz.AuthzRequestScope.requireOperation(com.bkanent.common.marketing.StudioMarketingGeneration.OPERATION);
        com.bkanent.common.authz.AuthzRequestScope.requireOperation("listing.read");
        Long broker=com.bkanent.common.authz.AuthzRequestScope.businessIdentity("BROKER");
        if(broker==null||broker<=0||!(source instanceof LegacyLocalListingSourceAdapter local))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var scope=new ListingAccessScope(com.bkanent.common.authz.AuthzRequestScope.actorId(),broker,false);
        var item=call(()->local.readWorkflowSnapshot(ref,scope));
        validateBatchReadResult(List.of(new ListingSourceVersionRef(ref,null)),List.of(item));
        com.bkanent.common.authz.AuthzRequestScope.requireCurrent();return item;
    }

    public ListingSnapshotBatchReadItem readWorkflowSnapshot(ListingRef ref,String purpose,String run) {
        var continued=com.bkanent.common.authz.HrHandoffStoreContinuation.parse(run);
        if(continued==null)return readWorkflowSnapshot(ref);
        if(!run.equals(A2aCredentialContext.required().authorizationContext().runId()))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if(hrContinuation==null||!"legacy-local".equals(ref.sourceSystem())||!Long.toString(continued.listing()).equals(ref.sourceId())
                ||!(source instanceof LegacyLocalListingSourceAdapter local))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return hrContinuation.read(continued,purpose,original->local.readContinuationSnapshot(ref,original,continued.listingVersion()));
    }

    /** 同原在售快照规则，只比原用户和确切版，永不向部门返回挂牌正文。 */
    public boolean matchesAcceptedPublication(long applicant,long listing,long version,String hash) {
        if(!(source instanceof LegacyLocalListingSourceAdapter local))throw ListingBusinessApiException.dependencyUnavailable();
        var ref=new ListingRef("legacy-local",Long.toString(listing));
        var item=call(()->local.readWorkflowSnapshot(ref,new ListingAccessScope(applicant,null,false)));
        return item.status()==ListingSourceStatus.CURRENT&&item.snapshot()!=null
                &&("listing-v"+version).equals(item.snapshot().revision())&&hash.equals(item.snapshot().contentHash());
    }

    public ListingMarketingCandidatePage.Item checkWorkflowTradeSource(ListingMarketingCandidateCheckInput input) {
        if (input == null || !Set.of("SHOWCASE", "COMPLETED_CASE").contains(input.marketingUse())) {
            throw ListingBusinessApiException.invalidArgument();
        }
        var before = requireTradeWorkflowScope();
        var item = checkMarketingCandidate(input.listingRef(), input.marketingUse(), before);
        if (!before.equals(requireTradeWorkflowScope())) throw ListingBusinessApiException.authenticationRequired();
        if (item == null) return null;
        if (!input.expectedListingVersion().equals(item.listingVersion()) || !input.expectedBasisRef().equals(item.basisRef())) {
            throw ListingBusinessApiException.sourceVersionConflict();
        }
        return item;
    }

    public List<ListingSourceVersionRef> findWorkflowCaseAlternatives(ListingMarketingCandidateCheckInput input) {
        return findCaseAlternatives(input, ListingBusinessSourceService::requireTradeWorkflowScope);
    }

    public List<ListingSourceVersionRef> findCaseAlternatives(ListingMarketingCandidateCheckInput input,
            java.util.function.Supplier<ListingAccessScope> verifiedScope) {
        if (input == null || !"COMPLETED_CASE".equals(input.marketingUse())) {
            throw ListingBusinessApiException.invalidArgument();
        }
        var scope = verifiedScope.get();
        // 只取案例本人同区在售房，不允许全量读取或旧经纪号回退。
        var own = new ListingAccessScope(scope.actorId(), null, false);
        if (!(source instanceof LegacyLocalListingSourceAdapter local)) {
            throw ListingBusinessApiException.dependencyUnavailable();
        }
        var result = call(() -> local.caseAlternatives(input, own));
        if (!scope.equals(verifiedScope.get())) throw ListingBusinessApiException.authenticationRequired();
        return result;
    }

    private static ListingAccessScope requireTradeWorkflowScope() {
        var lease = A2aCredentialContext.required();
        // 只接受本次委派的本人房源读权，且发起人同时持本人营销草稿权；不吃全量或旧经纪号回退。
        if (!"listing.read".equals(lease.requireDelegatedOperation())) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        lease.requireOperation("marketing.draft.write.own");
        try {
            return new ListingAccessScope(Long.parseLong(lease.authorizationContext().actorId()), null, false);
        } catch (IllegalArgumentException failure) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
    }

    private static ListingAccessScope requireWorkflowReadScope() {
        var lease = A2aCredentialContext.required();
        String operation = lease.requireDelegatedOperation();
        boolean wide = "listing.read.all".equals(operation);
        if (!wide && !"listing.read".equals(operation)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var authorization = lease.authorizationContext();
        try {
            return new ListingAccessScope(Long.parseLong(authorization.actorId()),
                    wide ? null : authorization.businessIdentities().get("BROKER"), wide);
        } catch (IllegalArgumentException failure) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
    }

    /** Context-only internal RPC path; the supplied proof is reverified after source access. */
    public ListingBusinessResponse<ListingSnapshotBatchReadItem> batchRead(
            ListingSnapshotBatchReadRequest request, Supplier<ListingAccessScope> verifiedScope) {
        validateRefs(request == null ? null : request.contractVersion(), request == null ? null : request.refs(), false);
        if (verifiedScope == null) throw ListingBusinessApiException.authenticationRequired();
        ListingAccessScope scope = verifiedScope.get();
        List<ListingSnapshotBatchReadItem> items = call(() -> source.batchRead(request, scope));
        validateBatchReadResult(request.refs(), items);
        if (!scope.equals(verifiedScope.get())) throw ListingBusinessApiException.authenticationRequired();
        return new ListingBusinessResponse<>(CONTRACT, items, null);
    }

    public ListingBusinessResponse<ListingSnapshotCheckItem> check(ListingSnapshotCheckRequest request) {
        return check(request,this::requireReadScope);
    }

    public ListingBusinessResponse<ListingSnapshotCheckItem> comparisonCheck(ListingSnapshotCheckRequest request){
        return check(request,this::comparisonReadScope);
    }

    private ListingBusinessResponse<ListingSnapshotCheckItem> check(ListingSnapshotCheckRequest request,Supplier<ListingAccessScope> verifiedScope) {
        validateRefs(request == null ? null : request.contractVersion(), request == null ? null : request.refs(), true);
        ListingAccessScope scope = verifiedScope.get();
        List<ListingSnapshotCheckItem> items;
        try {
            items = source.check(request, scope);
        } catch (ListingSourceUnavailableException unavailable) {
            items = request.refs().stream().map(ref -> new ListingSnapshotCheckItem(
                    ref.listingRef(), ref.expectedRevision(), ListingSourceStatus.UNAVAILABLE)).toList();
        }
        validateCheckResult(request.refs(), items);
        if(!scope.equals(verifiedScope.get()))throw ListingBusinessApiException.authenticationRequired();
        return new ListingBusinessResponse<>(CONTRACT, items, null);
    }

    /** 通用历史只核原存储事实的权限；当前候选查询/创建仍使用原在售及版本校验。 */
    public com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation comparisonHistory(
            List<com.bkanent.common.listing.RecommendationSelectionSource.HistorySource> refs){
        VerifiedDomainAuthorization.requirePermission("compare.report.read.own");
        var scope=historyScope();
        var request=new ListingSnapshotCheckRequest(CONTRACT,refs.stream().map(ref->new ListingSourceVersionRef(ref.listingRef(),ref.revision())).toList());
        validateRefs(CONTRACT,request.refs(),true);
        com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation observation;
        if(source instanceof LegacyLocalListingSourceAdapter local){
            call(()->{local.requireHistoryAccess(refs,scope);return true;});
            observation=local.observeHistory(refs);
            // 观察期间真实权限/归属变化不得被普通变化提醒吞掉。
            call(()->{local.requireHistoryAccess(refs,scope);return true;});
        }else{
            // 隔离 fixture 或受控源仍以其既有可见性结果为准；未知授权不输出历史。
            var items=call(()->source.check(request,scope));
            validateCheckResult(request.refs(),items);
            boolean changed=false;
            for(var item:items)switch(item.status()){
                case CURRENT -> {}
                case STALE -> changed=true;
                case NOT_ACCESSIBLE -> throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                case UNAVAILABLE -> throw ListingBusinessApiException.dependencyUnavailable();
            }
            observation=changed?com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CHANGED:
                com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CURRENT;
        }
        if(!scope.equals(historyScope()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        VerifiedDomainAuthorization.requirePermission("compare.report.read.own");return observation;
    }

    private ListingAccessScope comparisonReadScope(){
        VerifiedDomainAuthorization.requirePermission("compare.report.create");
        boolean wide=VerifiedDomainAuthorization.hasOperation("listing.read.all");
        VerifiedDomainAuthorization.requirePermission(wide?"listing.read.all":"listing.read");
        return new ListingAccessScope(VerifiedDomainAuthorization.requireActorId(),wide?null:VerifiedDomainAuthorization.brokerIdentityOrNull(),wide);
    }

    private ListingAccessScope historyScope(){
        boolean wide=VerifiedDomainAuthorization.hasOperation("listing.read.all");
        // MCP 的委派动作是报告读取，附加的真实房源权限独立核实。
        VerifiedDomainAuthorization.requirePermission(wide?"listing.read.all":"listing.read");
        return new ListingAccessScope(VerifiedDomainAuthorization.requireActorId(),wide?null:VerifiedDomainAuthorization.brokerIdentityOrNull(),wide);
    }

    private ListingAccessScope requireReadScope() {
        boolean businessWide = VerifiedDomainAuthorization.hasOperation("listing.read.all");
        if(!com.bkanent.common.authz.AuthzRequestScope.present()){
            var mcp=com.bkanent.common.mcp.authz.McpAuthorizationScope.current();
            if(mcp!=null){
                // 来源工具按当前签名的精确读码确定范围，不因同一人的其他宽权限扩大本次委托。
                businessWide="listing.read.all".equals(mcp.operation());
            }else if(A2aCredentialContext.snapshot()!=null){
                return requireWorkflowReadScope();
            }
        }
        VerifiedDomainAuthorization.requireOperation(businessWide ? "listing.read.all" : "listing.read");
        Long brokerId = businessWide ? null : VerifiedDomainAuthorization.brokerIdentityOrNull();
        return new ListingAccessScope(VerifiedDomainAuthorization.requireActorId(), brokerId, businessWide);
    }

    private static void requireContract(String version) {
        if (!CONTRACT.equals(version)) throw ListingBusinessApiException.unsupportedContractVersion();
    }

    private static void validateRefs(String contractVersion, List<ListingSourceVersionRef> refs, boolean requireExpected) {
        requireContract(contractVersion);
        if (refs == null || refs.isEmpty() || refs.size() > MAX_REFS) throw ListingBusinessApiException.invalidArgument();
        Set<ListingRef> unique = new HashSet<>();
        for (ListingSourceVersionRef ref : refs) {
            if (ref == null || ref.listingRef() == null || !unique.add(ref.listingRef())
                    || requireExpected && (ref.expectedRevision() == null || ref.expectedRevision().isBlank())) {
                throw ListingBusinessApiException.invalidArgument();
            }
        }
    }

    private static void validateBatchReadResult(List<ListingSourceVersionRef> requested,
                                                List<ListingSnapshotBatchReadItem> items) {
        if (items == null || items.size() != requested.size()) throw ListingBusinessApiException.dependencyUnavailable();
        for (int i = 0; i < requested.size(); i++) {
            ListingSnapshotBatchReadItem item = items.get(i);
            if (item == null || !requested.get(i).listingRef().equals(item.listingRef())) {
                throw ListingBusinessApiException.dependencyUnavailable();
            }
            if (item.status() == ListingSourceStatus.UNAVAILABLE) throw ListingBusinessApiException.dependencyUnavailable();
            if (item.status() == ListingSourceStatus.STALE) {
                if (requested.get(i).expectedRevision() == null) throw ListingBusinessApiException.dependencyUnavailable();
                throw ListingBusinessApiException.sourceVersionConflict();
            }
            if (item.status() == ListingSourceStatus.CURRENT) {
                if (!item.listingRef().equals(item.snapshot().listingRef())) {
                    throw ListingBusinessApiException.dependencyUnavailable();
                }
                if (requested.get(i).expectedRevision() != null
                        && !requested.get(i).expectedRevision().equals(item.snapshot().revision())) {
                    throw ListingBusinessApiException.sourceVersionConflict();
                }
            }
        }
    }

    private static void validateCheckResult(List<ListingSourceVersionRef> requested,
                                            List<ListingSnapshotCheckItem> items) {
        if (items == null || items.size() != requested.size()) throw ListingBusinessApiException.dependencyUnavailable();
        for (int i = 0; i < requested.size(); i++) {
            ListingSnapshotCheckItem item = items.get(i);
            ListingSourceVersionRef ref = requested.get(i);
            if (item == null || !ref.listingRef().equals(item.listingRef())
                    || !ref.expectedRevision().equals(item.expectedRevision())) {
                throw ListingBusinessApiException.dependencyUnavailable();
            }
        }
    }

    private static <T> T call(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (ListingSourceUnavailableException unavailable) {
            throw ListingBusinessApiException.dependencyUnavailable();
        }
    }
}
