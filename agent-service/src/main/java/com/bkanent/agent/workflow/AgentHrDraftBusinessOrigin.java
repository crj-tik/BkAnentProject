package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.fasterxml.jackson.databind.*;
import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只记录受管 SAVE 本人的原店正证，私会话、一般执行历史及恢复不回填。 */
final class AgentHrDraftBusinessOrigin {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final long company;
    private boolean storeReviews;
    AgentHrDraftBusinessOrigin(JdbcTemplate jdbc,ObjectMapper json,long company) {
        if(company<1)throw denied();this.jdbc=jdbc;this.json=json;this.company=company;
    }
    void bindStoreReviews(boolean enabled){storeReviews=enabled;}
    private boolean siteEvidence,publicationFollowUp;
    void bindSiteEvidence(boolean enabled){siteEvidence=enabled;}
    void bindPublicationFollowUp(boolean enabled){publicationFollowUp=enabled;}
    void admit(SupervisedDraftStore.Row row,String request,SupervisedDraftStore.State state,String inputHash,AgentAuthorizationScope.Entry checked){
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                ||!TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))throw denied();
        var s=checked.session();var c=s.context();var root=state.root();
        var binding=checked.executionBinding();
        // 授权请求 ID 仅关联 Auth 的本次签名；业务命令 ID 已由协调器的 executionHash 和下方原始幂等键绑定。
        if(!row.actor().equals(checked.requireActor(row.actor()))||!row.run().equals(c.runId())||!row.session().equals(c.sessionId())
                ||binding==null||!c.requestId().equals(binding.requestId())||!row.actor().equals(binding.actorId())
                ||!row.run().equals(binding.runId())||!row.session().equals(binding.sessionId()))throw denied();
        var ref=root.at("/payload/listingRef");var broker=c.businessIdentities().get("BROKER");var shop=c.orgStoreId();
        if(!Long.valueOf(company).equals(c.companyId())||shop==null||shop<1||broker==null||broker<1||c.departmentId()!=null
                ||!com.bkanent.common.authz.HrRolePolicyEvidence.permitsBoundVerified(checked.response(),c,s.snapshot())||!"legacy-local".equals(ref.path("sourceSystem").textValue()))return;
        long listing=positive(ref.path("sourceId").textValue());
        if(listing<=0||!root(root,row.run(),request))return;
        s.requirePermission(SupervisedDraftCoordinator.WRITE);
        if(jdbc.update("""
             INSERT INTO agent_hr_draft_original_scope(run_id,request_id,actor_id,company_id,original_store,original_broker,
                   admission_hash,root_hash,listing_id) VALUES(?,?,?,?,?,?,?,?,?)
             """,row.run(),request,row.actor(),company,shop,broker,inputHash,hash(root),listing)!=1)throw denied();
    }

    record Recovery(String run,String request,Item item,String join,String listing) {
        HrHandoffStoreDraftJoin.Link link(){return new HrHandoffStoreDraftJoin.Link(item.opaqueRef(),listing,join);}
    }
    record DraftCut(List<Recovery> items,boolean unknown) { }
    private record Raw(String run,String request,String state,String lease,long until,String approval,Long expires,String command,
            String result,String inputHash,String actor,String workflowActor,Long company,Long store,Long broker,String savedHash,String rootHash,Long listing) { }

    DraftCut cut(Target t,long now,boolean lock) {return cut(t,now,lock,Map.of(),Set.of());}
    DraftCut cut(Target t,long now,boolean lock,Map<String,AgentHrScopeAdmission.Prior> inherited,Set<String> retired) {
        return cut(t,now,lock,inherited,retired,null);
    }
    DraftCut cutPage(Target t,long now,Map<String,AgentHrScopeAdmission.Prior> inherited,Set<String> retired,List<String> selected){
        if(selected==null||selected.isEmpty()||selected.size()>HrHandoffJdbcPages.PAGE_SIZE
                ||selected.stream().anyMatch(id->id==null||!id.matches("[A-Za-z0-9._:-]{1,128}"))
                ||!selected.equals(selected.stream().distinct().sorted().toList())||!selected.containsAll(inherited.keySet())
                ||!selected.containsAll(retired))throw denied();
        return cut(t,now,true,inherited,retired,selected);
    }
    private DraftCut cut(Target t,long now,boolean lock,Map<String,AgentHrScopeAdmission.Prior> inherited,Set<String> retired,List<String> selected) {
        if(t.source().company()!=company)throw denied();
        String outgoing=Long.toString(t.source().outgoing());
        var args=new ArrayList<Object>(List.of(outgoing,outgoing));
        args.addAll(inherited.keySet());
        String inheritedClause=inherited.isEmpty()?"":" OR w.run_id IN ("+"?,".repeat(inherited.size()-1)+"?)";
        String pageClause=selected==null?"":" AND w.run_id IN ("+String.join(",",Collections.nCopies(selected.size(),"?"))+")";
        if(selected!=null)args.addAll(selected);
        // 不按原店筛掉历史；没有期限、原门店或业务正证的活跃命令都保留待核。
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
              SELECT w.run_id,w.active_request_id,w.state_json,w.lease_token,w.lease_until_ms,w.approval_id,w.approval_expires_ms,
                     c.required_operation,c.result_json,c.input_hash,o.actor_id,w.actor_id,o.company_id,o.original_store,o.original_broker,
                     o.admission_hash,o.root_hash,o.listing_id
                FROM agent_supervised_draft_workflow w
                LEFT JOIN agent_supervised_draft_command c ON c.run_id=w.run_id AND c.request_id=w.active_request_id
                LEFT JOIN agent_hr_draft_original_scope o ON o.run_id=w.run_id AND o.request_id=w.active_request_id
               WHERE (w.actor_id=? OR EXISTS(SELECT 1 FROM agent_hr_draft_original_scope p WHERE p.run_id=w.run_id AND p.actor_id=?)
             """+inheritedClause+")"+pageClause+" ORDER BY w.run_id /* HR_PAGE */",(r,n)->new Raw(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),
                r.getString(6),r.getObject(7,Long.class),r.getString(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12),
                r.getObject(13,Long.class),r.getObject(14,Long.class),r.getObject(15,Long.class),r.getString(16),r.getString(17),
                r.getObject(18,Long.class)),args.toArray());
        var items=new ArrayList<Recovery>();boolean unknown=false;
        for(var x:rows){
            if(retired.contains(x.run()))continue;
            var previous=inherited.get(x.run());
            String actor=previous==null?outgoing:previous.actor();
            if(lock&&!jdbc.queryForList("SELECT run_id FROM agent_supervised_draft_workflow WHERE run_id=? AND actor_id=? FOR UPDATE",
                    String.class,x.run(),actor).equals(List.of(x.run())))return new DraftCut(List.of(),true);
            if(!actor.equals(x.workflowActor())){unknown=true;continue;}
            try{
                var st=json.readValue(x.state(),SupervisedDraftStore.State.class);
                if(x.request()==null){
                    if(storeReviews&&Set.of("WAITING_HUMAN","APPROVED").contains(st.status())){
                        var reviewed=reviewed(t,x,st,now,actor);
                        if(reviewed==null)unknown=true;else items.add(reviewed);
                        continue;
                    }
                    if(x.lease()!=null||x.until()!=0||x.approval()!=null||x.expires()!=null
                            ||!Set.of("EMPTY","SAVED","APPROVED","FAILED").contains(st.status()))unknown=true;
                    continue;
                }
                if(x.lease()!=null||x.until()!=0||x.approval()!=null||x.expires()!=null||!"RECOVERY_REQUIRED".equals(st.status())
                        ||!SupervisedDraftCoordinator.WRITE.equals(x.command())||x.result()!=null||!actor.equals(x.actor())
                        ||!Long.valueOf(t.source().company()).equals(x.company())||!Long.valueOf(t.originalStore()).equals(x.store())
                        ||x.broker()==null||x.broker()<1||!valid(x.inputHash())||!x.inputHash().equals(x.savedHash())
                        ||!root(st.root(),x.run(),x.request())||!hash(st.root()).equals(x.rootHash())||x.listing()==null||x.listing()<1){
                    unknown=true;continue;
                }
                var root=st.root();
                if(st.call()==null||st.call().humanDecision()!=null||st.call().pendingDomain()!=null||st.call().refreshBase()!=null){
                    unknown=true;continue;
                }
                var resume=st.call().request();var listing=resume.at("/payload/outcome/payload/snapshot");
                if(!"RESUME_DOMAIN".equals(resume.path("kind").textValue())||!x.run().equals(resume.path("workflowId").textValue())
                        ||!SupervisedDraftCoordinator.SAVE.equals(resume.path("action").textValue())
                        ||!SupervisedDraftCoordinator.MARKETING.equals(resume.path("targetAgent").textValue())
                        ||!root.path("messageId").equals(resume.at("/payload/agentTaskId"))
                        ||!"SUCCEEDED".equals(resume.at("/payload/outcome/status").textValue())
                        ||!"AVAILABLE".equals(resume.at("/payload/outcome/payload/status").textValue())
                        ||!"legacy-local".equals(root.at("/payload/listingRef/sourceSystem").textValue())
                        ||x.listing()!=positive(root.at("/payload/listingRef/sourceId").textValue())
                        ||!Long.toString(x.listing()).equals(listing.path("listingId").asText())
                        ||!valid(listing.path("contentHash").textValue())||!listing.path("listingVersion").isTextual()
                        ||!"ON_SALE".equals(listing.path("listingStatus").textValue())){
                    unknown=true;continue;
                }
                // 坚持使用已落库的确切 Listing 交换，不拿续办时现房源或同一人的别次回复补证。
                var hops=jdbc.query("""
                          SELECT request_json,result_json FROM agent_supervised_draft_exchange WHERE run_id=? AND request_id=? LIMIT 17
                        """,(r,n)->List.of(read(r.getString(1)),read(r.getString(2))),x.run(),x.request());
                if(hops.size()>16||hops.stream().filter(h -> links(root,resume,h.get(0),h.get(1))).count()!=1){
                    unknown=true;continue;
                }
                String key=digest("agent-hr-draft-lease-bound:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+x.run()+"\n"+x.request());
                String version=digest(key+"\n"+x.broker()+"\n"+x.inputHash()+"\n"+x.rootHash()+"\n"+hash(resume));
                var pairing=HrHandoffStoreDraftJoin.bound(t,x.listing(),x.run(),x.request(),root.path("messageId").textValue(),
                        resume.path("messageId").textValue(),MarketingReturnLineage.requestHash(root),MarketingReturnLineage.requestHash(resume));
                items.add(new Recovery(x.run(),x.request(),new Item(key,version),pairing,HrHandoffStoreDraftJoin.listingPointer(t,x.listing())));
            }catch(com.fasterxml.jackson.core.JsonProcessingException|IllegalArgumentException|IllegalStateException|NullPointerException malformed){unknown=true;}
        }
        var actual=items.stream().map(Recovery::run).collect(java.util.stream.Collectors.toSet());
        if(!actual.containsAll(inherited.keySet())||selected!=null&&!actual.equals(Set.copyOf(selected)))unknown=true;
        // 通用 Agent 运行没有原店/业务种类；只读否定能力。不读 JSON，不把无关联私人运行迁移给接手人。
        if(!Integer.valueOf(0).equals(jdbc.queryForObject("""
             SELECT CASE WHEN EXISTS(SELECT 1 FROM agent_hr_draft_original_scope x LEFT JOIN agent_supervised_draft_workflow w ON w.run_id=x.run_id
                    WHERE x.actor_id=? AND (w.run_id IS NULL OR w.actor_id<>x.actor_id))
                OR EXISTS(SELECT 1 FROM agent_orchestration_run WHERE user_id=?)
                  OR EXISTS(SELECT 1 FROM agent_async_task WHERE user_id=? OR user_id IS NULL)
                  OR EXISTS(SELECT 1 FROM agent_async_workflow WHERE user_id=? OR user_id IS NULL) THEN 1 ELSE 0 END
             """,Integer.class,outgoing,outgoing,outgoing,outgoing)))unknown=true;
        return new DraftCut(List.copyOf(items),unknown);
    }
    private record Origin(String request,String actor,long company,long store,long broker,String commandHash,String rootHash,long listing) { }
    private record Command(String request,String op,String hash,JsonNode view) { }
    private record Hop(JsonNode request,JsonNode result,long observed) { }
    private Recovery reviewed(Target t,Raw x,SupervisedDraftStore.State state,long cutAt,String actor){
        if(x.lease()!=null||x.until()!=0||state.call()!=null||state.draft()==null||state.failure()!=null||state.originalApproval()!=null)return null;
        var origins=jdbc.query("""
            SELECT request_id,actor_id,company_id,original_store,original_broker,admission_hash,root_hash,listing_id
             FROM agent_hr_draft_original_scope WHERE run_id=? ORDER BY request_id LIMIT 2
            """,(r,n)->new Origin(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getLong(5),
                    r.getString(6),r.getString(7),r.getLong(8)),x.run());
        if(origins.size()!=1)return null;
        var saved=origins.get(0);
        if(!actor.equals(saved.actor())||saved.company()!=t.source().company()||saved.store()!=t.originalStore()
                ||saved.broker()<1||saved.listing()<1||!valid(saved.commandHash())||!valid(saved.rootHash()))return null;
        boolean pending="WAITING_HUMAN".equals(state.status());
        var commands=jdbc.query("""
             SELECT request_id,required_operation,input_hash,result_json FROM agent_supervised_draft_command
              WHERE run_id=? ORDER BY request_id LIMIT ?
            """,(r,n)->new Command(r.getString(1),r.getString(2),r.getString(3),read(r.getString(4))),x.run(),publicationFollowUp?68:4);
        if(commands.size()>67||commands.stream().anyMatch(c->!valid(c.hash())||!x.run().equals(c.view().path("runId").textValue())))return null;
        String linkedApplication=null;
        if(publicationFollowUp&&!pending&&commands.size()>3){
            // 同一真实已审稿可以有多个确切受理件。逐笔核对原三跳；只合并历史摘要，不转 Agent 会话。
            var facts=new TreeMap<String,String>();
            var remaining=new ArrayList<Command>();
            for(var command:commands){
                if(!"ACCEPTED".equals(command.view().at("/publicationApplication/state").textValue())){
                    remaining.add(command);continue;
                }
                var acceptedId=command.view().at("/publicationApplication/accepted/applicationId").textValue();
                var fact=siteApplication(x.run(),actor,state.draft(),command);
                if(!SupervisedDraftCoordinator.WRITE.equals(command.op())||fact==null||facts.putIfAbsent(acceptedId,fact)!=null)return null;
            }
            if(facts.isEmpty())return null;
            linkedApplication=facts.size()==1?facts.firstEntry().getValue():digest("agent-hr-v2-accepted-history:v1\n"+String.join("\n",facts.values()));
            commands=List.copyOf(remaining);
        }else if(siteEvidence&&!pending&&commands.size()==4){
            var application=commands.stream().filter(c->"ACCEPTED".equals(c.view().at("/publicationApplication/state").textValue())).toList();
            if(application.size()!=1)return null;
            var extra=application.get(0);
            linkedApplication=siteApplication(x.run(),actor,state.draft(),extra);
            if(linkedApplication==null)return null;
            commands=commands.stream().filter(c->!c.request().equals(extra.request())).toList();
        }
        if(commands.size()!=(pending?2:3))return null;
        var save=find(commands,SupervisedDraftCoordinator.WRITE,"SAVED");
        var submit=find(commands,SupervisedDraftCoordinator.WRITE,"WAITING_HUMAN");
        if(save==null||submit==null||!saved.request().equals(save.request())||!saved.commandHash().equals(save.hash()))return null;
        var s=hops(x.run(),save.request());var opened=hops(x.run(),submit.request());
        if(s.size()!=3||opened.size()!=1)return null;
        var start=exactHop(s,"REQUEST",SupervisedDraftCoordinator.SAVE,"WAITING_DOMAIN",x.run());
        var listing=exactHop(s,"REQUEST","listing.snapshot.read","SUCCEEDED",x.run());
        var terminal=exactHop(s,"RESUME_DOMAIN",SupervisedDraftCoordinator.SAVE,"SUCCEEDED",x.run());
        var open=exactHop(opened,"REQUEST",SupervisedDraftCoordinator.SUBMIT,"WAITING_HUMAN",x.run());
        if(open==null&&pending)open=exactHop(opened,"REQUEST",SupervisedDraftCoordinator.SUBMIT_IMAGES,"WAITING_HUMAN",x.run());
        if(start==null||listing==null||terminal==null||open==null)return null;
        var draft=state.draft();var original=save.view().path("draft");
        if(!root(start.request(),x.run(),save.request())||!saved.rootHash().equals(hash(start.request()))
                ||!"legacy-local".equals(start.request().at("/payload/listingRef/sourceSystem").textValue())
                ||saved.listing()!=positive(start.request().at("/payload/listingRef/sourceId").textValue())
                ||!links(start.request(),terminal.request(),listing.request(),listing.result())
                ||!start.result().path("messageId").equals(terminal.request().path("inReplyTo"))
                ||!terminal.result().path("payload").equals(original)||!submit.view().path("draft").equals(draft)
                ||!HrHandoffStoreDraftJoin.exactFirstReview(open.request().path("action").textValue(),
                    original,open.request().path("payload"),draft)
                ||!submit.request().equals(open.request().path("idempotencyKey").textValue())
                ||!"marketing.review-draft".equals(open.result().at("/payload/humanAction").textValue())
                ||!draft.equals(open.result().at("/payload/view/draft")))return null;
        long deadline=java.time.Instant.parse(open.result().at("/payload/expiresAt").textValue()).toEpochMilli();
        var approval=submit.view().path("approvalId").textValue();
        if(deadline<=open.observed()||approval==null||approval.isBlank())return null;
        var steps=new ArrayList<HrHandoffStoreDraftJoin.ReviewStep>();
        steps.add(reviewStep("OPEN",open));
        if(pending){
            if(deadline<=cutAt||!Long.valueOf(deadline).equals(x.expires())||!Long.valueOf(deadline).equals(state.expiresMs())
                    ||!approval.equals(x.approval())||!approval.equals(state.approval())
                    ||!open.request().equals(state.root())||!open.result().equals(state.waitResult()))return null;
        }else{
            var confirmed=find(commands,SupervisedDraftCoordinator.REVIEW,"APPROVED");
            if(confirmed==null||!draft.equals(confirmed.view().path("draft"))||x.approval()!=null||x.expires()!=null
                    ||state.waitResult()!=null||state.root()!=null||state.approval()!=null||state.expiresMs()!=null)return null;
            var hs=hops(x.run(),confirmed.request());
            if(hs.size()!=3)return null;
            var human=exactHop(hs,"RESUME_HUMAN",SupervisedDraftCoordinator.SUBMIT,"WAITING_DOMAIN",x.run());
            var check=exactHop(hs,"REQUEST","listing.snapshot.read","SUCCEEDED",x.run());
            var finish=exactHop(hs,"RESUME_DOMAIN",SupervisedDraftCoordinator.SUBMIT,"SUCCEEDED",x.run());
            if(human==null||check==null||finish==null||human.observed()>=deadline||finish.observed()>=deadline
                    ||!open.result().path("messageId").equals(human.request().path("inReplyTo"))
                    ||!open.request().path("messageId").equals(human.request().at("/payload/agentTaskId"))
                    ||!open.result().at("/payload/subject").equals(human.request().at("/payload/subject"))
                    ||!open.result().at("/payload/challengeId").equals(human.request().at("/payload/challengeId"))
                    ||!"APPROVE".equals(human.request().at("/payload/decision").textValue())
                    ||!approval.equals(human.request().at("/payload/approvalId").textValue())
                    ||!human.result().path("messageId").equals(finish.request().path("inReplyTo"))
                    ||!open.request().path("messageId").equals(finish.request().at("/payload/agentTaskId"))
                    ||!human.result().path("messageId").equals(check.request().path("causationId"))
                    ||!human.result().at("/payload/dependencyId").equals(check.request().path("idempotencyKey"))
                    ||!check.request().path("idempotencyKey").equals(finish.request().at("/payload/dependencyId"))
                    ||!check.result().path("messageId").equals(finish.request().at("/payload/outcome/messageId"))
                    ||!check.result().path("payload").equals(finish.request().at("/payload/outcome/payload"))
                    ||!"MARKETING_DRAFT_CONFIRM".equals(check.request().at("/payload/purpose").textValue())
                    ||!draft.at("/listingSnapshot/listingRef").equals(check.request().at("/payload/listingRef"))
                    ||!approval.equals(finish.result().at("/payload/approvalId").textValue())
                    ||!draft.equals(finish.result().at("/payload/draft")))return null;
            steps.add(reviewStep("DECISION",human));steps.add(reviewStep("APPROVED",finish));
        }
        // 原始 SAVE 仍是同一个历史索引；送审原步骤只作为同案版本的证据，不当成可续跑会话。
        String savedPair=HrHandoffStoreDraftJoin.bound(t,saved.listing(),x.run(),saved.request(),
                start.request().path("messageId").textValue(),terminal.request().path("messageId").textValue(),
                MarketingReturnLineage.requestHash(start.request()),MarketingReturnLineage.requestHash(terminal.request()));
        String pair=HrHandoffStoreDraftJoin.reviewPair(savedPair,deadline,steps);
        String key=digest("agent-hr-draft-lease-bound:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+x.run()+"\n"+saved.request());
        String version=digest(key+"\n"+pair+"\n"+saved.broker()+(linkedApplication==null?"":"\n"+linkedApplication));
        return new Recovery(x.run(),saved.request(),new Item(key,version),
                pair,HrHandoffStoreDraftJoin.listingPointer(t,saved.listing()));
    }

    private String siteApplication(String run,String actor,JsonNode draft,Command c){
        // 已受理的原申请作为同稿历史证据，不把第四个命令当作待发、私有会话或可以恢复的旧权限。
        String action="marketing.publication.apply-v2";
        var all=hops(run,c.request());
        if(all.size()!=3||!"APPROVED".equals(c.view().path("status").textValue())||!draft.equals(c.view().path("draft")))return null;
        var start=exactHop(all,"REQUEST",action,"WAITING_DOMAIN",run);
        var check=exactHop(all,"REQUEST","listing.snapshot.read","SUCCEEDED",run);
        var end=exactHop(all,"RESUME_DOMAIN",action,"SUCCEEDED",run);
        if(start==null||check==null||end==null)return null;
        var version=start.request().path("contractVersion");
        var v2=com.bkanent.common.a2a.workflow.WorkflowContractRegistry.PUBLICATION_CONTRACT_VERSION.equals(version.textValue());
        if((!v2&&!"1.0".equals(version.textValue()))||!version.equals(start.result().path("contractVersion"))
                ||!version.equals(end.request().path("contractVersion"))||!version.equals(end.result().path("contractVersion"))
                ||!"1.0".equals(check.request().path("contractVersion").textValue())
                ||!"1.0".equals(check.result().path("contractVersion").textValue()))return null;
        var app=c.view().path("publicationApplication");var accepted=app.path("accepted");var ref=draft.path("ref");
        var id=accepted.path("applicationId").textValue();
        if(id==null||!id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")||!actor.equals(accepted.path("applicantUserId").textValue())
                ||accepted.path("applicationVersion").asLong()!=1||!ref.equals(accepted.path("draft"))
                ||!ref.equals(start.request().path("payload").path(v2?"reviewedDraft":"draft"))||!app.equals(end.result().path("payload"))
                ||!c.request().equals(start.request().path("idempotencyKey").textValue())
                ||!c.request().equals(start.request().at("/payload/requestId").textValue())
                ||!start.request().at("/payload/targetRef").equals(accepted.path("targetRef"))
                ||!start.request().at("/payload/channel").equals(accepted.path("channel"))
                ||!start.request().path("messageId").equals(end.request().at("/payload/agentTaskId"))
                ||!start.result().path("messageId").equals(check.request().path("causationId"))
                ||!start.result().path("messageId").equals(end.request().path("inReplyTo"))
                ||!start.result().at("/payload/dependencyId").equals(check.request().path("idempotencyKey"))
                ||!check.request().path("idempotencyKey").equals(end.request().at("/payload/dependencyId"))
                ||!check.result().path("messageId").equals(end.request().at("/payload/outcome/messageId"))
                ||!check.result().path("payload").equals(end.request().at("/payload/outcome/payload"))
                ||!"MARKETING_DRAFT_CONFIRM".equals(check.request().at("/payload/purpose").textValue())
                ||!draft.at("/listingSnapshot/listingRef").equals(check.request().at("/payload/listingRef")))return null;
        return digest("agent-hr-station-accepted-history:v1\n"+id+"\n"+c.hash()+"\n"+
                MarketingReturnLineage.requestHash(end.request())+"\n"+MarketingReturnLineage.requestHash(end.result()));
    }

    private static Command find(List<Command> commands,String op,String state){
        var m=commands.stream().filter(c->op.equals(c.op())&&state.equals(c.view().path("status").textValue())).toList();
        return m.size()==1?m.get(0):null;
    }
    private List<Hop> hops(String run,String request){
        return jdbc.query("""
            SELECT request_json,result_json,observed_ms FROM agent_supervised_draft_exchange
             WHERE run_id=? AND request_id=? ORDER BY message_id LIMIT 5
            """,(r,n)->new Hop(read(r.getString(1)),read(r.getString(2)),r.getLong(3)),run,request);
    }
    private static Hop exactHop(List<Hop> all,String kind,String action,String status,String run){
        var matches=all.stream().filter(h->kind.equals(h.request().path("kind").textValue())
                &&action.equals(h.request().path("action").textValue())&&action.equals(h.result().path("action").textValue())
                &&status.equals(h.result().path("status").textValue())&&run.equals(h.request().path("workflowId").textValue())
                &&run.equals(h.result().path("workflowId").textValue())&&h.request().path("messageId").isTextual()
                &&h.result().path("messageId").isTextual()&&h.request().path("messageId").equals(h.result().path("inReplyTo"))
                &&h.request().path("targetAgent").equals(h.result().path("sourceAgent"))).toList();
        return matches.size()==1?matches.get(0):null;
    }
    private static HrHandoffStoreDraftJoin.ReviewStep reviewStep(String kind,Hop h){
        return new HrHandoffStoreDraftJoin.ReviewStep(kind,MarketingReturnLineage.requestHash(h.request()),MarketingReturnLineage.requestHash(h.result()));
    }
    private static boolean links(JsonNode root,JsonNode resume,JsonNode sent,JsonNode result) {
        return "listing-agent".equals(sent.path("targetAgent").textValue())
                && "listing-agent".equals(result.path("sourceAgent").textValue())
                && "listing.snapshot.read".equals(sent.path("action").textValue())
                && "listing.snapshot.read".equals(result.path("action").textValue())
                && root.path("workflowId").equals(sent.path("workflowId")) && root.path("workflowId").equals(result.path("workflowId"))
                && sent.path("messageId").equals(result.path("inReplyTo")) && sent.path("causationId").equals(resume.path("inReplyTo"))
                && sent.path("idempotencyKey").equals(resume.at("/payload/dependencyId"))
                && root.at("/payload/listingRef").equals(sent.at("/payload/listingRef"))
                && "MARKETING_DRAFT_CREATE".equals(sent.at("/payload/purpose").textValue())
                && "SUCCEEDED".equals(result.path("status").textValue())
                && result.path("messageId").equals(resume.at("/payload/outcome/messageId"))
                && result.path("payload").equals(resume.at("/payload/outcome/payload"));
    }
    private JsonNode read(String raw) {
        try{return Objects.requireNonNull(json.readTree(raw));}
        catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw new IllegalStateException("原业务交换格式无效");}
    }
    private static boolean root(JsonNode r,String run,String request){
        return r!=null&&"REQUEST".equals(r.path("kind").textValue())&&run.equals(r.path("workflowId").textValue())
                &&request.equals(r.path("idempotencyKey").textValue())&&SupervisedDraftCoordinator.SAVE.equals(r.path("action").textValue())
                &&SupervisedDraftCoordinator.MARKETING.equals(r.path("targetAgent").textValue())&&r.path("messageId").isTextual();
    }
    private static long positive(String x){try{long n=Long.parseLong(x);return Long.toString(n).equals(x)?n:-1;}catch(NumberFormatException e){return -1;}}
    private static boolean valid(String x){return x!=null&&x.matches("[a-f0-9]{64}");}
    private static String hash(JsonNode j){return AuthzCanonicalHash.bodyHash(j.toString().getBytes(StandardCharsets.UTF_8));}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
