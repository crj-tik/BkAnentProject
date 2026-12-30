package com.bkanent.agent.studio;

import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public class StudioConversationIngress {
    public interface RefAdapter {
        boolean accepts(String type);
        Map<String,Object> resolve(String owner,String type,String id,Long version);
    }
    private static final long LEASE=120_000;
    private final StudioRepository db;
    private final StudioJson json;
    private final StudioConversationService conversations;
    private final StudioWorkspaceService workspaces;
    private final StudioConversationIntentGraph intents;
    private final List<RefAdapter> adapters;private final StudioConversationAnchors anchors;
    public StudioConversationIngress(StudioRepository db,StudioJson json,StudioConversationService conversations,
                                     StudioWorkspaceService workspaces,StudioConversationIntentGraph intents,List<RefAdapter> adapters){
        this.db=db;this.json=json;this.conversations=conversations;this.workspaces=workspaces;this.intents=intents;this.adapters=List.copyOf(adapters);this.anchors=new StudioConversationAnchors(db,json);
    }
    private StudioListingSubmissionExecution listingSubmission;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindListingSubmission(StudioListingSubmissionExecution actual){listingSubmission=actual;}
    private StudioMarketingDraftService marketing;
    @org.springframework.beans.factory.annotation.Autowired(required=false) void bindMarketingDraft(StudioMarketingDraftService v){marketing=v;}
    private StudioViewingGoalSource viewing;
    @org.springframework.beans.factory.annotation.Autowired(required=false) void bindViewingGoal(StudioViewingGoalSource source){viewing=source;}
    private StudioInterviewExecution interview;
    @org.springframework.beans.factory.annotation.Autowired(required=false) void bindInterview(StudioInterviewExecution v){interview=v;}
    private StudioReviewGoalSource reviewGoal;
    @org.springframework.beans.factory.annotation.Autowired(required=false) void bindReviewGoal(StudioReviewGoalSource source){reviewGoal=source;}
    private StudioConversationRecommendationService recommendation;
    @org.springframework.beans.factory.annotation.Autowired(required=false) void bindRecommendation(StudioConversationRecommendationService source){recommendation=source;}
    private static boolean recommend(String goal){return StudioConversationRecommendationService.RECOMMEND.equals(goal)||StudioConversationRecommendationService.COMPARE.equals(goal);}
    private static boolean projectGoal(String goal,List<Map<String,Object>> refs){return StudioProjectMatchInput.GOAL.equals(goal)||recommend(goal)&&refs.stream().anyMatch(v->"BUYER_PROJECT_RELATION".equals(v.get("customerRefType")));}
    record Request(String id,String text,String target,List<Map<String,Object>> refs,String hash){}
    // 不把常见访问凭据放进模型上下文或可见时间线。
    private String safeText(String value) {
        if (value == null) return "";
        return value.replaceAll("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]+", "$1[已隐藏]")
                .replaceAll("(?i)((?:ticket|accessToken|refreshToken)[\\\"']?\\s*[:=]\\s*[\\\"']?)[^\\s\\\"'&,}]+", "$1[已隐藏]");
    }
    record Claim(String lease,Map<String,Object> replay){}
    private Request parse(Map<String,Object> body){
        if(!Set.of("requestId","content","targetWorkId","businessRefs").containsAll(body.keySet()))throw StudioException.invalid("不得提交身份、状态、运行或权限参数");
        String id=json.required(body.get("requestId"),"请求编号",128),text=safeText(json.required(body.get("content"),"内容",8000));
        String target=body.get("targetWorkId")==null?null:json.required(body.get("targetWorkId"),"工作编号",64);
        Object raw=body.getOrDefault("businessRefs",List.of());if(!(raw instanceof List<?> input)||input.size()>32)throw StudioException.invalid("请选择本次目标需要的业务引用");
        List<Map<String,Object>> refs=new ArrayList<>();Set<String> seen=new HashSet<>();
        for(Object ref:input){var m=json.object(ref);
            if(!Set.of("type","id","version").containsAll(m.keySet()))throw StudioException.invalid("业务引用仅允许类型、编号和版本");
            String type=json.required(m.get("type"),"引用类型",64),key=json.required(m.get("id"),"对象编号",128);
            if(!type.matches("[A-Z][A-Z0-9_]{0,63}")||!seen.add(type+":"+key))throw StudioException.invalid("业务引用类型无效或重复");
            var v=new LinkedHashMap<String,Object>();v.put("type",type);v.put("id",key);
            if(m.containsKey("version")){if(!(m.get("version") instanceof Integer||m.get("version") instanceof Long))throw StudioException.invalid("业务版本必须为整数");long version=json.number(m.get("version"));if(version<0||version>9007199254740991L)throw StudioException.invalid("业务版本无效");v.put("version",version);}
            refs.add(v);
        }
        var canonical=new LinkedHashMap<String,Object>();canonical.put("content",text);canonical.put("targetWorkId",target);canonical.put("businessRefs",refs);
        return new Request(id,text,target,List.copyOf(refs),json.hash(canonical));
    }
    public Map<String,Object> submit(String owner,String cid,Map<String,Object> body,Runnable reauthorize){
        Request r=parse(body);
        conversations.requireConversation(owner,cid,false);
        // 先验证指定目标属于本人当前会话，再向模型提供可用工作代号。
        var choices=targets(owner,cid,r.target);
        Claim claim=reserve(owner,cid,r);
        if(claim.replay!=null)return claim.replay;
        try{
            var safeRefs=new ArrayList<Map<String,Object>>();
            var labels=new LinkedHashMap<String,String>();var items=new ArrayList<Map<String,Object>>();
            for(var w:choices){String label="W"+(labels.size()+1);labels.put(label,json.text(w.get("work_id")));items.add(Map.of("label",label,"title",safeText(json.text(w.get("title")))));}
            var input=new LinkedHashMap<String,Object>();input.put("instruction",r.text);input.put("works",items);input.put("userSelectedWork",r.target==null?"":"W1");input.put("selectedTypes",r.refs.stream().map(v->v.get("type")).toList());
            var proposed=intents.understand(input);
            // 模型只见本轮声明的引用类型；耗时分类结束后才读取当前版本，不缓存分类前的旧权限和状态。
            reauthorize.run();
            boolean reviewInput=r.refs.stream().anyMatch(ref->"REVIEW".equals(ref.get("type")));
            if(reviewInput||StudioReviewGoalSource.GOAL.equals(proposed.goalEvidence())){
                if(proposed.intent()!=StudioConversationIntentGraph.Intent.NEW_WORK||r.target!=null||!StudioReviewGoalSource.GOAL.equals(proposed.goalEvidence())||!StudioReviewGoalSource.eligible(r.text,r.refs))
                    proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,"请从原复盘事项选择一个明确版本，并说明是否拟定行动计划交由本人确认。",null);
                else{if(reviewGoal==null)throw StudioException.unavailable("原复盘事项入口未开放");reviewGoal.requireAllowed(owner);}
            }else for(var ref:r.refs)safeRefs.add(resolveWithinConversation(owner,cid,ref));
            if(r.refs.isEmpty()&&proposed.reference()!=null){
                var remembered=anchors.lookup(owner,cid,proposed.reference(),r.text);
                if(remembered==null)proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,"请明确选择本次要办理的业务对象。",null);
                else safeRefs.add(resolveWithinConversation(owner,cid,remembered));
            }
            // 已锁定普通访谈目标时，分类有歧义必须澄清；不能退回通用工具并绕过原题目确认。
            if(proposed.intent()==StudioConversationIntentGraph.Intent.NEW_WORK&&!StudioInterviewExecution.goal(proposed.goalEvidence())&&
                    (r.refs.stream().anyMatch(ref->"INTERVIEW_SESSION".equals(ref.get("type")))||!StudioInterviewExecution.preparations(r.text).isEmpty()||StudioInterviewExecution.startInstruction(r.text)))
                proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,"请说明是准备候选题、发起新访谈，还是启动所选已确认题目的原场次。",null);
            boolean selectedDraft=r.refs.stream().anyMatch(ref->Set.of(StudioMarketingDraftService.TYPE,StudioMarketingDraftService.GENERATED_TYPE).contains(ref.get("type")));
            if(StudioMarketingDraftService.isGoal(proposed.goalEvidence())||selectedDraft&&proposed.intent()==StudioConversationIntentGraph.Intent.NEW_WORK){
                if(StudioMarketingDraftService.SAVE.equals(proposed.goalEvidence())&&r.refs.size()==1&&"LISTING".equals(r.refs.get(0).get("type")))
                    proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,"请先在原营销入口生成文案，再选择本会话的原生成文案和房源保存。",null);
                else if(!StudioMarketingDraftService.eligible(proposed.goalEvidence(),r.text,r.refs,safeRefs))
                    proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,"请明确选择已生成文案及其房源，或选择原营销工作稿，说明保存、送审还是申请发布。",null);
                else{if(marketing==null)throw StudioException.unavailable("原营销草稿入口未开放");marketing.requireAllowed(owner,proposed.goalEvidence());}
            }
            boolean selectedViewing=r.refs.stream().anyMatch(x->StudioViewingGoalSource.TYPE.equals(x.get("type")));
            if(StudioViewingGoalSource.isGoal(proposed.goalEvidence())||selectedViewing&&proposed.intent()==StudioConversationIntentGraph.Intent.NEW_WORK){
                if(!StudioViewingGoalSource.isGoal(proposed.goalEvidence())||!StudioViewingGoalSource.eligible(proposed.goalEvidence(),r.text,r.refs,safeRefs))
                    proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,"请选择唯一原预约并说明是核对详情还是由本人取消。实看和反馈不是预约。",null);
                else{if(viewing==null)throw StudioException.unavailable("当前环境未开放原预约核对");viewing.requireAllowed(owner,proposed.goalEvidence());}
            }
            if(StudioInterviewExecution.goal(proposed.goalEvidence())){
                if(!StudioInterviewExecution.eligible(proposed.goalEvidence(),r.text,safeRefs,r.refs))
                    proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,"请明确访谈场景、受访角色与目的；启动现有场次需选择原场次及版本，题目仍由发起人确认。",null);
                else{if(interview==null)throw StudioException.unavailable("当前环境未开放普通访谈办理");interview.requireAllowed(owner);}
            }
            if(StudioListingSubmissionExecution.GOAL.equals(proposed.goalEvidence())){
                if(!StudioListingSubmissionExecution.eligible(r.text,safeRefs,r.refs)){
                    proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,"请明确选中一套房源及其当前版本，并说明是否申请提交上架。",null);
                }else{
                    if(listingSubmission==null)throw StudioException.unavailable("当前环境未开放对话上架申请，未办理。");
                    listingSubmission.requireAllowed(owner);
                }
            }
            if(StudioCustomerReadGoalSource.GOAL.equals(proposed.goalEvidence())&&(!StudioCustomerReadGoalSource.supports(safeRefs)||!StudioCustomerReadGoalSource.affirmativeRead(r.text)))
                proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,"请明确选择要核对的买方、业主源档或买方楼盘关系。",null);
            if(recommend(proposed.goalEvidence())&&recommendation==null)throw StudioException.unavailable("推荐成果入口尚未就绪");
            if(recommend(proposed.goalEvidence())&&safeRefs.stream().anyMatch(v->"customer-role-reference".equals(v.get("sourceSystem"))&&!"BUYER_PROJECT_RELATION".equals(v.get("customerRefType"))))
                proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,"正式推荐请明确选择一个买方楼盘关系，不能只凭姓名或买卖方档案推断。",null);
            if(projectGoal(proposed.goalEvidence(),safeRefs)){
                if(StudioProjectMatchInput.prepare(r.text,safeRefs)==null)proposed=new StudioConversationIntentGraph.Decision(StudioConversationIntentGraph.Intent.CLARIFY,null,
                    "请在本次消息选择一个买方楼盘关系，并按原匹配条件提供：匹配房源，地区编码 XXXXXX，预算上限 N 元。其他偏好可在原工作台补充。",null);
                else StudioProjectMatchInput.authorize(owner);
            }
            final var decision=proposed;
            return db.transaction(()->{
                conversations.requireConversation(owner,cid,true);
                var row=locked(owner,cid,r.id);if(row.get("result_json")!=null)return json.read(json.text(row.get("result_json")));
                if(!Objects.equals(row.get("lease_id"),claim.lease)||json.number(row.get("expires_ms"))<System.currentTimeMillis())throw StudioException.conflict("REQUEST_IN_PROGRESS","原请求需重试读取");
                reauthorize.run();
                var receipt=apply(owner,cid,r,labels,decision,safeRefs);
                // 新工作按原指令冻结目标清单；模型给出目标类别，本次真实领域读取给出各自回执，两者不可替代。
                if(decision.intent()==StudioConversationIntentGraph.Intent.NEW_WORK && "NEW_WORK".equals(receipt.get("intent"))
                        && "MANAGED_LISTING_STATUS".equals(decision.goalEvidence()) && !safeRefs.isEmpty()){
                    StudioManagedListingGoalSource.record(db,json,owner,cid,r.id,receipt,safeRefs);
                }
                if(StudioCustomerReadGoalSource.GOAL.equals(decision.goalEvidence())&&"NEW_WORK".equals(receipt.get("intent")))
                    StudioCustomerReadGoalSource.record(db,json,owner,cid,r.id,receipt,safeRefs);
                if(StudioListingSubmissionExecution.GOAL.equals(decision.goalEvidence())&&"NEW_WORK".equals(receipt.get("intent")))
                    listingSubmission.register(owner,cid,r.id,receipt,safeRefs.get(0));
                if(StudioProjectMatchInput.GOAL.equals(decision.goalEvidence())&&"NEW_WORK".equals(receipt.get("intent")))
                    StudioProjectMatchGoalSource.record(db,json,owner,cid,r.id,receipt,safeRefs.get(0));
                if(StudioMarketingDraftService.isGoal(decision.goalEvidence())&&"NEW_WORK".equals(receipt.get("intent")))
                    marketing.register(owner,cid,receipt,decision.goalEvidence(),safeRefs);
                if(StudioViewingGoalSource.isGoal(decision.goalEvidence())&&"NEW_WORK".equals(receipt.get("intent")))
                    viewing.register(owner,cid,r.id,receipt,decision.goalEvidence(),safeRefs.get(0));
                if(StudioInterviewExecution.goal(decision.goalEvidence())&&"NEW_WORK".equals(receipt.get("intent")))
                    interview.register(owner,cid,r.id,receipt,decision.goalEvidence(),r.text,safeRefs);
                if(StudioReviewGoalSource.GOAL.equals(decision.goalEvidence())&&"NEW_WORK".equals(receipt.get("intent")))
                    reviewGoal.register(owner,cid,r.id,receipt,r.refs.get(0));
                if(recommend(decision.goalEvidence())&&"NEW_WORK".equals(receipt.get("intent")))
                    recommendation.register(owner,cid,receipt,decision.goalEvidence());
                // 明确给出的复盘事项号仍是待核输入；真人原 prepare 才核实，不混入业务真源锚。
                if(!reviewInput&&r.refs.size()==safeRefs.size())for(int i=0;i<r.refs.size();i++)anchors.remember(owner,cid,r.id,r.refs.get(i),safeRefs.get(i));
                // 任何业务写入、消息和回执同事务落账；模型超时或授权撤回不能消费该请求。
                reauthorize.run();int done=db.update("UPDATE studio_v3_receipt SET result_json=? WHERE owner_id=? AND conversation_id=? AND request_id=? AND lease_id=? AND result_json IS NULL",json.write(receipt),owner,cid,r.id,claim.lease);
                if(done!=1)throw StudioException.conflict("COMMAND_CONFLICT","请求回执已变化");return receipt;
            });
        }catch(RuntimeException failed){
            db.update("UPDATE studio_v3_receipt SET expires_ms=0 WHERE owner_id=? AND conversation_id=? AND request_id=? AND lease_id=? AND result_json IS NULL",owner,cid,r.id,claim.lease);throw failed;
        }
    }
    private Map<String,Object> resolveWithinConversation(String owner,String cid,Map<String,Object> ref){
        var resolved=resolve(owner,ref);
        // 原生成物属于原会话，不能因为同一账号在另一会话传了系列号就抄入工作或选择记忆。
        if(StudioMarketingDraftService.GENERATED_TYPE.equals(ref.get("type"))&&!cid.equals(resolved.get("conversationId")))throw StudioException.missing();
        return resolved;
    }
    private Map<String,Object> resolve(String owner,Map<String,Object> ref){
        String type=json.text(ref.get("type")),id=json.text(ref.get("id"));
        var matches=adapters.stream().filter(a->a.accepts(type)).toList();
        if(matches.size()!=1)throw StudioException.unavailable("此类业务引用尚未接通唯一权威读取入口");
        var value=matches.get(0).resolve(owner,type,id,ref.containsKey("version")?json.number(ref.get("version")):null);
        if(value==null||!id.equals(value.get("id")))throw StudioException.unavailable("业务真源返回了其他对象");
        return value;
    }
    private List<Map<String,Object>> targets(String owner,String cid,String target){
        String q="SELECT w.work_id,w.title FROM studio_v3_work_link l JOIN studio_work w ON w.work_id=l.work_id AND w.owner_id=l.owner_id WHERE l.owner_id=? AND l.conversation_id=?";
        if(target!=null){var found=db.queryForList(q+" AND l.work_id=?",owner,cid,target);if(found.isEmpty())throw StudioConversationService.missing();return found;}
        return db.queryForList(q+" ORDER BY l.created_at_ms DESC,l.link_seq DESC LIMIT 12",owner,cid);
    }
    private Map<String,Object> locked(String owner,String cid,String id){
        return db.queryForList("SELECT * FROM studio_v3_receipt WHERE owner_id=? AND conversation_id=? AND request_id=? FOR UPDATE",owner,cid,id).get(0);
    }
    private Claim reserve(String owner,String cid,Request r){
        return db.transaction(()->{
            conversations.requireConversation(owner,cid,true);
            var rows=db.queryForList("SELECT * FROM studio_v3_receipt WHERE owner_id=? AND conversation_id=? AND request_id=? FOR UPDATE",owner,cid,r.id);
            String lease=json.id();long now=System.currentTimeMillis();
            if(!rows.isEmpty()){
                var row=rows.get(0);if(!r.hash.equals(row.get("request_hash")))throw StudioException.conflict("COMMAND_CONFLICT","同一请求编号不能重用为不同指令");
                if(row.get("result_json")!=null)return new Claim(null,json.read(json.text(row.get("result_json"))));
                if(json.number(row.get("expires_ms"))>now)throw StudioException.conflict("REQUEST_IN_PROGRESS","原请求仍在处理，请查询回执");
                db.update("UPDATE studio_v3_receipt SET lease_id=?,expires_ms=? WHERE owner_id=? AND conversation_id=? AND request_id=?",lease,now+LEASE,owner,cid,r.id);
            }else db.update("INSERT INTO studio_v3_receipt(owner_id,conversation_id,request_id,request_hash,lease_id,expires_ms) VALUES (?,?,?,?,?,?)",owner,cid,r.id,r.hash,lease,now+LEASE);
            return new Claim(lease,null);
        });
    }
    public Map<String,Object> receipt(String owner,String cid,String rid){
        conversations.requireConversation(owner,cid,false);var rows=db.queryForList("SELECT result_json FROM studio_v3_receipt WHERE owner_id=? AND conversation_id=? AND request_id=?",owner,cid,rid);
        if(rows.isEmpty())throw StudioConversationService.missing();if(rows.get(0).get("result_json")==null)throw StudioException.conflict("REQUEST_IN_PROGRESS","尚无可恢复的提交回执，可按原编号重试");
        return json.read(json.text(rows.get(0).get("result_json")));
    }
    private Map<String,Object> apply(String owner,String cid,Request r,Map<String,String> labels,StudioConversationIntentGraph.Decision answer,List<Map<String,Object>> refs){
        var intent=answer.intent();String work=null,run=null,mid=null;
        String selected=labels.get(answer.selection());String reply=safeText(answer.reply());
        if(r.target!=null&&intent==StudioConversationIntentGraph.Intent.NEW_WORK){intent=StudioConversationIntentGraph.Intent.CLARIFY;reply="这条指令是继续所选工作，还是发起新的目标？";}
        if(Set.of(StudioConversationIntentGraph.Intent.CONTINUE_WORK,StudioConversationIntentGraph.Intent.NEW_RUN,StudioConversationIntentGraph.Intent.WAIT_INPUT).contains(intent)){
            if(r.target!=null && selected==null && answer.selection()==null)selected=r.target;
            if(selected==null||(r.target!=null&&!r.target.equals(selected))){intent=StudioConversationIntentGraph.Intent.CLARIFY;reply="请明确选择要继续的工作。";}
        }
        String commandKey="v3-"+json.hash(List.of(owner,cid,r.id));
        if(intent==StudioConversationIntentGraph.Intent.CHAT||intent==StudioConversationIntentGraph.Intent.CLARIFY){
            long now=System.currentTimeMillis();mid=json.id();String assistant=json.id();
            db.update("INSERT INTO studio_v3_message(message_id,owner_id,conversation_id,request_id,role,content,created_at_ms) VALUES (?,?,?,?,?,?,?)",mid,owner,cid,r.id,"user",r.text,now);
            db.update("INSERT INTO studio_v3_message(message_id,owner_id,conversation_id,request_id,role,content,created_at_ms) VALUES (?,?,?,?,?,?,?)",assistant,owner,cid,r.id,"assistant",reply,now+1);
            conversations.touch(owner,cid,now+1);
        }else{
            if(intent==StudioConversationIntentGraph.Intent.NEW_WORK){
                // 运行只持有办理所需对象和版本；营销服务自己按授权回读原生成物，不把历史会话或执行号作模型材料。
                var selectedRefs=refs.stream().map(ref->{
                    if(!"marketingGeneratedArtifact".equals(ref.get("type")))return ref;
                    return Map.of("type",ref.get("type"),"id",ref.get("id"),"sourceRevision",ref.get("sourceRevision"),"sourceSystem",ref.get("sourceSystem"),"label",ref.get("label"));
                }).toList();
                if(projectGoal(answer.goalEvidence(),refs))
                    selectedRefs=List.of(refs.get(0),StudioProjectMatchInput.scopedCustomer(refs.get(0)));
                var created=workspaces.create(owner,Map.of("requestId",commandKey,"goal",r.text,"context",Map.of("refs",selectedRefs)));
                work=json.text(created.get("workId"));conversations.linkCreatedWork(owner,cid,work);
            }else{
                work=selected;targets(owner,cid,work);
                if(!refs.isEmpty())throw StudioException.conflict("CONTEXT_CONFLICT","请先在原工作确认本次业务对象");
            }
            var w=db.work(owner,work,true);var data=new LinkedHashMap<String,Object>();
            data.put("requestId",commandKey);data.put("message",r.text);data.put("expectedContextRevision",w.get("context_revision"));
            if(intent==StudioConversationIntentGraph.Intent.WAIT_INPUT){
                var runs=db.queryForList("SELECT run_id FROM studio_run WHERE owner_id=? AND work_id=? ORDER BY created_at_ms DESC,request_id DESC LIMIT 1",owner,work);
                if(runs.isEmpty())throw StudioException.conflict("CONTINUATION_STATE_INVALID","没有可续接的原执行");
                data.put("mode","CONTINUE");data.put("continueRunId",runs.get(0).get("run_id"));
            }else{
                // 原执行状态不可核实时不能按“空闲”处理，否则可能重复执行业务。
                var prior=db.queryForList("SELECT * FROM studio_run WHERE owner_id=? AND work_id=? ORDER BY created_at_ms DESC,request_id DESC LIMIT 1",owner,work);
                if(!prior.isEmpty()){
                    String status=json.text(workspaces.runView(owner,w,prior.get(0)).get("rawStatus"));
                    if(Set.of("ACCEPTED","RUNNING","CANCEL_REQUESTED","WAITING_USER_APPROVAL","WAITING_USER_INPUT").contains(status))throw StudioException.conflict("RUN_ACTIVE","请先完成当前执行、补充或待决策事项");
                    if(!Set.of("COMPLETED","FAILED","CANCELLED","CANCELED","TERMINATED","REJECTED").contains(status))throw StudioException.unavailable("暂时不能核实原执行状态，未发起新的执行");
                }
                data.put("mode","NEW");
            }
            if(intent==StudioConversationIntentGraph.Intent.NEW_WORK&&projectGoal(answer.goalEvidence(),refs)){
                StudioProjectMatchInput.authorize(owner);var input=StudioProjectMatchInput.prepare(r.text,refs);
                if(input==null)throw StudioException.invalid("本次楼盘匹配条件不完整");
                data.put("action","customer.listings.match");data.put("matchingProject",input);
            }
            // 原项目匹配是固定客户工作流，绑定的是精确关系和原匹配 Run；不塞入通用跨事项 Memory.START。
            var submitted=workspaces.submitConversation(owner,work,data,intent==StudioConversationIntentGraph.Intent.NEW_WORK&&!projectGoal(answer.goalEvidence(),refs));run=json.required(submitted.get("runId"),"受理的运行编号",128);
            var rows=db.queryForList("SELECT message_id FROM studio_message WHERE work_id=? AND request_id=? AND role='user'",work,commandKey);
            if(rows.size()!=1)throw StudioException.unavailable("原工作未返回可核验的用户消息");mid=json.text(rows.get(0).get("message_id"));
            conversations.touch(owner,cid,System.currentTimeMillis());
        }
        var result=new LinkedHashMap<String,Object>();result.put("conversationId",cid);result.put("requestId",r.id);result.put("messageId",mid);result.put("intent",intent.name());result.put("workId",work);result.put("runId",run);return result;
    }
}
