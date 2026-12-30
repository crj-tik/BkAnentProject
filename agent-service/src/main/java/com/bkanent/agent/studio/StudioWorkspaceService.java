package com.bkanent.agent.studio;

import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.model.distributed.SupervisorWorkflowView;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.service.SupervisorAsyncWorkflowService;
import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import com.bkanent.common.agent.SkillSelection;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
public class StudioWorkspaceService {
    private final StudioRepository repository;
    private final StudioJson json;
    private final SupervisorAsyncWorkflowService workflows;
    private final SupervisorWorkflowQueryService queries;
    private final OrchestrationStore orchestration;
    private final StudioListingReader listings;
    private RunAdmission runAdmission;
    private StudioCustomerDemandClosureService demandClosures;
    @org.springframework.beans.factory.annotation.Autowired
    void bindDemandClosures(StudioCustomerDemandClosureService service){this.demandClosures=service;}
    public StudioWorkspaceService(StudioRepository repository, StudioJson json, SupervisorAsyncWorkflowService workflows,
                                  SupervisorWorkflowQueryService queries, OrchestrationStore orchestration, StudioListingReader listings) {
        this.repository = repository; this.json = json; this.workflows = workflows; this.queries = queries; this.orchestration = orchestration; this.listings = listings;
    }


    @org.springframework.beans.factory.annotation.Autowired
    void setRunAdmission(com.bkanent.agent.orchestration.SupervisorToolLoopRunner runner,
                         com.bkanent.agent.service.SupervisorSessionOwnershipService ownership,
                         com.bkanent.agent.service.SupervisorGovernanceService governance,
                         com.bkanent.agent.authorization.AgentExecutionBindingCoordinator authorization) {
        this.runAdmission = new RunAdmission(runner, ownership, governance, authorization);
    }

    private record RunAdmission(com.bkanent.agent.orchestration.SupervisorToolLoopRunner runner,
                                com.bkanent.agent.service.SupervisorSessionOwnershipService ownership,
                                com.bkanent.agent.service.SupervisorGovernanceService governance,
                                com.bkanent.agent.authorization.AgentExecutionBindingCoordinator authorization) {
        SupervisorTaskRequest bind(SupervisorTaskRequest request) {
            SupervisorTaskRequest governed = governance.applyGrayContext(request);
            // 与既有异步 Supervisor 入口相同：先确认本人和原会话，再限流并签发确切执行。
            runner.assertRequestIdentity(governed);
            ownership.claim(governed.sessionId(), governed.userId());
            governance.assertRateLimit("supervisor.workflows.async", governed);
            authorization.bind(governed);
            return governed;
        }
    }

    public Map<String, Object> create(String owner, Map<String, Object> body) {
        String requestId = json.required(body.get("requestId"), "请求编号", 128);
        String goal = json.required(body.get("goal"), "工作目标", 8000);
        String title = body.get("title") instanceof String s && !s.isBlank() ? s.trim() : goal;
        title = title.substring(0, Math.min(100, title.length()));
        Map<String, Object> context = json.context(body.get("context"));
        String hash = json.hash(body); String finalTitle = title;
        try {
            return repository.transaction(() -> {
                var existing = repository.queryForList("SELECT work_id,creation_hash FROM studio_work WHERE owner_id=? AND creation_request_id=?", owner, requestId);
                if (!existing.isEmpty()) {
                    if (!hash.equals(existing.get(0).get("creation_hash"))) throw StudioException.conflict("COMMAND_CONFLICT", "同一请求编号不能用于不同工作内容");
                    return basic(repository.work(owner, json.text(existing.get(0).get("work_id")), false));
                }
                String id = json.id(); long now = System.currentTimeMillis();
                repository.update("INSERT INTO studio_work(work_id,owner_id,session_id,creation_request_id,creation_hash,title,goal,context_json,ui_json,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                        id, owner, json.id(), requestId, hash, finalTitle, goal, json.write(context), "{\"pinnedViews\":[]}", now, now);
                return basic(repository.work(owner, id, false));
            });
        } catch (DuplicateKeyException ex) {
            var existing = repository.queryForList("SELECT work_id,creation_hash FROM studio_work WHERE owner_id=? AND creation_request_id=?", owner, requestId);
            if (existing.isEmpty() || !hash.equals(existing.get(0).get("creation_hash"))) throw StudioException.conflict("COMMAND_CONFLICT", "请求内容冲突");
            return basic(repository.work(owner, json.text(existing.get(0).get("work_id")), false));
        }
    }

    public Map<String, Object> recent(String owner, String keyword, String cursor, int requestedLimit) {
        int limit = Math.max(1, Math.min(100, requestedLimit));
        List<Object> params = new ArrayList<>(); params.add(owner);
        StringBuilder sql = new StringBuilder("SELECT * FROM studio_work WHERE owner_id=?");
        if (keyword != null && !keyword.isBlank()) {
            if (keyword.length() > 200) throw StudioException.invalid("搜索内容过长");
            String escaped = keyword.replace("=", "==").replace("%", "=%").replace("_", "=_");
            sql.append(" AND (title LIKE ? ESCAPE '=' OR goal LIKE ? ESCAPE '=')"); params.add("%" + escaped + "%"); params.add("%" + escaped + "%");
        }
        if (cursor != null && !cursor.isBlank()) {
            try {
                if (cursor.length() > 256) throw new IllegalArgumentException();
                String[] pair = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split(":", 2);
                long time = Long.parseLong(pair[0]); if (pair.length != 2 || pair[1].length() > 64) throw new IllegalArgumentException();
                sql.append(" AND (updated_at_ms<? OR (updated_at_ms=? AND work_id<?))"); params.add(time); params.add(time); params.add(pair[1]);
            } catch (Exception ex) { throw StudioException.invalid("分页游标无效，请重新读取工作列表"); }
        }
        sql.append(" ORDER BY updated_at_ms DESC,work_id DESC LIMIT ").append(limit + 1);
        var rows = repository.queryForList(sql.toString(), params.toArray());
        boolean more = rows.size() > limit; if (more) rows = rows.subList(0, limit);
        List<Map<String, Object>> items = rows.stream().map(this::summary).toList();
        String next = null;
        if (more && !rows.isEmpty()) { var last = rows.get(rows.size() - 1); next = Base64.getUrlEncoder().withoutPadding().encodeToString((last.get("updated_at_ms") + ":" + last.get("work_id")).getBytes(StandardCharsets.UTF_8)); }
        return json.page(items, next);
    }

    public Map<String, Object> snapshot(String owner, String id) {
        var row = repository.work(owner, id, false);
        String sessionId = json.text(row.get("session_id"));
        // Watermark is read BEFORE state. Replayed overlap is intentional; no newer fact is skipped.
        var events = repository.queryForList("SELECT id,event_id FROM agent_event_audit WHERE session_id=? ORDER BY id DESC LIMIT 1", sessionId);
        Map<String, Object> watermark = new LinkedHashMap<>(); watermark.put("sessionId", sessionId); watermark.put("sequence", events.isEmpty() ? 0L : events.get(0).get("id")); watermark.put("eventId", events.isEmpty() ? null : events.get(0).get("event_id"));
        Map<String, Object> result = basic(row); result.put("eventWatermark", watermark);
        if (json.objects(json.read(json.text(row.get("context_json"))).get("refs")).stream().anyMatch(ref -> "listing".equals(ref.get("type"))))
            result.put("allowedActions", List.of(Map.of("actionId", "load-context-listings", "kind", "LOAD_CONTEXT_LISTINGS", "label", "展开所选房源", "availability", "AVAILABLE")));
        var runs = repository.queryForList("SELECT * FROM studio_run WHERE work_id=? AND owner_id=? ORDER BY created_at_ms DESC,request_id DESC LIMIT 1", id, owner);
        if (!runs.isEmpty()) {
            var current = runView(owner, row, runs.get(0)); result.put("activeRun", current);
            Optional<SupervisorWorkflowView> state = queries.findWorkflow(json.text(runs.get(0).get("run_id")), owner);
            state.ifPresent(view -> {
                result.put("pendingInput", view.orchestration().get("pendingInput"));
                result.put("pendingDecisions", view.pendingApproval() == null ? List.of() : List.of(view.pendingApproval()));
                // 动态授权诊断仅显示于当前运行，不冒充模型正文，也不覆盖已有助手历史。
                if (!view.orchestration().containsKey("authorizationStop") && view.finalAnswer() != null && !view.finalAnswer().isBlank()) {
                    String requestId = json.text(runs.get(0).get("request_id"));
                    var existing = repository.queryForList("SELECT message_id FROM studio_message WHERE work_id=? AND request_id=? AND role='assistant'", id, requestId);
                    if (existing.isEmpty()) {
                        try { repository.update("INSERT INTO studio_message(message_id,work_id,request_id,task_id,role,content,created_at_ms) VALUES (?,?,?,?,?,?,?)", json.id(), id, requestId, view.taskId(), "assistant", publicText(view.finalAnswer()), System.currentTimeMillis()); }
                        catch (DuplicateKeyException ignored) { /* A concurrent snapshot recorded the same visible reply. */ }
                    } else repository.update("UPDATE studio_message SET content=? WHERE work_id=? AND request_id=? AND role='assistant'", publicText(view.finalAnswer()), id, requestId);
                }
            });
        }
        return result;
    }

    public Map<String, Object> context(String owner, String id, Map<String, Object> body) {
        return repository.transaction(() -> {
            var row = repository.work(owner, id, true);
            String requestId = json.required(body.get("requestId"), "请求编号", 128); String hash = json.hash(body);
            Map<String, Object> previous = receipt(owner, id, requestId, hash);
            if (previous != null) return basic(repository.work(owner, id, false));
            if(demandClosures!=null)demandClosures.requireNoPending(owner,id);
            long expected = json.number(body.get("expectedContextRevision"));
            if (expected != json.number(row.get("context_revision"))) throw StudioException.conflict("CONTEXT_CONFLICT", "条件已有新版本，请重新核对后保存");
            var changes = json.object(body.get("changes"));
            // V3 项目锚不可经旧整档编辑移除；原项目按实际选中关系重新发起时使用独立 Work。
            if(!changes.isEmpty())StudioProjectDemandBoundary.requireNoDowngrade(json,row);
            Map<String, Object> merged = json.read(json.text(row.get("context_json"))); merged.putAll(changes);
            Map<String, Object> next = json.context(merged);
            long now = System.currentTimeMillis();
            repository.update("UPDATE studio_work SET context_json=?,context_revision=context_revision+1,revision=revision+1,updated_at_ms=? WHERE work_id=? AND owner_id=? AND context_revision=?", json.write(next), now, id, owner, expected);
            var result = basic(repository.work(owner, id, false));
            recordReceipt(owner, id, requestId, hash, "CONTEXT", "COMPLETED", Map.of("contextRevision", expected + 1));
            return result;
        });
    }

    public Map<String, Object> ui(String owner, String id, Map<String, Object> body) {
        return repository.transaction(() -> {
            var row = repository.work(owner, id, true);
            String requestId = json.required(body.get("requestId"), "请求编号", 128); String hash = json.hash(body);
            var previous = receipt(owner, id, requestId, hash); if (previous != null) return uiView(row);
            long expected = json.number(body.get("expectedUiRevision"));
            if (expected != json.number(row.get("ui_revision"))) throw StudioException.conflict("UI_CONFLICT", "浏览偏好已有新版本，请重新打开后保存");
            Map<String, Object> ui = json.read(json.text(row.get("ui_json")));
            if (body.containsKey("activeSeriesId")) {
                String series = json.required(body.get("activeSeriesId"), "成果编号", 64);
                Integer count = repository.queryForObject("SELECT COUNT(*) FROM studio_artifact_series WHERE series_id=? AND work_id=? AND owner_id=?", Integer.class, series, id, owner);
                if (count == null || count != 1) throw StudioException.missing(); ui.put("activeSeriesId", series);
            }
            if (body.containsKey("pinnedViews")) {
                if (!(body.get("pinnedViews") instanceof List<?> values) || values.size() > 20 || values.stream().anyMatch(value -> !(value instanceof String s) || s.length() > 80)) throw StudioException.invalid("固定视图格式无效");
                ui.put("pinnedViews", values);
            }
            repository.update("UPDATE studio_work SET ui_json=?,ui_revision=ui_revision+1 WHERE work_id=? AND owner_id=? AND ui_revision=?", json.write(ui), id, owner, expected);
            var result = uiView(repository.work(owner, id, false)); recordReceipt(owner, id, requestId, hash, "UI_STATE", "COMPLETED", result); return result;
        });
    }

    private com.bkanent.agent.orchestration.CustomerMatchWaitStore matchWait;
    @org.springframework.beans.factory.annotation.Autowired
    public void bindMatchWait(com.bkanent.agent.orchestration.CustomerMatchWaitStore wait){this.matchWait=wait;}

    private com.bkanent.agent.orchestration.CustomerMatchRevisionInputStore matchRevisions;
    @org.springframework.beans.factory.annotation.Autowired
    public void bindMatchRevisions(com.bkanent.agent.orchestration.CustomerMatchRevisionInputStore value){this.matchRevisions=value;}

    public Map<String, Object> submit(String owner, String id, Map<String, Object> body) {
        return submitInternal(owner,id,body,false);
    }
    // 仅会话入口已判定的新工作可启动原 Memory 事项目标；手工或旧入口不能提交此控制位。
    Map<String,Object> submitConversation(String owner,String id,Map<String,Object> body,boolean firstGoal){
        return submitInternal(owner,id,body,firstGoal);
    }
    private Map<String,Object> submitInternal(String owner,String id,Map<String,Object> body,boolean firstGoal){
        return repository.transaction(() -> {
            var work = repository.work(owner, id, true);
            String requestId = json.required(body.get("requestId"), "请求编号", 128); String hash = json.hash(body);
            var existing = receipt(owner, id, requestId, hash); if (existing != null) return json.object(existing.get("run"));
            if(demandClosures!=null)demandClosures.requireNoPending(owner,id);
            if (json.number(body.get("expectedContextRevision")) != json.number(work.get("context_revision"))) throw StudioException.conflict("CONTEXT_CONFLICT", "工作条件已变化，请核对后重新执行");
            String message = json.required(body.get("message"), "工作要求", 12000);
            String mode = json.required(body.get("mode"), "执行方式", 16);
            if (body.containsKey("action") && !"NEW".equals(mode))
                throw StudioException.invalid("仅新执行可明确选择匹配动作");
            if(body.containsKey("matchingAnswers")&&!"CONTINUE".equals(mode))
                throw StudioException.invalid("匹配补问只能确认原等待执行");
            if(body.containsKey("matchingRevision")&&(!"NEW".equals(mode)||!"customer.listings.match".equals(body.get("action"))))
                throw StudioException.invalid("匹配下一轮只能在原已完成工作明确发起");
            if(body.containsKey("matchingProject")&&(!"NEW".equals(mode)||!"customer.listings.match".equals(body.get("action"))
                    ||java.util.List.of("matchingHistory","matchingRevision","matchingAnswers","matchingRebase","matchingReopen").stream().anyMatch(body::containsKey)))
                throw StudioException.invalid("楼盘匹配仅接受本次原工作明确选择的关系和条件");
            if(body.containsKey("matchingHistory")&&(!"NEW".equals(mode)||!"customer.listings.match".equals(body.get("action"))
                    ||body.containsKey("matchingRevision")||body.containsKey("matchingAnswers")||body.containsKey("matchingRebase")||body.containsKey("matchingReopen")))
                throw StudioException.invalid("只能选择一种明确需求来源");
            if((body.containsKey("matchingReopen")||body.containsKey("matchingRebase"))&&(!"NEW".equals(mode)||!"customer.listings.match".equals(body.get("action"))
                    ||body.containsKey("matchingRevision")||body.containsKey("matchingAnswers")
                    ||(body.containsKey("matchingReopen")&&body.containsKey("matchingRebase"))))
                throw StudioException.invalid("仅在本单真实结束后明确开启新一轮需求沟通");
            String continuation = null;
            String revisionPrevious=null;
            Object revisionInput=null;
            boolean reopened=false;
            Map<String, Object> context = new LinkedHashMap<>();
            SkillSelection skill = null; Boolean allowMcp = null;
            long effectiveContextRevision = json.number(work.get("context_revision"));
            if ("CONTINUE".equals(mode)) {
                continuation = json.required(body.get("continueRunId"), "续接执行编号", 128);
                var associations = repository.queryForList("SELECT run_id FROM studio_run WHERE work_id=? AND owner_id=? AND run_id=?", id, owner, continuation);
                if (associations.isEmpty()) throw StudioException.missing();
                var state = queries.findWorkflow(continuation, owner).orElseThrow(StudioException::missing);
                if (!"WAITING_USER_INPUT".equals(state.workflowStatus())) throw StudioException.conflict("CONTINUATION_STATE_INVALID", "当前执行不在等待补充状态");
                var original = orchestration.originalRequest(continuation);
                boolean matching=com.bkanent.agent.orchestration.CustomerMatchRunProjection.requested(original);
                if(matching){
                    if(matchWait==null||!body.containsKey("matchingAnswers")||!json.objects(body.get("baseArtifactRefs")).isEmpty()
                            ||body.get("skill")!=null)
                        throw StudioException.conflict("MATCHING_CONTINUATION_NOT_READY","请确认原匹配缺少的结构条件");
                    if(!id.equals(original.context().get("workId"))
                            ||!json.text(work.get("session_id")).equals(original.sessionId())
                            ||json.number(work.get("context_revision"))!=json.number(original.context().get("contextRevision")))
                        throw StudioException.conflict("CONTEXT_CONFLICT","原工作或客户条件已变化");
                    var refs=json.objects(json.read(json.text(work.get("context_json"))).get("refs")).stream()
                            .filter(ref->"customer".equals(ref.get("type"))).toList();
                    if(refs.size()!=1||!json.text(refs.get(0).get("id")).equals(original.context().get("customerId")))
                        throw StudioException.conflict("CONTEXT_CONFLICT","原客户档案关联已变化");
                }else if(body.containsKey("matchingAnswers"))throw StudioException.invalid("当前原工作并非匹配补问");
                context.putAll(original.context()); skill = original.skill(); allowMcp = original.allowMcp();
                effectiveContextRevision = json.number(context.get("contextRevision"));
            } else if ("NEW".equals(mode)) {
                var previous = repository.queryForList("SELECT * FROM studio_run WHERE work_id=? ORDER BY created_at_ms DESC,request_id DESC LIMIT 1", id);
                if (!previous.isEmpty()) {
                    String status = json.text(runView(owner, work, previous.get(0)).get("rawStatus"));
                    if (Set.of("ACCEPTED", "RUNNING", "CANCEL_REQUESTED", "WAITING_USER_APPROVAL", "WAITING_USER_INPUT").contains(status)) throw StudioException.conflict("RUN_ACTIVE", "请先完成当前执行、补充或待决策事项");
                }
                context.put("workContext", json.read(json.text(work.get("context_json")))); context.put("workId", id); context.put("contextRevision", work.get("context_revision"));
                // New Studio tasks use the existing approval gate until per-capability write policies are available.
                context.put("requireApproval", true);
                // 现有 NEW work 显式选择匹配，原 Work 唯一客户来源才可定位；Customer 再核实际买方。
                // 不将通用预算/自由区域冒充已确认条件，也不将动作选择冒充批准。
                if (body.containsKey("action")) {
                    if (!"customer.listings.match".equals(body.get("action")))
                        throw StudioException.invalid("不支持的工作动作");
                    var workContext = json.object(context.get("workContext"));
                    var customerRefs = json.objects(workContext.get("refs")).stream()
                            .filter(ref -> "customer".equals(ref.get("type"))).toList();
                    if (customerRefs.size() != 1)
                        throw StudioException.invalid("请为本次匹配明确选择唯一客户档案");
                    context.put("customerId",json.required(customerRefs.get(0).get("id"),"客户档案编号",19));
                    if(StudioProjectDemandBoundary.marked(json,work)){
                        if(!previous.isEmpty()||!body.containsKey("matchingProject"))
                            StudioProjectDemandBoundary.requireNoDowngrade(json,work);
                        // 仍只允许原首轮完整项目条件；旧引用修订不能绕过项目工作流原约束。
                        StudioProjectDemandBoundary.requireSelection(json,work,json.object(body.get("matchingProject")),json.text(context.get("customerId")));
                    }
                    // 初次匹配以当前明确所选客户、原会话创建真实运行态；续接仍走原未接通门禁。
                    if(body.containsKey("matchingHistory")){
                        if(previous.isEmpty()||matchRevisions==null)throw StudioException.conflict("MATCHING_REVISION_CONFLICT","原历史匹配不可核实");
                        var prior=previous.get(0);revisionPrevious=json.text(prior.get("run_id"));
                        var priorView=runView(owner,work,prior);var input=json.object(body.get("matchingHistory"));
                        if(!"COMPLETED".equals(priorView.get("rawStatus"))||!matchingRevisionAvailable(owner,work,prior)
                                ||!revisionPrevious.equals(input.get("previousRunId"))
                                ||!Set.of("previousRunId","runtimeRef","recordId","currentDemandVersion","criteria","clearFields").containsAll(input.keySet()))
                            throw StudioException.conflict("MATCHING_REVISION_CONFLICT","原历史匹配已变化");
                        String record=json.text(input.get("recordId")),version=json.text(input.get("currentDemandVersion"));
                        if(!record.matches("match-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
                                ||!version.matches("[1-9][0-9]{0,18}")
                                ||!record.equals(json.read(json.write(priorView.get("customerMatch"))).getOrDefault("recordId",record)))throw StudioException.invalid("原业务版本引用无效");
                        var selection=new LinkedHashMap<String,Object>(input);selection.remove("recordId");selection.remove("currentDemandVersion");
                        selection.put("closureRef","history-demand:"+record.substring(6)+":"+version);
                        revisionInput=selection;reopened=true;context.put("customerMatch",Map.of("referenceOnly",true));
                    }else if(body.containsKey("matchingRebase")){
                        if(previous.isEmpty()||matchRevisions==null||demandClosures==null)throw StudioException.conflict("DEMAND_CLOSURE_CONFLICT","原冲突结束不可核实");
                        var prior=previous.get(0);var priorView=runView(owner,work,prior);
                        revisionPrevious=json.text(prior.get("run_id"));
                        if(!Boolean.TRUE.equals(priorView.get("matchingRebaseAvailable")))throw StudioException.conflict("DEMAND_CLOSURE_CONFLICT","原冲突结束已变化");
                        revisionInput=demandClosures.rebaseInput(owner,id,revisionPrevious,json.object(body.get("matchingRebase")));
                        reopened=true;context.put("customerMatch",Map.of("referenceOnly",true));
                    }else if(body.containsKey("matchingReopen")){
                        if(previous.isEmpty()||matchRevisions==null||demandClosures==null)throw StudioException.conflict("DEMAND_CLOSURE_CONFLICT","原已结束工作不可核实");
                        var prior=previous.get(0);var priorView=runView(owner,work,prior);
                        revisionPrevious=json.text(prior.get("run_id"));
                        if(!Boolean.TRUE.equals(priorView.get("matchingReopenAvailable")))throw StudioException.conflict("DEMAND_CLOSURE_CONFLICT","原已结束工作已变化");
                        revisionInput=demandClosures.reopenInput(owner,id,revisionPrevious,json.object(body.get("matchingReopen")));
                        reopened=true;context.put("customerMatch",Map.of("referenceOnly",true));
                    }else if(body.containsKey("matchingRevision")){
                        if(previous.isEmpty()||matchRevisions==null)throw StudioException.conflict("MATCHING_REVISION_CONFLICT","原已完成匹配不可核实");
                        var prior=previous.get(0);var priorView=runView(owner,work,prior);
                        var input=json.object(body.get("matchingRevision"));
                        revisionPrevious=json.text(prior.get("run_id"));
                        if(!Boolean.TRUE.equals(priorView.get("matchingRevisionAvailable"))||!revisionPrevious.equals(input.get("previousRunId")))
                            throw StudioException.conflict("MATCHING_REVISION_CONFLICT","原当前完成匹配已变化，请重新核对");
                        revisionInput=input;
                        context.put("customerMatch",Map.of("referenceOnly",true));
                    }else {
                        if(!previous.isEmpty()&&demandClosures!=null){
                            var closed=demandClosures.safeState(owner,id);
                            if("COMPLETED".equals(closed.get("state"))&&json.text(previous.get(0).get("run_id")).equals(closed.get("sourceRunId")))
                                throw StudioException.conflict("DEMAND_CLOSURE_CONFLICT","该轮已结束，请明确开启新一轮需求沟通");
                        }
                        if(body.containsKey("matchingProject")){
                            var selection=json.object(body.get("matchingProject"));
                            if(!selection.keySet().equals(Set.of("relationId","expectedVersion","bindingRef","criteria")))throw StudioException.invalid("楼盘关系选择不完整");
                            var criteria=json.object(selection.get("criteria"));
                            if(!Set.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea").containsAll(criteria.keySet())
                                    ||!(criteria.get("regionRefs") instanceof List<?> codes)||codes.isEmpty()||codes.size()>20
                                    ||codes.stream().anyMatch(v->!(v instanceof String code)||!code.matches("[0-9]{6}"))
                                    ||Set.copyOf(codes).size()!=codes.size()
                                    ||!(criteria.get("budgetUpperYuan") instanceof String price)||!price.matches("(?:[1-9][0-9]{0,13}(?:[.][0-9]{1,2})?|0[.](?:0[1-9]|[1-9][0-9]?))"))
                                throw StudioException.invalid("请提供本楼盘明确行政区编码和人民币元预算上限");
                            try{
                                var supplied=new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(criteria);
                                com.bkanent.common.a2a.workflow.MatchingHardCriteria.normalizePartial(new com.fasterxml.jackson.databind.ObjectMapper(),supplied);
                            }catch(RuntimeException invalid){throw StudioException.invalid("当前项目条件格式不正确");}
                            var target=new LinkedHashMap<String,Object>(selection);target.remove("criteria");
                            if(!json.required(target.get("relationId"),"楼盘关系",19).matches("[1-9][0-9]{0,18}")
                                    ||!json.required(target.get("expectedVersion"),"关系版本",19).matches("[1-9][0-9]{0,18}")
                                    ||!json.required(target.get("bindingRef"),"关系凭证",64).matches("[a-f0-9]{64}"))
                                throw StudioException.invalid("楼盘关系或版本格式错误");
                            context.put("customerMatch",Map.of("projectRelation",target,"criteria",criteria,"runtime",Map.of("expectedRevision",0)));
                        }else context.put("customerMatch",Map.of("runtime",Map.of("expectedRevision",0)));
                    }
                }
                List<Map<String, Object>> refs = json.objects(body.get("baseArtifactRefs"));
                if (context.containsKey("customerMatch") && (!refs.isEmpty() || body.get("skill") != null))
                    throw StudioException.invalid("本轮固定匹配不采用旧成果或其他技能");
                if (refs.size() > 20) throw StudioException.invalid("引用成果过多");
                for (var ref : refs) {
                    String series = json.required(ref.get("seriesId"), "成果引用", 64); long version = json.number(ref.get("version"));
                    var found = repository.queryForList("SELECT r.*,s.artifact_type,s.title,s.source_artifact_id FROM studio_artifact_series s JOIN studio_artifact_revision r ON r.series_id=s.series_id WHERE s.series_id=? AND s.work_id=? AND s.owner_id=? AND r.version_no=?", series, id, owner, version);
                    if (found.isEmpty()) throw StudioException.missing(); var saved = found.get(0);
                    // 原V1新运行的基底工件快照同样是真正文读取，新可信纯生成不可经此绕过当前授权。
                    try{queries.marketingGenerationSource(owner,json.text(work.get("session_id")),json.text(saved.get("task_id")),
                            json.text(saved.get("source_artifact_id")),1);}
                    catch(com.bkanent.common.authz.AuthzException denied){throw StudioException.missing();}
                    if (ref.get("revisionId") != null && !ref.get("revisionId").equals(saved.get("revision_id"))) throw StudioException.conflict("VERSION_CONFLICT", "引用成果的版本身份不一致");
                    var sources = json.objects(json.read(json.text(saved.get("sources_json"))).get("refs"));
                    List<Map<String, Object>> listingSources = sources.stream()
                            .filter(source -> "listing".equals(source.get("type"))).toList();
                    if (!listingSources.isEmpty()) {
                        var current = listings.readCurrent(owner, listingSources.stream()
                                .map(StudioListingReader::reference).toList());
                        var byRef = current.stream().collect(java.util.stream.Collectors.toMap(
                                com.bkanent.common.listing.ListingSourceSnapshot::listingRef, value -> value));
                        for (var source : listingSources) {
                            var snapshot = byRef.get(StudioListingReader.reference(source));
                            if (snapshot == null || !snapshot.revision().equals(source.get("sourceRevision"))
                                    || !snapshot.contentHash().equals(source.get("contentHash"))) {
                                throw StudioException.conflict("SOURCE_VERSION_CONFLICT",
                                        "引用房源已有新版本，请刷新成果后重试");
                            }
                        }
                    }
                    @SuppressWarnings("unchecked") List<Map<String, Object>> snapshots = (List<Map<String, Object>>) context.computeIfAbsent("artifactSnapshots", key -> new ArrayList<Map<String, Object>>());
                    snapshots.add(Map.of("seriesId", series, "revisionId", saved.get("revision_id"), "version", version, "type", saved.get("artifact_type"), "content", json.read(json.text(saved.get("content_json"))), "sourceRefs", sources));
                }
                context.put("artifactRefs", refs);
                if (json.write(context).length() > 160000) throw StudioException.invalid("引用成果内容过多，请减少引用后执行");
                if (body.get("skill") instanceof Map<?, ?>) {
                    var selected = json.object(body.get("skill")); skill = new SkillSelection(json.required(selected.get("name"), "技能名称", 200), selected.get("version") instanceof String v ? v : null);
                }
            } else throw StudioException.invalid("不支持的执行方式");
            context.put("userId", owner);
            String executionRequestId = UUID.nameUUIDFromBytes((owner + ":" + id + ":" + requestId).getBytes(StandardCharsets.UTF_8)).toString();
            if(revisionPrevious!=null){
                try{
                    var reference=matchRevisions.reserve(owner,id,json.text(work.get("session_id")),executionRequestId,revisionPrevious,
                            json.text(context.get("customerId")),effectiveContextRevision,revisionInput,reopened);
                    context.put(com.bkanent.agent.orchestration.CustomerMatchRevisionInputStore.INPUT_REF,reference);
                }catch(IllegalArgumentException invalid){throw StudioException.conflict("MATCHING_REVISION_CONFLICT","原匹配引用或本轮明确条件无效，请重新核对");}
            }
            if(continuation!=null&&context.containsKey("customerMatch")){
                try{
                    String input=matchWait.reserve(owner,continuation,json.text(work.get("session_id")),executionRequestId,message,body.get("matchingAnswers"));
                    context.put(com.bkanent.agent.orchestration.CustomerMatchWaitStore.INPUT_REF,input);
                }catch(IllegalArgumentException invalid){throw StudioException.conflict("MATCHING_WAIT_CONFLICT","原匹配等待或结构条件已变化，请重新核对");}
            }
            com.bkanent.common.memory.MemoryMatterIntent matter=null;
            if(firstGoal){
                // 只在新 Work 的第一条 NEW 执行启动；后续事项/偏好使用真实 Memory 因果版本。
                if(!"NEW".equals(mode)||repository.queryForObject("SELECT COUNT(*) FROM studio_run WHERE owner_id=? AND work_id=?",Long.class,owner,id)!=0L)throw StudioException.conflict("CONTEXT_CONFLICT","不是该工作首次执行");
                var full=json.text(work.get("goal"));matter=new com.bkanent.common.memory.MemoryMatterIntent(com.bkanent.common.memory.MemoryMatterIntent.Action.START,null,0,full.substring(0,Math.min(2000,full.length())));
            }
            var request = new SupervisorTaskRequest(json.text(work.get("session_id")), owner, executionRequestId, executionRequestId, message, context, "studio", true, skill, continuation, allowMcp,matter);
            // MyBatis and JdbcTemplate share this transaction: dispatch cannot observe a half-linked submission.
            if (runAdmission != null) request = runAdmission.bind(request);
            else if (com.bkanent.agent.authorization.AgentAuthorizationScope.current() != null)
                throw StudioException.unavailable("工作执行授权暂不可用");
            var accepted = workflows.submitWorkflow(request);
            long now = System.currentTimeMillis();
            var frozenInput = new LinkedHashMap<String, Object>(body);
            if(continuation!=null&&context.containsKey("customerMatch")){
                // 真实结构确认保存在原WAIT受限账，通用工作历史仅保留其引用和原用户消息。
                frozenInput.remove("matchingAnswers");frozenInput.put("action","customer.listings.match");
            }
            if(revisionPrevious!=null){frozenInput.remove("matchingRevision");frozenInput.remove("matchingReopen");frozenInput.remove("matchingRebase");frozenInput.remove("matchingHistory");} // 明确变化只存私有原运行输入账。
            frozenInput.put("contextSnapshot", request.context()); frozenInput.put("effectiveContextRevision", effectiveContextRevision); frozenInput.put("baseArtifactRefs", context.getOrDefault("artifactRefs", List.of()));
            repository.update("INSERT INTO studio_run(work_id,request_id,owner_id,run_id,async_workflow_id,context_revision,input_json,created_at_ms) VALUES (?,?,?,?,?,?,?,?)", id, requestId, owner, accepted.taskId(), accepted.asyncWorkflowId(), effectiveContextRevision, json.write(frozenInput), now);
            repository.update("INSERT INTO studio_message(message_id,work_id,request_id,task_id,role,content,created_at_ms) VALUES (?,?,?,?,?,?,?)", json.id(), id, requestId, accepted.taskId(), "user", publicText(message), now);
            repository.touch(id);
            Map<String, Object> run = new LinkedHashMap<>(); run.put("runId", accepted.taskId()); run.put("taskId", accepted.taskId()); run.put("asyncWorkflowId", accepted.asyncWorkflowId()); run.put("sessionId", accepted.sessionId()); run.put("rawStatus", accepted.status()); run.put("contextRevision", effectiveContextRevision); run.put("createdAt", json.instant(now));
            if (context.containsKey("customerMatch")) run.put("action","customer.listings.match");
            recordReceipt(owner, id, requestId, hash, "RUN", "ACCEPTED", Map.of("run", run)); return run;
        });
    }

    public Map<String, Object> runs(String owner, String id, String cursor, int limit) {
        var work = repository.work(owner, id, false);
        return pageRows(id, "studio_run", "request_id", cursor, limit, row -> runView(owner, work, row));
    }
    public Map<String, Object> messages(String owner, String id, String cursor, int limit) {
        repository.work(owner, id, false);
        return pageRows(id, "studio_message", "message_id", cursor, limit, row -> {
            Map<String, Object> result = new LinkedHashMap<>(); result.put("messageId", row.get("message_id")); result.put("role", row.get("role")); result.put("content", "assistant".equals(row.get("role"))&&queries.marketingRunHidden(owner,json.text(row.get("task_id")))?StudioMarketingGenerationReadGuard.HIDDEN:row.get("content")); result.put("taskId", row.get("task_id")); result.put("createdAt", json.instant(json.number(row.get("created_at_ms")))); return result;
        });
    }
    private Map<String, Object> pageRows(String id, String table, String key, String cursor, int requestedLimit, java.util.function.Function<Map<String, Object>, Map<String, Object>> map) {
        int limit = Math.max(1, Math.min(100, requestedLimit));
        long after = 0; String afterId = "";
        if (cursor != null && !cursor.isBlank()) {
            try { String[] pair = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split(":", 2); after = Long.parseLong(pair[0]); afterId = pair[1]; if (afterId.length() > 128) throw new IllegalArgumentException(); }
            catch (Exception ex) { throw StudioException.invalid("分页游标无效"); }
        }
        var rows = repository.queryForList("SELECT * FROM " + table + " WHERE work_id=? AND (created_at_ms>? OR (created_at_ms=? AND " + key + ">?)) ORDER BY created_at_ms," + key + " LIMIT " + (limit + 1), id, after, after, afterId);
        boolean more = rows.size() > limit; if (more) rows = rows.subList(0, limit);
        String next = null; if (more && !rows.isEmpty()) { var last = rows.get(rows.size() - 1); next = Base64.getUrlEncoder().withoutPadding().encodeToString((last.get("created_at_ms") + ":" + last.get(key)).getBytes(StandardCharsets.UTF_8)); }
        return json.page(rows.stream().map(map).toList(), next);
    }
    Map<String, Object> runView(String owner, Map<String, Object> work, Map<String, Object> row) {
        String taskId = json.text(row.get("run_id"));
        var state = queries.findWorkflow(taskId, owner);
        Map<String, Object> run = new LinkedHashMap<>(); run.put("runId", taskId); run.put("taskId", taskId); run.put("asyncWorkflowId", row.get("async_workflow_id")); run.put("sessionId", work.get("session_id")); run.put("contextRevision", row.get("context_revision")); run.put("createdAt", json.instant(json.number(row.get("created_at_ms"))));
        // 只有原业务请求中明确选择的动作才有这个标记，不从聊天内容或旧成果猜。
        boolean matching = false;
        try { matching = "customer.listings.match".equals(json.read(json.text(row.get("input_json"))).get("action")); }
        catch (RuntimeException ignored) { /* 旧历史格式未确证动作，不赋标记。 */ }
        if (matching) run.put("action","customer.listings.match");
        if (state.isPresent()) {
            if (matching && state.get().orchestration().containsKey("customerMatch"))
                run.put("customerMatch",state.get().orchestration().get("customerMatch"));
            if (matching) {
                var currentMatch=json.object(state.get().orchestration().get("customerMatchCall"));
                String currentCall=json.text(state.get().orchestration().get("customerMatchCallId"));
                if(currentCall.isBlank())currentCall=json.text(currentMatch.get("callId"));
                // 旧已保存首轮仍可用旧安全摘要；续接仅采用服务端明确当前hop。
                for (var call : json.objects(state.get().orchestration().get("calls"))) {
                    String callId=json.text(call.get("callId"));
                    if ((currentCall.isBlank()?"customer-match-1".equals(callId):currentCall.equals(callId))
                            &&callId.matches("customer-match-(?:1|resume-[a-f0-9]{64})")
                            && "a2a:customer-agent".equals(call.get("capabilityId"))
                            && call.get("status") instanceof String callStatus
                            && Set.of("PENDING","EXECUTING","COMPLETED","REJECTED","OUTCOME_UNKNOWN").contains(callStatus)) {
                        run.put("customerMatchCall",Map.of("callId",callId,"capabilityId","a2a:customer-agent","status",callStatus));
                        break;
                    }
                }
            }
            run.put("rawStatus", state.get().workflowStatus()); run.put("errorCode", state.get().orchestration().get("errorCode")); run.put("finalAnswer", publicText(state.get().finalAnswer()));
            if(matching&&"WAITING_USER_INPUT".equals(state.get().workflowStatus()))
                run.put("matchingContinuationAvailable",matchWait!=null
                        &&json.number(work.get("context_revision"))==json.number(row.get("context_revision"))
                        &&matchWait.available(taskId,owner,json.text(work.get("session_id"))));
            if(matching && "COMPLETED".equals(state.get().workflowStatus())){
                boolean project=StudioProjectDemandBoundary.marked(json,work);
                boolean source=matchingSourceAvailable(owner,work,row);
                run.put("matchingRevisionAvailable",source&&!project);
                if(source&&demandClosures!=null){
                    String workId=json.text(work.get("work_id"));
                    var closure=demandClosures.safeState(owner,workId);
                    boolean same=json.text(row.get("run_id")).equals(closure.get("sourceRunId"));
                    boolean available=demandClosures.available(owner,workId,json.text(row.get("run_id")));
                    if(same)run.put("demandClosure",closure);
                    run.put("demandClosureAvailable",available);
                    if(same&&Set.of("PENDING","COMPLETED").contains(closure.get("state")))run.put("matchingRevisionAvailable",false);
                    run.put("matchingReopenAvailable",!project&&same&&"COMPLETED".equals(closure.get("state")));
                    run.put("matchingRebaseAvailable",!project&&same&&demandClosures.rebaseAvailable(owner,workId,json.text(row.get("run_id"))));
                }
            }
            if (state.get().orchestration().containsKey("authorizationStop"))
                run.put("authorizationStop", state.get().orchestration().get("authorizationStop"));
        }
        else { var status = workflows.queryStatus(json.text(row.get("async_workflow_id")), owner); run.put("rawStatus", status == null ? "UNKNOWN" : status.status()); }
        return run;
    }
    private boolean matchingRevisionAvailable(String owner,Map<String,Object> work,Map<String,Object> row){
        return !StudioProjectDemandBoundary.marked(json,work)&&matchingSourceAvailable(owner,work,row);
    }
    private boolean matchingSourceAvailable(String owner,Map<String,Object> work,Map<String,Object> row){
        if(matchRevisions==null||json.number(work.get("context_revision"))!=json.number(row.get("context_revision")))return false;
        String run=json.text(row.get("run_id")),id=json.text(work.get("work_id"));
        try{
            var latest=repository.queryForList("SELECT run_id FROM studio_run WHERE work_id=? AND owner_id=? ORDER BY created_at_ms DESC,request_id DESC LIMIT 1",id,owner);
            if(latest.size()!=1||!run.equals(json.text(latest.get(0).get("run_id"))))return false;
            var original=orchestration.originalRequest(run);
            if(!owner.equals(original.userId())||!id.equals(original.context().get("workId"))||!json.text(work.get("session_id")).equals(original.sessionId())
                    ||json.number(original.context().get("contextRevision"))!=json.number(work.get("context_revision")))return false;
            var refs=json.objects(json.read(json.text(work.get("context_json"))).get("refs")).stream().filter(ref->"customer".equals(ref.get("type"))).toList();
            if(refs.size()!=1||!json.text(refs.get(0).get("id")).equals(original.context().get("customerId")))return false;
            StudioProjectDemandBoundary.requireOriginal(json,work,run,original);
            // 这里只表示原工作当前完成且关联运行态；Customer 当前 GET 与本轮真实执行仍单独核权限和真源。
            return original.context().containsKey(com.bkanent.agent.orchestration.CustomerMatchRevisionInputStore.INPUT_REF)
                    ||json.object(original.context().get("customerMatch")).containsKey("runtime");
        }catch(RuntimeException unavailable){return false;}
    }

    Map<String, Object> receipt(String owner, String id, String requestId, String expectedHash) {
        if(requestId.startsWith("v3.internal."))throw StudioException.missing();
        var command = repository.command(owner, id, requestId); if (command == null) return null;
        if (expectedHash != null && !expectedHash.equals(command.get("request_hash"))) throw StudioException.conflict("COMMAND_CONFLICT", "同一请求编号不能用于不同操作内容");
        return json.read(json.text(command.get("receipt_json")));
    }
    void recordReceipt(String owner, String id, String requestId, String hash, String kind, String status, Map<String, Object> result) {
        if(requestId.startsWith("v3.internal."))throw StudioException.invalid("不能使用内部指令编号");
        Map<String, Object> receipt = new LinkedHashMap<>(result); receipt.put("requestId", requestId); receipt.put("workId", id); receipt.put("status", status);
        long now = System.currentTimeMillis();
        repository.update("INSERT INTO studio_command(work_id,owner_id,request_id,request_hash,kind,status,receipt_json,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?)", id, owner, requestId, hash, kind, status, json.write(receipt), now, now);
    }
    Map<String, Object> basic(Map<String, Object> row) {
        Map<String, Object> result = summary(row); result.put("sessionId", row.get("session_id")); result.put("revision", row.get("revision")); result.put("contextRevision", row.get("context_revision")); result.put("context", json.read(json.text(row.get("context_json")))); result.put("activeRun", null); result.put("pendingInput", null); result.put("pendingDecisions", List.of()); result.put("artifactSummaries", List.of()); result.put("allowedActions", List.of()); result.put("uiState", uiView(row)); return result;
    }
    private Map<String, Object> summary(Map<String, Object> row) {
        Map<String, Object> result = new LinkedHashMap<>(); result.put("workId", row.get("work_id")); result.put("title", row.get("title")); result.put("goal", row.get("goal")); result.put("updatedAt", json.instant(json.number(row.get("updated_at_ms")))); return result;
    }
    private Map<String, Object> uiView(Map<String, Object> row) { var ui = json.read(json.text(row.get("ui_json"))); ui.put("uiRevision", row.get("ui_revision")); return ui; }
    private String publicText(String value) {
        if (value == null) return "";
        return value.replaceAll("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]+", "$1[已隐藏]")
                .replaceAll("(?i)((?:ticket|accessToken|refreshToken)[\\\"']?\\s*[:=]\\s*[\\\"']?)[^\\s\\\"'&,}]+", "$1[已隐藏]");
    }
}
