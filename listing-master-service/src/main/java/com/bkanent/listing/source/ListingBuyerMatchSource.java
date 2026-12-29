package com.bkanent.listing.source;

import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.bkanent.common.listing.*;
import com.bkanent.common.rag.AuthRagPrincipal;
import com.bkanent.common.rag.RagContextAuthorizedBuyerMatchReadRequest;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.model.ListingBuyerSearchQuery;
import com.bkanent.listing.rag.ListingRagIdentity;
import com.bkanent.listing.service.ListingDomainService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 复用实际买方在售查找/详情入口及原版本，不读公开网页、RAG、旧列表缓存或营销归属。 */
@Service
public final class ListingBuyerMatchSource {
    private final ListingDomainService domain;
    private final JdbcTemplate jdbc;
    private final ListingSourceProperties properties;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired
    private com.bkanent.listing.service.ListingManagementService management;
    public ListingBuyerMatchSource(ListingDomainService domain,JdbcTemplate jdbc,ListingSourceProperties properties,ObjectMapper json){
        this.domain=domain;this.jdbc=jdbc;this.properties=properties;this.json=json;
    }
    public ListingBuyerMatchRead.Reply read(RagContextAuthorizedBuyerMatchReadRequest request,Supplier<AuthRagPrincipal> scope){
        if(request==null||scope==null)throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        return read(request.requestId(),request.query(),request.authorizationContext().companyId(),scope,false);
    }
    private static AuthRagPrincipal recommendationScope(){
        return recommendationScope(false);
    }
    private static AuthRagPrincipal recommendationScope(boolean pair){
        var lease=com.bkanent.common.a2a.A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var ctx=lease.authorizationContext();
        String operation=lease.requireDelegatedOperation();
        if(pair){
            if(!"compare.report.create".equals(operation))throw new RagException(RagErrorCode.FORBIDDEN);
            lease.requireOperation(ctx.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        }
        if((!pair&&!Set.of("listing.read","listing.read.all").contains(operation))||ctx.companyId()==null
                ||ctx.companyId()<=0||ctx.businessIdentities().getOrDefault("BROKER",0L)<=0)
            throw new RagException(RagErrorCode.FORBIDDEN);
        return new AuthRagPrincipal(Long.parseLong(ctx.actorId()),"SIGNED",true,true,
                Math.min(ctx.expiresAtEpochSecond(),lease.freshness().notAfterEpochSecond()),
                AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION,ctx.permissionRevision(),ctx.credentialEpoch(),
                false,List.of(),ctx.allowedOperations(),null);
    }
    public ListingBuyerMatchRead.Reply recommendationRead(ListingBuyerMatchRead.Query query){
        recommendationScope();
        var ctx=com.bkanent.common.a2a.A2aCredentialContext.required().authorizationContext();
        return read(java.util.UUID.randomUUID().toString(),query,ctx.companyId(),ListingBuyerMatchSource::recommendationScope,false);
    }
    /** 正式匹配已受权的确切候选，重新核其当前版本、实际区域、在售、公司和使用权限。 */
    public ListingSourceSnapshot recommendationCurrent(ListingRef ref,com.fasterxml.jackson.databind.JsonNode criteria){
        return current(ref,criteria,null,false);
    }
    public ListingSourceSnapshot comparisonCurrent(ListingRef ref,com.fasterxml.jackson.databind.JsonNode criteria,String projectKey){
        return current(ref,criteria,projectKey,true);
    }
    /** 新生成资格检查；只有先证实同公司历史可用权，才区分原房源失售与硬条件不符。 */
    public ListingSourceSnapshot comparisonRegenerationCurrent(ListingRef ref,com.fasterxml.jackson.databind.JsonNode criteria,String projectKey){
        var before=recommendationScope(true);
        var ctx=com.bkanent.common.a2a.A2aCredentialContext.required().authorizationContext();
        if(!"legacy-local".equals(properties.getProvider())||!"legacy-local".equals(ref.sourceSystem())
                ||!ref.sourceId().matches("[1-9][0-9]{0,18}"))throw unavailable();
        var stored=domain.getById(Long.parseLong(ref.sourceId()));
        if(stored==null||!Integer.valueOf(0).equals(stored.getDeleted())||!sameCompany(stored,ctx.companyId()))
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        var row=domain.findProspectListing(stored.getId());
        if(row==null)throw com.bkanent.listing.comparison.ListingComparisonException.regenerationOffSale();
        if(!sameCompany(row,ctx.companyId()))
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        if(!eligible(row,before,ctx.companyId(),criteria)||!sameProject(row,projectKey))
            throw com.bkanent.listing.comparison.ListingComparisonException.regenerationConditions();
        var actual=snapshot(row);
        if(!before.equals(recommendationScope(true)))throw new RagException(RagErrorCode.FORBIDDEN);
        return actual;
    }

    private ListingSourceSnapshot current(ListingRef ref,com.fasterxml.jackson.databind.JsonNode criteria,String projectKey,boolean pair){
        var before=recommendationScope(pair);var ctx=com.bkanent.common.a2a.A2aCredentialContext.required().authorizationContext();
        if(!"legacy-local".equals(properties.getProvider())||!"legacy-local".equals(ref.sourceSystem())
                ||!ref.sourceId().matches("[1-9][0-9]{0,18}"))throw unavailable();
        var row=domain.findProspectListing(Long.parseLong(ref.sourceId()));
        if(!eligible(row,before,ctx.companyId(),criteria)||!sameProject(row,projectKey))throw new RagException(RagErrorCode.FORBIDDEN);
        var actual=snapshot(row);
        var after=recommendationScope(pair);
        if(!before.equals(after))throw new RagException(RagErrorCode.FORBIDDEN);
        return actual;
    }
    /** 本人作品当前展示只核原引用，不按旧所有人限制同公司买方可使用的在售房源。 */
    public boolean recommendationVersionsCurrent(ListingSnapshotCheckRequest request,Supplier<AuthRagPrincipal> readers){
        var ctx=com.bkanent.common.authz.AuthzRequestScope.requireCurrent().context();
        if(ctx.companyId()==null||ctx.companyId()<=0||ctx.businessIdentities().getOrDefault("BROKER",0L)<=0)
            throw new RagException(RagErrorCode.FORBIDDEN);
        if(!"legacy-local".equals(properties.getProvider()))throw unavailable();
        var principal=readers.get();var seen=new HashSet<ListingRef>();
        for(var expected:request.refs()){
            if(expected==null||expected.listingRef()==null||!seen.add(expected.listingRef())
                    ||!"legacy-local".equals(expected.listingRef().sourceSystem())
                    ||expected.expectedRevision()==null||!expected.expectedRevision().matches("listing-v[0-9]{1,19}")
                    ||!expected.listingRef().sourceId().matches("[1-9][0-9]{0,18}"))throw unavailable();
            var row=domain.findProspectListing(Long.parseLong(expected.listingRef().sourceId()));
            if(row==null||!ListingRagIdentity.canRead(principal,row)||!sameCompany(row,ctx.companyId())
                    ||!expected.expectedRevision().equals("listing-v"+row.getVersion()))return false;
        }
        com.bkanent.common.authz.AuthzRequestScope.requireCurrent();
        return principal.equals(readers.get());
    }

    /** 新互动报告历史只使用原已存储同公司快照；不读取新的未挂牌事实给买方。 */
    public com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation comparisonHistory(
            List<com.bkanent.common.listing.RecommendationSelectionSource.HistorySource> refs) {
        var before=historyContext();
        for(var expected:refs)requireHistorySource(expected,before.companyId());
        boolean changed=false,unknown=false;
        for(var expected:refs){
            try {
                var row=domain.getById(Long.parseLong(expected.listingRef().sourceId()));
                if(row==null){unknown=true;continue;}
                var observed=snapshot(row);
                if(!expected.revision().equals(observed.revision())||!expected.contentHash().equals(observed.contentHash()))changed=true;
                // 正式签约占位等可售资格变化不能把旧报告当作新候选，也不自动撤掉历史用权。
                if(domain.findProspectListing(row.getId())==null)changed=true;
            }catch(RuntimeException failure){unknown=true;}
        }
        for(var expected:refs)requireHistorySource(expected,before.companyId());
        if(!before.equals(historyContext()))throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
        return unknown?com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.UNVERIFIED:
            changed?com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CHANGED:
                com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CURRENT;
    }
    private com.bkanent.common.authz.AuthorizationContext historyContext(){
        var ctx=com.bkanent.common.a2a.VerifiedDomainAuthorization.requireVerifiedContext().context();
        com.bkanent.common.a2a.VerifiedDomainAuthorization.requirePermission("compare.report.read.own");
        com.bkanent.common.a2a.VerifiedDomainAuthorization.requirePermission(ctx.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        if(ctx.companyId()==null||ctx.companyId()<=0||ctx.businessIdentities().getOrDefault("BROKER",0L)<=0)
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        return ctx;
    }
    private void requireHistorySource(com.bkanent.common.listing.RecommendationSelectionSource.HistorySource expected,long company){
        var ref=expected.listingRef();
        if(!"legacy-local".equals(properties.getProvider())||!"legacy-local".equals(ref.sourceSystem())||!ref.sourceId().matches("[1-9][0-9]{0,18}"))
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        try {
            var row=domain.getById(Long.parseLong(ref.sourceId()));
            if(row==null||!Integer.valueOf(0).equals(row.getDeleted())||!sameCompany(row,company))
                throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        }catch(com.bkanent.common.authz.AuthzException e){throw e;}
        catch(RuntimeException unavailable){throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    public ListingBuyerMatchRead.Reply comparisonCandidates(String requestId,ListingBuyerMatchRead.Query query,Supplier<AuthRagPrincipal> scope){
        var ctx=com.bkanent.common.authz.AuthzRequestScope.requireCurrent().context();
        com.bkanent.common.authz.AuthzRequestScope.requireOperation("compare.report.create");
        com.bkanent.common.authz.AuthzRequestScope.requireBrokerIdentity();
        if(query==null||query.check())throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        return read(requestId,query,ctx.companyId(),scope,false);
    }
    public ListingBuyerMatchRead.Reply recordCheck(String requestId,ListingBuyerMatchRead.Query query,Long company,Supplier<AuthRagPrincipal> scope){
        if(query==null||!query.check()||company==null||company<=0)throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        return recordCheck(requestId,query,company,scope,false);
    }
    public ListingBuyerMatchRead.Reply recordCheck(String requestId,ListingBuyerMatchRead.Query query,Long company,Supplier<AuthRagPrincipal> scope,boolean history){
        if(query==null||!query.check()||company==null||company<=0)throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        return read(requestId,query,company,scope,history);
    }
    private ListingBuyerMatchRead.Reply read(String requestId,ListingBuyerMatchRead.Query query,Long company,Supplier<AuthRagPrincipal> scope,boolean history){
        try{
            var principal=scope.get();
            // 保留旧 A2A 缺公司事实先走原签名/范围拒绝，不在验证前拆箱。
            if(company==null||company<=0)throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
            if(!"legacy-local".equals(properties.getProvider()))throw unavailable();
            var criteria=json.createObjectNode().put("budgetUpperYuan",query.budgetUpperYuan());
            criteria.putArray("regionRefs").add(query.districtCode());
            if(query.bedrooms()!=null||query.livingRooms()!=null){
                criteria.set("exactLayout",new MatchingHardCriteria.Layout(query.bedrooms(),query.livingRooms()).toJson(json));
            }
            List<ListingSnapshotBatchReadItem> items=new ArrayList<>();
            String next=null;
            if(query.check()){
                // 末时逐项读当前 prospect 真源：下架/主签约/删除/越域均不得回旧事实。
                for(var expected:query.refs()){
                    var actual=domain.findProspectListing(Long.parseLong(expected.listingRef().sourceId()));
                    if(query.projectKey()!=null&&!sameProject(actual!=null?actual:(history?domain.getById(Long.parseLong(expected.listingRef().sourceId())):null),query.projectKey())){
                        // 已知属于其他项目或项目证据缺失时，不以旧的可见/过时状态回传历史详情。
                        items.add(new ListingSnapshotBatchReadItem(expected.listingRef(),ListingSourceStatus.NOT_ACCESSIBLE,null));continue;
                    }
                    if(!eligible(actual,principal,company,criteria)){
                        // 回看只校验已有历史源的当前查看权，不能让下架事实重新进入当前候选。
                        if(history&&historyVisible(expected,actual,principal,company))
                            items.add(new ListingSnapshotBatchReadItem(expected.listingRef(),ListingSourceStatus.STALE,null));
                        else items.add(new ListingSnapshotBatchReadItem(expected.listingRef(),ListingSourceStatus.NOT_ACCESSIBLE,null));
                        continue;
                    }
                    var snapshot=snapshot(actual);
                    if(!expected.listingRef().equals(snapshot.listingRef()))throw unavailable();
                    if(!expected.revision().equals(snapshot.revision())||!expected.contentHash().equals(snapshot.contentHash())){
                        items.add(new ListingSnapshotBatchReadItem(expected.listingRef(),ListingSourceStatus.STALE,null));continue;
                    }
                    items.add(new ListingSnapshotBatchReadItem(snapshot.listingRef(),ListingSourceStatus.CURRENT,snapshot));
                }
            }else{
                // 用原精确区码/元挂牌价 SQL 筛选和现有有界游标，不假设一页就是完整结果。
                var page=domain.searchProspectListings(new ListingBuyerSearchQuery(query.districtCode(),null,null,null,null,
                        null,new BigDecimal(query.budgetUpperYuan()),query.cursor(),ListingBuyerMatchRead.MAX_PAGE));
                if(page==null||page.rows()==null||page.rows().size()>ListingBuyerMatchRead.MAX_PAGE)throw unavailable();
                Set<Long> seen=new HashSet<>();
                for(var row:page.rows()){
                    if(row==null||row.getId()==null||row.getId()<=0||!seen.add(row.getId()))throw unavailable();
                    if(!eligible(row,principal,company,criteria)||!sameProject(row,query.projectKey()))continue;
                    var snapshot=snapshot(row);
                    items.add(new ListingSnapshotBatchReadItem(snapshot.listingRef(),ListingSourceStatus.CURRENT,snapshot));
                }
                next=page.nextCursor();
            }
            var current=scope.get();
            if(!principal.userId().equals(current.userId())||principal.permissionRevision()!=current.permissionRevision()
                    ||principal.credentialEpoch()!=current.credentialEpoch())throw new RagException(RagErrorCode.FORBIDDEN);
            return new ListingBuyerMatchRead.Reply(requestId,items,next);
        }catch(RagException rejected){throw rejected;}
        catch(RuntimeException failure){throw unavailable();}
    }
    private boolean historyVisible(ListingBuyerMatchRead.Expected expected,ListingEntity prospect,AuthRagPrincipal principal,long company){
        if(prospect!=null)return ListingRagIdentity.canRead(principal,prospect)&&sameCompany(prospect,company);
        var row=domain.getById(Long.parseLong(expected.listingRef().sourceId()));
        if(row==null||!Integer.valueOf(0).equals(row.getDeleted())||!sameCompany(row,company))return false;
        if(management==null)throw unavailable();
        // 复用现有管理详情范围判定，不读取证件或扩大非在售范围。
        try{management.requireManagedListingRead(row.getId());return true;}
        catch(com.bkanent.common.authz.AuthzException denied){
            if(denied.code()==com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED)return false;
            throw denied;
        }
    }
    /** 正式房源的结构化物理地址是楼盘归属真源，存量无证据的房源不能猜入项目。 */
    private static boolean sameProject(ListingEntity row,String key){
        if(key==null)return true;
        var evidence=com.bkanent.listing.model.ListingPhysicalAddress.project(row);
        return evidence!=null&&key.equals(evidence.projectKey());
    }
    private boolean eligible(ListingEntity row,AuthRagPrincipal principal,long company,com.fasterxml.jackson.databind.JsonNode criteria){
        if(row==null||!ListingRagIdentity.canRead(principal,row))return false;
        if(!sameCompany(row,company))return false;
        // 原真实挂牌元值优先、存量明确旧万元按既有 Listing 转换，不从文字/价格分数猜。
        return MatchingHardCriteria.accepts(criteria,row.getDistrictCode(),ListingConverter.askingPriceYuan(row),
                MatchingHardCriteria.parseLayout(row.getLayout()));
    }
    private boolean sameCompany(ListingEntity row,long company){
        var origins=jdbc.query("""
                SELECT company_id FROM listing_registration_store_origin WHERE listing_id=?
                UNION SELECT company_id FROM listing_registration_day_store_origin WHERE listing_id=?
                """,(rs,n)->rs.getObject(1,Long.class),row.getId(),row.getId());
        Set<Long> checked=new HashSet<>(origins);
        if(row.getSellerFirstCompany()!=null)checked.add(row.getSellerFirstCompany());
        // 旧资料没有可信公司事实/相互冲突时不猜；既有公开买方入口行为不变。
        return checked.size()==1&&checked.contains(company);
    }
    private ListingSourceSnapshot snapshot(ListingEntity row){
        if(row.getVersion()==null||row.getVersion()<0)throw unavailable();
        var ref=new ListingRef("legacy-local",Long.toString(row.getId()));
        Map<String,String> attrs=new HashMap<>();
        put(attrs,"districtCode",row.getDistrictCode());put(attrs,"address",row.getAddress());put(attrs,"layout",row.getLayout());
        attrs.put("status",row.getStatus());
        if(!attrs.containsKey("districtCode"))throw unavailable();
        BigDecimal price=ListingConverter.askingPriceYuan(row);
        var facts=new ListingSnapshotFacts(row.getTitle(),ListingSnapshotFactory.decimal(row.getArea()),
                new ListingMoney(ListingSnapshotFactory.decimal(price),"CNY",ListingMoney.Unit.YUAN),attrs,List.of());
        return ListingSnapshotFactory.create(ref,"listing-v"+row.getVersion(),Instant.now(),
                ListingDataMode.UNKNOWN,properties.getDatasetId(),facts);
    }
    private static void put(Map<String,String> attrs,String key,String value){if(value!=null&&!value.isBlank())attrs.put(key,value.strip());}
    private static RagException unavailable(){return new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);}
}
