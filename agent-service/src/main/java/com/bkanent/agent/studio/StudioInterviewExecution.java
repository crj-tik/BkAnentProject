package com.bkanent.agent.studio;

import com.bkanent.agent.orchestration.SupervisorCapability;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.interview.StudioInterview;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import java.util.*;
import static com.bkanent.common.interview.StudioInterview.*;

/** 服务器冻结本轮目标清单；模型只产生候选题，不得替本人确认题、启动未确认题单或自报业务成功。 */
@Component
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.interview-enabled:false}")
public final class StudioInterviewExecution implements StudioConversationEvents.GoalSource {
    public static final String PREPARE="INTERVIEW_PREPARE",INITIATE="INTERVIEW_INITIATE",START="INTERVIEW_SESSION_START",CAPABILITY="local:studioInterviewGovernance";
    private final StudioRepository db;
    private final StudioJson json;
    private final StudioInterviewTransport transport;
    public StudioInterviewExecution(StudioRepository db,StudioJson json,StudioInterviewTransport transport){this.db=db;this.json=json;this.transport=transport;}
    public static boolean goal(String goal){return PREPARE.equals(goal)||INITIATE.equals(goal)||START.equals(goal);}
    static List<Spec> preparations(String text){
        if(text==null)return List.of();
        // 只接受用户直接肯定提出的可辨认场景/角色/目的，不从模型推断受访者、成交、权限或替用户确认。
        var match=java.util.regex.Pattern.compile("^(?:请(?:帮我)?|帮我|麻烦(?:帮我)?)?(?:准备|发起)(?:一次|几场|多场)?(?:普通)?访谈[：:]([\\s\\S]+)$").matcher(text.strip());
        if(!match.matches())return List.of();
        var result=new ArrayList<Spec>();var distinct=new HashSet<String>();
        try{
            for(String line:match.group(1).split("[；;\\n]",-1)){
                var fields=line.strip().split("[|｜]",-1);
                if(fields.length<3||fields.length>5||result.size()>=8)return List.of();
                String scene=switch(fields[0].strip()){
                    case "门店经营","门店经理","STORE_MANAGER"->"STORE_MANAGER";
                    case "经纪人复盘","经纪人成交","AGENT_DEAL"->"AGENT_DEAL";
                    case "新房一线","新房案场","NEW_HOUSE_FIELD"->"NEW_HOUSE_FIELD";
                    case "社区专家","COMMUNITY_EXPERT"->"COMMUNITY_EXPERT";
                    default->throw new IllegalArgumentException();
                };
                String role=fields[1].strip();
                if("NEW_HOUSE_FIELD".equals(scene))role=switch(role){
                    case "营销总","MARKETING_DIRECTOR"->"MARKETING_DIRECTOR";case "案场OP","FIELD_OP"->"FIELD_OP";
                    case "置业顾问","CONSULTANT"->"CONSULTANT";case "客户","CUSTOMER"->"CUSTOMER";
                    default->throw new IllegalArgumentException();
                };
                String status=fields.length>=4?fields[3].strip():"active";
                int minutes=fields.length==5?Integer.parseInt(fields[4].strip()):30;
                var spec=new Spec(scene,role,fields[2].strip(),status,minutes);
                if(!distinct.add(spec.digest()))return List.of();result.add(spec);
            }
            return List.copyOf(result);
        }catch(RuntimeException invalid){return List.of();}
    }
    static boolean initiateInstruction(String text){return text!=null&&text.strip().matches("(?:请(?:帮我)?|帮我|麻烦(?:帮我)?)?发起(?:一次|几场|多场)?(?:普通)?访谈[：:][\\s\\S]+");}
    static boolean startInstruction(String text){
        if(text==null)return false;
        return text.strip().matches("(?:请(?:帮我)?|帮我|麻烦(?:帮我)?)?(?:启动|开始)(?:这场|这些|已选的?|所选的?|选中的?|这几场)?(?:普通)?访谈[。！!]?");
    }
    public static boolean eligible(String goal,String text,List<Map<String,Object>> resolved,List<Map<String,Object>> explicit){
        if(PREPARE.equals(goal)||INITIATE.equals(goal))return resolved.isEmpty()&&explicit.isEmpty()&&!preparations(text).isEmpty()&&INITIATE.equals(goal)==initiateInstruction(text);
        if(!START.equals(goal)||!startInstruction(text)||resolved.isEmpty()||resolved.size()>8||resolved.size()!=explicit.size())return false;
        for(int i=0;i<resolved.size();i++){
            var r=resolved.get(i);var e=explicit.get(i);
            if(!"interviewSession".equals(r.get("type"))||!"interview-governance".equals(r.get("sourceSystem"))
                ||!Set.of("DRAFT","QUESTIONS_CONFIRMED").contains(r.get("interviewStatus"))
                ||!"INTERVIEW_SESSION".equals(e.get("type"))||!Objects.equals(e.get("id"),r.get("id"))
                ||!String.valueOf(r.get("id")).matches("[1-9][0-9]{0,18}"))return false;
            // 原 API 的版本若有显式提交必须匹配；若工作台旧 DTO 尚未给版本则以本次受权真源读取的版本冻结。
            if(!String.valueOf(r.get("sourceRevision")).matches("row:[0-9]{1,18}")
                ||e.get("version")!=null&&(! (e.get("version") instanceof Number)||!r.get("sourceRevision").equals("row:"+e.get("version"))))return false;
        }
        return true;
    }
    public void requireAllowed(String owner){transport.requireAllowed(owner);}
    public void register(String owner,String cid,String rid,Map<String,Object> accepted,String goal,String text,List<Map<String,Object>> refs){
        String work=json.required(accepted.get("workId"),"工作编号",64),run=json.required(accepted.get("runId"),"运行编号",128);
        String session=json.text(db.work(owner,work,false).get("session_id"));
        if(PREPARE.equals(goal)||INITIATE.equals(goal)){
            var specs=preparations(text);
            if(specs.isEmpty())throw StudioException.invalid("普通访谈准备目标尚未明确");
            for(int i=0;i<specs.size();i++)insert(owner,cid,rid,work,run,session,i,INITIATE.equals(goal)?Action.PREPARE_START:Action.PREPARE,null,null,specs.get(i));
        }else if(START.equals(goal)){
            for(int i=0;i<refs.size();i++){var ref=refs.get(i);insert(owner,cid,rid,work,run,session,i,Action.START,
                Long.parseLong(json.text(ref.get("id"))),Long.parseLong(json.text(ref.get("sourceRevision")).substring(4)),null);}
        }else throw StudioException.invalid("普通访谈目标无效");
    }
    private void insert(String owner,String cid,String rid,String work,String run,String session,int ordinal,Action action,Long target,Long expected,Spec spec){
        String key="v3-interview-"+json.hash(List.of(owner,work,run,ordinal));
        var cmd=action==Action.START?new Command(key,work,run,session,action,target,expected,null,List.of()):null;
        db.update("""
            INSERT INTO studio_v3_interview_goal(owner_id,conversation_id,request_id,work_id,run_id,session_id,target_no,action,command_key,target_id,expected_version,spec_json,command_hash)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""",owner,cid,rid,work,run,session,ordinal,action.name(),key,target,expected,
            spec==null?null:json.write(specMap(spec)),cmd==null?null:cmd.digest());
    }
    public record Anchor(String owner,String conversation,String work,String run,String session,int ordinal,Action action,String key,Long target,
                         Long expected,Spec spec,String commandHash){}
    private List<Anchor> find(String owner,String work,String run,String session){
        var rows=db.queryForList("""
            SELECT g.* FROM studio_v3_interview_goal g JOIN studio_v3_work_link l ON g.owner_id=l.owner_id AND g.work_id=l.work_id AND g.conversation_id=l.conversation_id
            JOIN studio_work w ON w.owner_id=g.owner_id AND w.work_id=g.work_id AND w.session_id=g.session_id
            JOIN studio_run r ON r.owner_id=g.owner_id AND r.work_id=g.work_id AND r.run_id=g.run_id
            WHERE g.owner_id=? AND g.work_id=? AND g.run_id=? AND g.session_id=? ORDER BY g.target_no""",owner,work,run,session);
        var out=new ArrayList<Anchor>();for(var x:rows){
            var action=Action.valueOf(json.text(x.get("action")));int n=Math.toIntExact(json.number(x.get("target_no")));
            if(n!=out.size())throw StudioException.unavailable("原访谈目标清单不连续");
            out.add(new Anchor(owner,json.text(x.get("conversation_id")),work,run,session,n,action,json.text(x.get("command_key")),
                x.get("target_id")==null?null:json.number(x.get("target_id")),x.get("expected_version")==null?null:json.number(x.get("expected_version")),
                x.get("spec_json")==null?null:spec(json.read(json.text(x.get("spec_json")))),(String)x.get("command_hash")));
        }return List.copyOf(out);
    }
    private List<Anchor> actual(ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return List.of();
        return find(state.userId,work,state.runId,state.sessionId);
    }
    public boolean admitted(ToolLoopState state){return !actual(state).isEmpty();}
    public SupervisorCapability capability(ToolLoopState state){
        var targets=actual(state);if(targets.isEmpty())return null;
        boolean prepare=targets.get(0).action().opens();
        String schema=prepare?"""
            {"type":"object","additionalProperties":false,"required":["drafts"],"properties":{"drafts":{"type":"array","minItems":1,"maxItems":8,"items":{"type":"object","additionalProperties":false,"required":["target","questions"],"properties":{"target":{"type":"integer","minimum":1,"maximum":8},"questions":{"type":"array","minItems":1,"maxItems":12,"items":{"type":"object","additionalProperties":false,"required":["content","focusLabel","core"],"properties":{"content":{"type":"string","maxLength":600},"focusLabel":{"type":"string","maxLength":64},"riskHint":{"type":"string","maxLength":200},"core":{"type":"boolean"}}}}}}}}}
            """:"{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";
        String details=prepare?String.join("；",targets.stream().map(a->"第"+(a.ordinal()+1)+"项："+a.spec().scene()+"、"+a.spec().role()+"、用户明确目标："+a.spec().objective()).toList()):"仅已选场次，无需参数。";
        var definition=ToolDefinition.builder().name("governSelectedOrdinaryInterviews")
            .description(prepare?"按冻结的普通访谈场景逐项开原 DRAFT 并创建候选题，不得确认题、启动或签发票据。只填写每项目编号和候选题。"+details
                    :"启动已选的原普通访谈场次，仅允许原本人已确认题目的场次实际启动；未确认返回待处理。不涉及正式卖方。"+details)
            .inputSchema(schema).build();
        return new SupervisorCapability(CAPABILITY,"studio-scoped","interview-service","1",new ToolCallback(){
            public ToolDefinition getToolDefinition(){return definition;}
            public String call(String input){throw StudioException.unavailable("须通过原访谈执行节点");}
            public String call(String input,ToolContext c){
                var first=targets.get(0);
                if(c==null||!first.owner().equals(c.getContext().get("userId"))||!first.run().equals(c.getContext().get("runId"))
                        ||!first.session().equals(c.getContext().get("sessionId")))throw StudioException.invalid("本次原访谈执行上下文无效");
                var payload=json.read(input);
                Map<Integer,List<Question>> draftSets=prepare?draftSets(payload,targets.size()):Map.of();
                if(!prepare&&(!payload.isEmpty()||input==null||!input.matches("\\s*\\{\\s*\\}\\s*")))throw StudioException.invalid("启动仅接受原已选场次，无参数");
                var live=find(first.owner(),first.work(),first.run(),first.session());
                if(live.size()!=targets.size())throw StudioException.unavailable("原访谈目标清单已变化");
                int verified=0,pending=0,unknown=0;
                for(int i=0;i<live.size();i++){
                    Anchor a=live.get(i);if(!a.key().equals(targets.get(i).key()))throw StudioException.unavailable("原访谈目标已变化");
                    var drafts=prepare?draftSets.get(i):List.<Question>of();
                    var cmd=new Command(a.key(),a.work(),a.run(),a.session(),a.action(),a.target(),a.expected(),a.spec(),drafts);
                    // 第一次模型出题后持久冻结摘要；不确定结果时同键同参数重放，不追加候选题。
                    a=freeze(a,cmd);
                    try{
                        Fact f=transport.apply(a,cmd);
                        if(f.phase()==Phase.AWAITING_CONFIRMATION)pending++;else verified++;
                    }catch(StudioException failure){
                        if(failure.status().value()==401||failure.status().value()==403)throw failure;
                        // 非授权类未核实或冲突的目标保留为空；独立其他对象仍可验，绝不把未知伪装成原失败回执。
                        unknown++;
                    }
                }
                return json.write(Map.of("verified",verified,"awaitingOriginalConfirmation",pending,"unverified",unknown,
                        "meaning",prepare?"仅真实开台和候选题准备；不代表已开始。":"仅以原启动事实为准，待确认不能按成功计。"));
            }
        });
    }
    private Anchor freeze(Anchor a,Command cmd){
        if(a.commandHash()==null){
            db.update("UPDATE studio_v3_interview_goal SET command_hash=? WHERE owner_id=? AND work_id=? AND run_id=? AND target_no=? AND command_hash IS NULL",
                cmd.digest(),a.owner(),a.work(),a.run(),a.ordinal());
        }
        var locked=find(a.owner(),a.work(),a.run(),a.session()).get(a.ordinal());
        if(!cmd.digest().equals(locked.commandHash()))throw StudioException.conflict("COMMAND_CONFLICT","同一原访谈请求不得替换已冻结的候选题");
        return locked;
    }
    private Map<Integer,List<Question>> draftSets(Map<String,Object> payload,int count){
        if(!payload.keySet().equals(Set.of("drafts"))||!(payload.get("drafts") instanceof List<?> rows)||rows.size()!=count)throw StudioException.invalid("候选题必须逐个覆盖原访谈目标");
        var out=new HashMap<Integer,List<Question>>();
        try{for(var raw:rows){
            var item=json.object(raw);
            if(!item.keySet().equals(Set.of("target","questions"))||!(item.get("target") instanceof Number))throw new IllegalArgumentException();
            int n=Math.toIntExact(json.number(item.get("target")))-1;
            if(n<0||n>=count||!(item.get("questions") instanceof List<?> entries)||entries.isEmpty()||entries.size()>12)throw new IllegalArgumentException();
            var qs=new ArrayList<Question>();
            for(Object q:entries){var fields=json.object(q);
                if(!Set.of("content","focusLabel","riskHint","core").containsAll(fields.keySet())||!(fields.get("core") instanceof Boolean core))throw new IllegalArgumentException();
                qs.add(new Question(json.required(fields.get("content"),"题目",600),json.required(fields.get("focusLabel"),"题目重点",64),
                      fields.get("riskHint")==null?null:json.required(fields.get("riskHint"),"风险",200),core));}
            if(out.put(n,List.copyOf(qs))!=null)throw new IllegalArgumentException();
        }}catch(RuntimeException bad){throw StudioException.invalid("候选题与原访谈目标不符");}
        return out;
    }
    public String completion(ToolLoopState state){
        var targets=actual(state);if(targets.isEmpty())return null;
        boolean prepare=targets.get(0).action()==Action.PREPARE;
        try{
            for(var a:targets){var f=transport.read(a);if(f==null||f.phase()!=(prepare?Phase.PREPARED:Phase.STARTED))return null;}
            return prepare?"原普通访谈场次及候选题均已准备。请进入原场次人工逐项确认，未开台开始访谈。":"已核实所选普通访谈全部达到原启动事实；后续访谈进度以原场次为准。";
        }catch(StudioException|AuthzException denied){return null;}
    }
    public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var targets=find(owner,run.workId(),run.runId(),run.sessionId());if(targets.isEmpty())return List.of();
        var outcomes=new ArrayList<StudioConversationEvents.Outcome>();var refs=new HashSet<String>();long revision=1;
        Action action=targets.get(0).action();boolean prepare=action==Action.PREPARE;boolean opens=action.opens();int known=0,passed=0;
        for(var a:targets){
            Fact f;
            try{f=transport.read(a);}catch(StudioException denied){if(denied.status().value()==401||denied.status().value()==403||denied.status().value()==404)return List.of();throw denied;}
            catch(AuthzException denied){return List.of();}
            String type=opens?"INTERVIEW_TARGET":"INTERVIEW_SESSION",id=opens?a.key():Long.toString(a.target());
            refs.add(type+":"+id);String status="PENDING",summary="等待核实原访谈回执";StudioConversationEvents.BusinessRef receipt=null;
            if(f!=null){
                known++;receipt=new StudioConversationEvents.BusinessRef("INTERVIEW_SESSION",Long.toString(f.sessionId()),f.originalVersion());
                if(f.phase()==Phase.PREPARED||f.phase()==Phase.STARTED){status="SUCCEEDED";passed++;summary=prepare?"原场次已建立，候选题待本人确认；未宣告启动。":"原场次实际已启动。";}
                else summary="原场次待本人确认题目及实际启动。";
            }
            outcomes.add(new StudioConversationEvents.Outcome(type,id,opens?null:a.expected(),status,opens?"第"+(a.ordinal()+1)+"场（"+sceneLabel(a.spec().scene())+"）："+summary:summary,receipt));
        }
        if(known==0)return List.of(); // 模型自身文本或全未知调用不生成业务完成通知。
        revision+=known+passed; // 每个原对象只能从未知→待确认→成功，稳定回执不增加版本。
        return List.of(new StudioConversationEvents.Goal(prepare?"interview.prepare":opens?"interview.initiate":"interview.start",revision,Set.copyOf(refs),List.copyOf(outcomes),
            prepare?"普通访谈原准备结果；是否启动以原场次为准。":"普通访谈逐场原启动结果。"));
    }
    private static String sceneLabel(String value){return switch(value){case "STORE_MANAGER"->"门店经营";case "AGENT_DEAL"->"经纪人复盘";case "NEW_HOUSE_FIELD"->"新房一线";case "COMMUNITY_EXPERT"->"社区专家";default->"普通访谈";};}
    private static Map<String,Object> specMap(Spec s){return Map.of("scene",s.scene(),"role",s.role(),"objective",s.objective(),"status",s.caseStatus(),"minutes",s.minutes());}
    private Spec spec(Map<String,Object> m){return new Spec(json.text(m.get("scene")),json.text(m.get("role")),json.text(m.get("objective")),json.text(m.get("status")),Math.toIntExact(json.number(m.get("minutes"))));}
}
