package com.bkanent.agent.studio;

import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
public class StudioArtifactsService {
    private static final String MEDIA_HISTORY_TYPE = "media.task";
    private static final String MEDIA_HISTORY_TITLE = "媒体任务历史";
    private static final Set<String> MEDIA_HISTORY_STATUSES = Set.of(
            "QUEUED", "RUNNING", "PROCESSING", "SUCCESS", "COMPLETED", "PARTIAL_SUCCESS", "FAILED");
    private static final Set<String> LEGACY_MEDIA_DETAIL_KEYS = Set.of(
            "mediaTaskId", "prompt", "status", "publishReady", "coverImageUrl", "videoUrl", "generatedAt");
    private final StudioRepository repository;
    private final StudioJson json;
    private final SupervisorWorkflowQueryService queries;
    private final StudioWorkspaceService workspaces;
    private final StudioListingReader listings;
    public StudioArtifactsService(StudioRepository repository, StudioJson json, SupervisorWorkflowQueryService queries,
                                  StudioWorkspaceService workspaces, StudioListingReader listings) {
        this.repository = repository; this.json = json; this.queries = queries; this.workspaces = workspaces; this.listings = listings;
    }
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private StudioRecommendationSourceReader pairSourceReader;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private StudioMarketingGenerationReadGuard marketingGenerationGuard;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.agent.client.SupervisedWorkflowTransport pairTransport;
    public void syncLatest(String owner, String workId) {
        var work = repository.work(owner, workId, false);
        var runs = repository.queryForList("SELECT * FROM studio_run WHERE work_id=? AND owner_id=? ORDER BY created_at_ms DESC,request_id DESC LIMIT 1", workId, owner);
        if (runs.isEmpty()) return;
        syncRun(owner,workId,work,runs.get(0),false);
    }

    // V3 按原 Run 同步推荐，即使其他独立运行之后启动也不读取其成果。
    void syncRecommendationRun(String owner,String workId,String runId) {
        var work=repository.work(owner,workId,false);
        var runs=repository.queryForList("SELECT * FROM studio_run WHERE work_id=? AND owner_id=? AND run_id=?",workId,owner,runId);
        if(runs.size()!=1)throw StudioException.missing();
        syncRun(owner,workId,work,runs.get(0),true);
    }
    /** V3 的纯生成工件只同步指定原 Run；旧工作随后运行也不把最新营销正文当成本次。 */
    void syncMarketingGenerationRun(String owner,String workId,String runId) {
        var work=repository.work(owner,workId,false);
        var runs=repository.queryForList("SELECT * FROM studio_run WHERE work_id=? AND owner_id=? AND run_id=?",workId,owner,runId);
        if(runs.size()!=1)throw StudioException.missing();
        syncRun(owner,workId,work,runs.get(0),false,true);
    }
    private void syncRun(String owner,String workId,Map<String,Object> work,Map<String,Object> run,boolean recommendationOnly) {
        syncRun(owner,workId,work,run,recommendationOnly,false);
    }
    private void syncRun(String owner,String workId,Map<String,Object> work,Map<String,Object> run,boolean recommendationOnly,boolean marketingOnly) {
        if (json.number(run.get("artifacts_synced")) == 1) return;
        String taskId = json.text(run.get("run_id")); var state = queries.findWorkflow(taskId, owner); if (state.isEmpty()) return;
        if(!taskId.equals(state.get().taskId())||!json.text(work.get("session_id")).equals(state.get().sessionId())) {
            // V3 精确来源核验；旧工作同步仍保留原接口契约。
            if(recommendationOnly||marketingOnly)throw StudioException.missing();
        }
        for (var artifact : queries.listArtifacts(taskId, owner)) {
            if(recommendationOnly&&!"listing.recommendation".equals(artifact.artifactType()))continue;
            if(marketingOnly&&(!"copy_draft".equals(artifact.artifactType())||!"marketing-agent".equals(artifact.agentId())))continue;
            if((recommendationOnly||marketingOnly)&&!taskId.equals(artifact.taskId()))throw StudioException.missing();
            if (!json.text(work.get("session_id")).equals(artifact.sessionId())) throw StudioException.missing();
            var existing = repository.queryForList("SELECT series_id FROM studio_artifact_series WHERE work_id=? AND source_artifact_id=?", workId, artifact.artifactId());
            if (!existing.isEmpty()) continue;
            if("listing.recommendation".equals(artifact.artifactType())&&(!"listing-agent".equals(artifact.agentId())
                    ||!Boolean.TRUE.equals(json.read(artifact.metadataJson()).get("verifiedRecommendation"))))continue;
            Map<String, Object> raw = json.read(artifact.contentJson());
            var projected = project(artifact.artifactType(), raw);
            String type = json.text(projected.get("type")); Map<String, Object> content = json.object(projected.get("content"));
            List<Map<String, Object>> sources = List.of();
            var input = json.read(json.text(run.get("input_json")));
            var baseRefs = json.objects(input.get("baseArtifactRefs"));
            if (!baseRefs.isEmpty()) {
                content.put("baseArtifactRefs", baseRefs);
                List<Map<String, Object>> inherited = new ArrayList<>();
                for (var base : baseRefs) {
                    var revision = repository.queryForList("SELECT r.sources_json FROM studio_artifact_revision r JOIN studio_artifact_series s ON s.series_id=r.series_id WHERE r.series_id=? AND r.version_no=? AND s.owner_id=? AND s.work_id=?", base.get("seriesId"), base.get("version"), owner, workId);
                    if (revision.isEmpty()) throw StudioException.missing();
                    inherited.addAll(json.objects(json.read(json.text(revision.get(0).get("sources_json"))).get("refs")));
                }
                sources = inherited.stream().distinct().toList();
            }
            if("listing.recommendation".equals(type)){
                requireRecommendationRead(owner,content.containsKey("customerMatchSource"));
                if(!content.containsKey("customerMatchSource")){
                    var candidates=json.objects(content.get("candidates"));
                    sources=candidates.stream().map(item->{
                        Map<String,Object> ref=json.object(item.get("listingRef"));
                        return Map.<String,Object>of("type","recommendation-listing","id",ref.get("sourceId"),
                                "sourceSystem",ref.get("sourceSystem"),"sourceRevision",item.get("listingVersion"));
                    }).toList();
                }
            }
            if ("listing.candidates".equals(type)) {
                List<Map<String, Object>> ids = json.objects(raw.get("listings"));
                if (ids.size() > 20) ids = ids.subList(0, 20);
                var actual = listings.readCurrent(owner, ids.stream().map(StudioListingReader::reference).toList());
                content = Map.of("items", actual.stream().map(listings::publicListing).toList()); sources = actual.stream().map(listings::source).toList();
            }
            Map<String, Object> finalContent = content; List<Map<String, Object>> finalSources = sources;
            repository.transaction(() -> {
                repository.work(owner, workId, true);
                var duplicate = repository.queryForList("SELECT series_id FROM studio_artifact_series WHERE work_id=? AND source_artifact_id=?", workId, artifact.artifactId());
                if (!duplicate.isEmpty()) return null;
                create(owner, workId, taskId, artifact.artifactId(), type, json.text(projected.get("title")), finalContent, finalSources, json.number(run.get("context_revision")), "AGENT"); return null;
            });
        }
        if (!recommendationOnly && !marketingOnly && Set.of("COMPLETED", "FAILED", "CANCELED", "CANCELLED").contains(state.get().workflowStatus()))
            repository.update("UPDATE studio_run SET artifacts_synced=1 WHERE work_id=? AND request_id=?", workId, run.get("request_id"));
    }
    private Map<String, Object> project(String oldType, Map<String, Object> raw) {
        String type = "text.result"; String title = "工作成果"; Map<String, Object> content = new LinkedHashMap<>();
        if (Set.of("copy_draft", "copy_draft_body", "marketing_result", "marketing").contains(oldType) && raw.get("draftText") instanceof String body) {
            type = "marketing.draft"; title = "营销草稿"; content.put("body", body); content.put("platform", json.text(raw.get("platform"))); content.put("headline", raw.get("headline") instanceof String headline ? headline : "内容草稿");
        } else if("listing.recommendation".equals(oldType)){
            type="listing.recommendation";title="房源推荐";
            for(String key:List.of("outcome","recommendationRef","criteriaHash"))if(raw.containsKey(key))content.put(key,raw.get(key));
            if(raw.containsKey("customerMatchSource")){
                content.put("customerMatchSource",raw.get("customerMatchSource"));content.put("candidateCount",raw.get("candidateCount"));
            }else for(String key:List.of("criteria","candidates","notice"))if(raw.containsKey(key))content.put(key,raw.get(key));
        } else if (Set.of("listing_candidates", "listing_result", "listing_search", "listing").contains(oldType) && raw.get("listings") instanceof List<?>) {
            type = "listing.candidates"; title = "候选房源";
        } else if (Set.of("contract_summary", "contract_review_detail").contains(oldType)) {
            type = "contract.status-check"; title = "合同办理检查"; content.put("summary", raw.getOrDefault("summary", "已保留合同相关结果；当前未提供可验证的条款定位。"));
            content.put("checks", List.of(Map.of("title", "办理状态", "status", json.text(raw.get("contractStatus")), "description", "该结果不等于完整条款审查，请核对合同资料。")));
        } else if (knownMediaArtifact(oldType)) {
            type = MEDIA_HISTORY_TYPE; title = MEDIA_HISTORY_TITLE;
            content.putAll(mediaHistory(raw));
        } else {
            Object safe = sanitize(raw);
            content.put("body", raw.get("summary") instanceof String summary ? summary : "已保存一份工作结果，可以展开核对其内容。"); content.put("data", safe);
        }
        return Map.of("type", type, "title", title, "content", content);
    }
    public Map<String, Object> list(String owner, String workId, String cursor, int requestedLimit) {
        repository.work(owner, workId, false); syncLatest(owner, workId);
        int limit = Math.max(1, Math.min(100, requestedLimit)); long after = 0; String afterId = "";
        if (cursor != null && !cursor.isBlank()) {
            try { String[] pair = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split(":", 2); after = Long.parseLong(pair[0]); afterId = pair[1]; if (afterId.length() > 64) throw new IllegalArgumentException(); }
            catch (Exception ex) { throw StudioException.invalid("成果游标无效"); }
        }
        var rows = repository.queryForList("SELECT * FROM studio_artifact_series WHERE work_id=? AND owner_id=? AND (created_at_ms>? OR (created_at_ms=? AND series_id>?)) ORDER BY created_at_ms,series_id LIMIT " + (limit + 1), workId, owner, after, after, afterId);
        boolean more = rows.size() > limit; if (more) rows = rows.subList(0, limit);
        List<Map<String, Object>> items = rows.stream().filter(row->marketingGenerationGuard==null||marketingGenerationGuard.visibleProjection(owner,json.text(row.get("series_id")))).map(row -> get(owner, json.text(row.get("series_id")), null)).toList();
        String next = null; if (more && !rows.isEmpty()) { var last = rows.get(rows.size() - 1); next = Base64.getUrlEncoder().withoutPadding().encodeToString((last.get("created_at_ms") + ":" + last.get("series_id")).getBytes(StandardCharsets.UTF_8)); }
        return json.page(items, next);
    }
    public Map<String, Object> get(String owner, String seriesId, Long requestedVersion) {
        var series = series(owner, seriesId, false); var work = repository.work(owner, json.text(series.get("work_id")), false);
        boolean recommended="listing.recommendation".equals(series.get("artifact_type"));
        if(recommended)requireRecommendationRead(owner,false);
        long version = requestedVersion == null ? json.number(series.get("current_version")) : requestedVersion;
        var revisions = repository.queryForList("SELECT * FROM studio_artifact_revision WHERE series_id=? AND version_no=?", seriesId, version);
        if (revisions.isEmpty()) throw StudioException.missing(); var revision = revisions.get(0);
        if(marketingGenerationGuard!=null)marketingGenerationGuard.requireProjection(owner,json.text(series.get("work_id")),
                json.text(revision.get("task_id")),json.text(work.get("session_id")),json.text(series.get("source_artifact_id")));
        List<Map<String, Object>> sources = json.objects(json.read(json.text(revision.get("sources_json"))).get("refs"));
        boolean staleSource = false;
        boolean comparison="listing.comparison".equals(series.get("artifact_type"));
        boolean historyAuthorized=false,historyUnknown=false,pairFormal=false;
        List<Map<String, Object>> listingSources = sources.stream().filter(source -> "listing".equals(source.get("type"))).toList();
        if (!comparison&&!listingSources.isEmpty()) {
            var current = listings.readCurrent(owner, listingSources.stream().map(StudioListingReader::reference).toList());
            Map<com.bkanent.common.listing.ListingRef, com.bkanent.common.listing.ListingSourceSnapshot> byRef = current.stream()
                    .collect(java.util.stream.Collectors.toMap(com.bkanent.common.listing.ListingSourceSnapshot::listingRef, value -> value));
            for (var source : listingSources) {
                var snapshot = byRef.get(StudioListingReader.reference(source));
                if (snapshot == null || !snapshot.revision().equals(source.get("sourceRevision"))
                        || !snapshot.contentHash().equals(source.get("contentHash"))) staleSource = true;
            }
        }
        var content = json.read(json.text(revision.get("content_json")));
        if(recommended&&content.containsKey("customerMatchSource"))requireRecommendationRead(owner,true);
        if(recommended&&!content.containsKey("customerMatchSource")){
            var refs=sources.stream().filter(ref->"recommendation-listing".equals(ref.get("type"))).toList();
            if(!refs.isEmpty()){
                // 只在原事实仍可核实时交付当前推荐；收敛后续比较资格与历史展示不在本项。
                try{
                    staleSource=!listings.recommendationVersionsCurrent(owner,refs.stream().map(ref->
                        new com.bkanent.common.listing.ListingSourceVersionRef(StudioListingReader.reference(ref),
                            String.valueOf(ref.get("sourceRevision")))).toList());
                }catch(RuntimeException notVisible){staleSource=true;}
                if(staleSource){
                    content=new LinkedHashMap<>(Map.of("outcome","UNVERIFIED","notice","当前推荐来源需重新核实"));
                    sources=List.of();
                }
            }
        }
        boolean pair="listing.comparison".equals(series.get("artifact_type"))&&"PAIR".equals(content.get("comparisonMode"));
        try{
            if(pair){
                StudioRecommendationSourceReader.require(owner,false,false);
                var baseRef=json.object(content.get("baseArtifactRef"));
                var baseSeries=series(owner,json.text(baseRef.get("seriesId")),false);
                if(!series.get("work_id").equals(baseSeries.get("work_id"))||!"listing.recommendation".equals(baseSeries.get("artifact_type")))
                    throw StudioException.missing();
                var baseRows=repository.queryForList("SELECT * FROM studio_artifact_revision WHERE series_id=? AND version_no=?",baseRef.get("seriesId"),baseRef.get("version"));
                if(baseRows.size()!=1||!baseRows.get(0).get("revision_id").equals(baseRef.get("revisionId")))throw StudioException.missing();
                var baseContent=json.read(json.text(baseRows.get(0).get("content_json")));
                if(pairSourceReader==null)throw StudioException.unavailable("历史房源授权暂不可核实");
                boolean formal=baseContent.containsKey("customerMatchSource");pairFormal=formal;
                var original=new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(baseContent);
                String originalRun=json.text(baseRows.get(0).get("task_id")),session=json.text(work.get("session_id"));
                // 正式原账的真实撤权仍拒绝；不再把新建权限当作历史权限。
                if(formal)pairSourceReader.authorizeCustomerHistory(owner,original,originalRun,session);
                // 历史核权绑定真实领域报告和保存的两套卡片摘要，不接受界面自报身份或当前事实替换。
                var refs=sources.stream().filter(ref->"recommendation-listing".equals(ref.get("type"))).toList();
                var storedReport=json.object(content.get("report"));
                var cards=json.objects(storedReport.get("cards"));
                if(refs.size()!=2||cards.size()!=2||!Objects.equals(content.get("reportId"),storedReport.get("reportId")))throw StudioException.missing();
                List<com.bkanent.common.listing.RecommendationSelectionSource.HistorySource> expected=new ArrayList<>();
                for(int index=0;index<refs.size();index++){
                    var ref=refs.get(index);var card=cards.get(index);
                    var source=StudioListingReader.reference(ref);var cardRef=StudioListingReader.reference(json.object(card.get("listingRef")));
                    if(!source.equals(cardRef)||!Objects.equals(ref.get("sourceRevision"),card.get("revision")))throw StudioException.missing();
                    expected.add(new com.bkanent.common.listing.RecommendationSelectionSource.HistorySource(source,json.text(card.get("revision")),json.text(card.get("contentHash"))));
                }
                var observed=pairSourceReader.history(owner,json.text(content.get("reportId")),expected);
                if(formal)pairSourceReader.authorizeCustomerHistory(owner,original,originalRun,session);
                // 只替换返回视图中的生成时观察元数据，保存的原报告事实、原版本和工件 JSON 不变。
                storedReport.put("freshness",observed.wire());
                content.put("report",storedReport);
                historyAuthorized=true;historyUnknown=observed.state()==com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.UNVERIFIED;
                staleSource=observed.state()==com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CHANGED;
            }else if(comparison){
                // 无可信历史引用时，即使是本人旧工件也不能只靠前端隐藏来保护内容。
                if(listingSources.size()<2||listingSources.size()>6||pairSourceReader==null)
                    throw StudioException.unavailable("历史房源授权暂不可核实");
                var expected=listingSources.stream().map(ref->new com.bkanent.common.listing.RecommendationSelectionSource.HistorySource(
                    StudioListingReader.reference(ref),json.text(ref.get("sourceRevision")),json.text(ref.get("contentHash")))).toList();
                // 新通用工件必须核验实际领域报告；只对历史无领域关联的原工件使用原来源核验。
                String reportId=null;
                if("GENERIC_DOMAIN".equals(content.get("comparisonMode"))){
                    reportId=json.text(content.get("reportId"));
                    if(!reportId.matches("[a-f0-9]{32}")||json.text(content.get("rulesVersion")).isBlank()||
                        json.text(content.get("createdAt")).isBlank())throw StudioException.missing();
                }
                var observed=pairSourceReader.history(owner,reportId,expected);
                // 新旧 2–6 工件仍按同一三态合约在原表格视图附加元数据。
                content.put("freshness",observed.wire());
                historyAuthorized=true;historyUnknown=observed.state()==com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.UNVERIFIED;
                staleSource=observed.state()==com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CHANGED;
            }
        }catch(com.bkanent.common.authz.AuthzException denied){
            // 已证实撤权按实际403返回；不能被通用依赖异常处理误报成暂不可用。
            throw StudioRecommendationSourceReader.authorizationFailure(denied);
        }
        List<Map<String, Object>> dependencies = new ArrayList<>(json.objects(content.get("baseArtifactRefs")));
        if (content.get("baseArtifactRef") instanceof Map<?, ?>) dependencies.add(json.object(content.get("baseArtifactRef")));
        boolean staleDependency = false;
        for (var dependency : dependencies) {
            var base = series(owner, json.text(dependency.get("seriesId")), false);
            if (!series.get("work_id").equals(base.get("work_id"))) throw StudioException.missing();
            if (json.number(base.get("current_version")) != json.number(dependency.get("version"))) staleDependency = true;
        }
        boolean stale = staleSource || staleDependency || json.number(revision.get("context_revision")) != json.number(work.get("context_revision"));
        String type = json.text(series.get("artifact_type"));
        var legacyMedia = legacyMediaData(type, revision.get("origin"), content);
        boolean media = MEDIA_HISTORY_TYPE.equals(type) || !legacyMedia.isEmpty();
        Map<String, Object> result = new LinkedHashMap<>(); result.put("seriesId", seriesId); result.put("revisionId", revision.get("revision_id")); result.put("version", version); result.put("sourceArtifactId", series.get("source_artifact_id")); result.put("workId", series.get("work_id")); result.put("taskId", revision.get("task_id")); result.put("type", media ? MEDIA_HISTORY_TYPE : type); result.put("schemaVersion", series.get("schema_version")); result.put("title", media ? MEDIA_HISTORY_TITLE : series.get("title")); result.put("content", media ? mediaHistory(legacyMedia.isEmpty() ? content : legacyMedia) : content); result.put("contextRevision", revision.get("context_revision")); result.put("origin", revision.get("origin")); result.put("sourceRefs", sources); result.put("createdAt", json.instant(json.number(revision.get("created_at_ms"))));
        if(historyAuthorized)result.put("historyReadAuthorized",true);
        result.put("freshness", media ? Map.of("status", "UNKNOWN", "reasons", List.of())
                : Map.of("status", historyUnknown ? "UNKNOWN" : stale ? "STALE" : sources.isEmpty()&&!recommended ? "UNKNOWN" : "CURRENT",
                    // 保留通用工作状态兼容，但对比仅报告视图的一条必要提醒，不重复展示来源文案。
                    "reasons", !comparison&&stale ? List.of(staleSource ? "引用房源已更新" : staleDependency ? "引用成果已有新版本" : "工作条件已有新版本") : List.of()));
        List<Map<String, Object>> actions = new ArrayList<>();
        if ("listing.candidates".equals(series.get("artifact_type"))&&pairSourceReader!=null&&pairSourceReader.available(false)) {
            try{
                StudioRecommendationSourceReader.requireStudioComparison(owner);
                actions.add(Map.of("actionId", "compare:" + seriesId, "kind", "COMPARE_LISTINGS", "label", "比较差异", "availability", "AVAILABLE"));
            }catch(com.bkanent.common.authz.AuthzException denied){/* 未获现行领域创建权限仍可查看原候选。 */}
        }
        if(recommended&&!stale&&pairSourceReader!=null&&pairTransport!=null&&pairTransport.recommendationConfigured()
                &&pairSourceReader.available(content.containsKey("customerMatchSource"))){
            try{
                StudioRecommendationSourceReader.require(owner,content.containsKey("customerMatchSource"),true);
                actions.add(Map.of("actionId",StudioRecommendationPairService.PREFIX+seriesId,"kind","CREATE_COMPARISON_PAIR","label","选择两套房源对比","availability","AVAILABLE"));
            }catch(com.bkanent.common.authz.AuthzException denied){/* 当前权限不足不开放操作。 */}
        }
        if(pair&&historyAuthorized&&pairSourceReader!=null&&pairTransport!=null&&pairTransport.recommendationConfigured()
                &&pairSourceReader.available(pairFormal)){
            try{
                StudioRecommendationSourceReader.require(owner,pairFormal,true);
                // 历史仍获准时才开放明确重新生成；是否符合当前资格在执行时核验，不由来源变化提醒预判。
                actions.add(Map.of("actionId",StudioRecommendationPairService.REGENERATE_PREFIX+seriesId,"kind","REGENERATE_COMPARISON",
                    "label","重新生成","availability","AVAILABLE"));
            }catch(com.bkanent.common.authz.AuthzException denied){/* 无创建权限仍允许历史只读。 */}
        }
        result.put("actions", actions); return result;
    }
    private static void requireRecommendationRead(String owner,boolean formal){
        var entry=com.bkanent.agent.authorization.AgentAuthorizationScope.current();
        if(entry==null)throw StudioException.unavailable("当前推荐权限无法核实");
        entry.requireActor(owner);var context=entry.session().context();
        if(context.companyId()==null||context.businessIdentities().getOrDefault("BROKER",0L)<=0)throw StudioException.missing();
        entry.session().requirePermission(context.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        if(formal){
            entry.session().requirePermission(context.allowedOperations().contains("customer.read.all")?"customer.read.all":"customer.read");
            entry.session().requirePermission(context.allowedOperations().contains("customer.match.all")?"customer.match.all":"customer.match.own");
        }
    }
    public Map<String, Object> save(String owner, String seriesId, Map<String, Object> body) {
        var metadata = series(owner, seriesId, false); String workId = json.text(metadata.get("work_id"));
        if(marketingGenerationGuard!=null&&!marketingGenerationGuard.visibleProjection(owner,seriesId))throw StudioException.missing();
        return repository.transaction(() -> {
            repository.work(owner, workId, true); var series = series(owner, seriesId, true);
            String requestId = json.required(body.get("requestId"), "请求编号", 128); String hash = json.hash(body);
            var duplicate = workspaces.receipt(owner, workId, requestId, hash);
            if (duplicate != null) return get(owner, seriesId, json.number(duplicate.get("version")));
            long expected = json.number(body.get("expectedVersion"));
            if (expected != json.number(series.get("current_version"))) throw StudioException.conflict("VERSION_CONFLICT", "正文已有新版本，你的修改已保留，请对照后合并");
            if (!"marketing.draft".equals(series.get("artifact_type"))) throw StudioException.invalid("该成果暂不支持直接编辑");
            var previous = repository.queryForList("SELECT * FROM studio_artifact_revision WHERE series_id=? AND version_no=?", seriesId, expected).get(0);
            Long derived = body.get("derivedFromVersion") == null ? null : json.number(body.get("derivedFromVersion"));
            Map<String, Object> content = json.read(json.text(previous.get("content_json"))); var provenance = previous;
            if (derived != null) {
                var history = repository.queryForList("SELECT * FROM studio_artifact_revision WHERE series_id=? AND version_no=?", seriesId, derived);
                if (history.isEmpty()) throw StudioException.missing(); provenance = history.get(0); content = json.read(json.text(provenance.get("content_json")));
            } else {
                var supplied = json.object(body.get("content"));
                if (!(supplied.get("body") instanceof String text) || text.length() > 100000) throw StudioException.invalid("正文缺失或过长");
                content.put("body", supplied.get("body"));
                if (supplied.get("headline") instanceof String headline && headline.length() <= 500) content.put("headline", headline);
            }
            long next = expected + 1; long now = System.currentTimeMillis();
            String note = body.get("note") instanceof String text ? text.substring(0, Math.min(500, text.length())) : "手工编辑";
            repository.update("INSERT INTO studio_artifact_revision(revision_id,series_id,version_no,task_id,context_revision,origin,content_json,sources_json,dependencies_json,note,derived_from_version,created_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)", json.id(), seriesId, next, provenance.get("task_id"), provenance.get("context_revision"), "USER_EDIT", json.write(content), provenance.get("sources_json"), provenance.get("dependencies_json"), note, derived, now);
            repository.update("UPDATE studio_artifact_series SET current_version=?,updated_at_ms=? WHERE series_id=? AND current_version=?", next, now, seriesId, expected);
            repository.touch(workId); workspaces.recordReceipt(owner, workId, requestId, hash, "ARTIFACT_REVISION", "COMPLETED", Map.of("seriesId", seriesId, "version", next));
            return get(owner, seriesId, next);
        });
    }
    public Map<String, Object> revisions(String owner, String seriesId, String cursor, int requestedLimit) {
        get(owner, seriesId, null);
        long before = Long.MAX_VALUE;
        if (cursor != null && !cursor.isBlank()) {
            try { before = Long.parseLong(cursor); if (before <= 0) throw new IllegalArgumentException(); }
            catch (Exception exception) { throw StudioException.invalid("版本游标无效"); }
        }
        int limit = Math.max(1, Math.min(100, requestedLimit));
        var rows = repository.queryForList("SELECT revision_id,version_no,origin,note,created_at_ms FROM studio_artifact_revision WHERE series_id=? AND version_no<? ORDER BY version_no DESC LIMIT " + (limit + 1), seriesId, before);
        boolean more = rows.size() > limit; if (more) rows = rows.subList(0, limit);
        String next = more ? json.text(rows.get(rows.size() - 1).get("version_no")) : null;
        return json.page(rows.stream().map(row -> Map.of("revisionId", row.get("revision_id"), "version", row.get("version_no"), "origin", row.get("origin"), "note", row.get("note") == null ? "" : row.get("note"), "createdAt", json.instant(json.number(row.get("created_at_ms"))))).toList(), next);
    }
    Map<String, Object> create(String owner, String workId, String taskId, String sourceId, String type, String title, Map<String, Object> content, List<Map<String, Object>> sources, long contextRevision, String origin) {
        String series = json.id(); String revision = json.id(); long now = System.currentTimeMillis();
        repository.update("INSERT INTO studio_artifact_series(series_id,work_id,owner_id,source_artifact_id,artifact_type,schema_version,title,current_version,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?)", series, workId, owner, sourceId, type, "1.0", title, 1, now, now);
        repository.update("INSERT INTO studio_artifact_revision(revision_id,series_id,version_no,task_id,context_revision,origin,content_json,sources_json,dependencies_json,note,created_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)", revision, series, 1, taskId, contextRevision, origin, json.write(content), json.write(Map.of("refs", sources)), json.write(Map.of("contextRevision", contextRevision)), "初始版本", now);
        repository.touch(workId); return Map.of("seriesId", series, "revisionId", revision, "version", 1);
    }
    Map<String, Object> series(String owner, String id, boolean lock) {
        var rows = repository.queryForList("SELECT * FROM studio_artifact_series WHERE series_id=? AND owner_id=?" + (lock ? " FOR UPDATE" : ""), id, owner);
        if (rows.isEmpty()) throw StudioException.missing(); return rows.get(0);
    }
    private static boolean knownMediaArtifact(Object value) {
        return value instanceof String type
                && ("video_task".equalsIgnoreCase(type) || "media_task_detail".equalsIgnoreCase(type));
    }
    private Map<String, Object> legacyMediaData(String type, Object origin, Map<String, Object> content) {
        if (!"text.result".equals(type) || !"AGENT".equals(origin)) return Map.of();
        var data = json.object(content.get("data"));
        // 旧主成果保留 contentType；旧派生详情没有类型，但只存原制品的固定字段组合。
        boolean exactDetail = LEGACY_MEDIA_DETAIL_KEYS.containsAll(data.keySet())
                && (data.containsKey("mediaTaskId") || data.containsKey("coverImageUrl")
                    || data.containsKey("videoUrl") || data.containsKey("publishReady"));
        return knownMediaArtifact(data.get("contentType")) || exactDetail ? data : Map.of();
    }
    private static Map<String, Object> mediaHistory(Map<String, Object> data) {
        Object status = data.get("status");
        // Studio 原成果仅证明历史状态，不证明当前 Media 权限；不返回域编号、正文或文件地址。
        return Map.of("status", status instanceof String s && MEDIA_HISTORY_STATUSES.contains(s) ? s : "UNKNOWN");
    }
    private Object sanitize(Object value) {
        if (value instanceof Map<?, ?> map) { Map<String, Object> safe = new LinkedHashMap<>(); map.forEach((key, item) -> { String name = String.valueOf(key); if (!name.toLowerCase(Locale.ROOT).matches(".*(ticket|token|secret|credential|password|authorization|endpoint|baseurl).*$")) safe.put(name, sanitize(item)); }); return safe; }
        if (value instanceof List<?> list) return list.stream().map(this::sanitize).toList();
        return value;
    }
}
