package com.bkanent.interview.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.interview.StudioInterview;
import com.bkanent.common.rpc.StudioInterviewRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.interview.config.InterviewAuthorizationProperties;
import com.bkanent.interview.entity.InterviewSessionEntity;
import com.bkanent.interview.entity.InterviewCaseEntity;
import com.bkanent.interview.entity.InterviewQuestionEntity;
import com.bkanent.interview.mapper.*;
import com.bkanent.interview.security.InterviewAuthorizationScope;
import com.bkanent.interview.tool.InterviewTools;
import com.bkanent.interview.engine.Sanitizer;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.security.*;
import java.time.Instant;
import java.util.*;
import static com.bkanent.common.interview.StudioInterview.*;

/** 仅封装既有工具方法的同请求恢复和真源证明；普通访谈、人选、题目确认及票据规则原样保留。 */
public class StudioInterviewRpcProvider implements StudioInterviewRpcService {
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final InterviewTools tools;
    private final InterviewAuthorizationService permissions;
    private final InterviewSessionMapper sessions;
    private final InterviewCaseMapper cases;
    private final InterviewQuestionMapper questions;
    private final Map<String,PublicKey> authority,agentKeys;
    private final String keyId;
    private final PrivateKey signingKey;
    private final ObjectMapper json;

    @Autowired
    public StudioInterviewRpcProvider(JdbcTemplate db, PlatformTransactionManager manager, InterviewTools tools,
            InterviewAuthorizationService permissions,InterviewSessionMapper sessions,InterviewCaseMapper cases,
            InterviewQuestionMapper questions,ObjectMapper json,InterviewAuthorizationProperties auth,
            @Value("${interview.studio-v3.agent-key-id:agent-service-current}") String agentKeyId,
            @Value("${interview.studio-v3.agent-public-key:}") String agentPublicKey,
            @Value("${service.identity.key-id:interview-service-current}") String keyId,
            @Value("${service.identity.private-key-file:}") String privateKeyPath) {
        this(db,manager,tools,permissions,sessions,cases,questions,json,auth.verificationKeys(),
                Map.of(agentKeyId,ServiceIdentityCrypto.decodePublicKey(agentPublicKey)),keyId,
                ServiceIdentityCrypto.loadPrivateKey(Path.of(privateKeyPath)));
        if(!auth.isEnabled())throw new IllegalStateException("普通访谈受限入口必须启用原鉴权");
    }
    public StudioInterviewRpcProvider(JdbcTemplate db,PlatformTransactionManager manager,InterviewTools tools,
            InterviewAuthorizationService permissions,InterviewSessionMapper sessions,InterviewCaseMapper cases,
            InterviewQuestionMapper questions,ObjectMapper json,Map<String,PublicKey> authority,Map<String,PublicKey> agentKeys,
            String keyId,PrivateKey signingKey){
        this.db=db;this.transactions=new TransactionTemplate(manager);this.transactions.setTimeout(25);this.tools=tools;
        this.permissions=permissions;this.sessions=sessions;this.cases=cases;this.questions=questions;this.json=json;
        this.authority=Map.copyOf(authority);this.agentKeys=Map.copyOf(agentKeys);this.keyId=keyId;this.signingKey=signingKey;
        if(authority.isEmpty()||agentKeys.isEmpty()||authority.values().stream().anyMatch(agentKeys::containsValue))
            throw new IllegalArgumentException("访谈当前用户与服务签名信任必须隔离");
    }

    @Override public SelectionReply resolve(Selection request,AuthzResponse auth,Proof proof){
        verify(auth,proof,"resolve",request.digest(),readOperation(auth));
        try(var scope=InterviewAuthorizationScope.open(auth)){
            var s=ordinary(request.sessionId());permissions.requireRead(s.getId());
            if(request.expectedVersion()!=null&&request.expectedVersion()!=s.getVersion().longValue())throw conflict();
            var v=new Session(s.getId(),s.getCaseId(),s.getVersion(),s.getStatus());
            return new SelectionReply(v,reply(auth,proof,v.digest()));
        }
    }
    @Override public FactReply apply(Command request,AuthzResponse auth,Proof proof){
        verify(auth,proof,"apply",request.digest(),INITIATE);
        var c=auth.context();
        // 与标准 A2A 原运行的签名 actor/run/session/权限一致，入口原型或查询票不可触发治理写操作。
        if(!request.run().equals(c.runId())||!request.workSession().equals(c.sessionId()))throw deny();
        try(var scope=InterviewAuthorizationScope.open(auth)){
            Fact fact=transactions.execute(tx->{
                permissions.requireOperation(INITIATE);
                long actor=InterviewAuthorizationScope.requireActorId();
                // 先争用领域唯一原请求键，再创建原 case/session/题；未知网络结果不重新开台。
                db.update("""
                    INSERT INTO interview_studio_v3_receipt(command_key,actor_id,work_id,run_id,work_session_id,command_hash,action,expected_version)
                    VALUES (?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE command_key=command_key
                    """,request.key(),actor,request.work(),request.run(),request.workSession(),request.digest(),request.action().name(),request.expectedVersion());
                var row=lookup(request.lookup(),actor,true);
                if(row.get("session_id")!=null){
                    var existing=ordinary(number(row,"session_id"));
                    permissions.requireInitiator(existing.getId(),INITIATE);
                    var recovered=fact(row,existing);
                    verify(auth,proof,"apply",request.digest(),INITIATE);
                    return recovered;
                }
                InterviewSessionEntity original;int candidates=0;long version;
                if(request.action().opens()){
                    var s=request.spec();
                    if(Sanitizer.containsCredentialShape(s.objective())||Sanitizer.containsCredentialShape(s.role()))throw invalid();
                    // 原开台工具生成 DRAFT/创建人关系；原出题工具落真实候选题，绝不在这里确认题。
                    var opened=tools.openInterviewCase(s.scene(),s.role(),s.objective(),null,null,null,s.caseStatus(),s.minutes(),null);
                    long sid=idValue(opened.get("sessionId")),cid=idValue(opened.get("caseId"));
                    original=ordinary(sid);
                    if(original.getCaseId()!=cid||!"DRAFT".equals(original.getStatus())||original.getVersion()!=0)throw conflict();
                    var drafts=request.questions().stream().map(q->{
                        if(Sanitizer.containsCredentialShape(q.content())||Sanitizer.containsCredentialShape(q.focusLabel())
                                ||Sanitizer.containsCredentialShape(q.riskHint()))throw invalid();
                        var item=new LinkedHashMap<String,Object>();item.put("content",q.content());item.put("focusLabel",q.focusLabel());
                        item.put("riskHint",q.riskHint());item.put("core",q.core());return item;
                    }).toList();
                    String payload;
                    try{payload=json.writeValueAsString(drafts);}catch(Exception bad){throw invalid();}
                    var generated=tools.generateQuestionSet(cid,payload);
                    candidates=((Number)generated.get("candidateCount")).intValue();
                    if(candidates!=request.questions().size()||countCandidates(cid)<candidates)throw conflict();
                    version=original.getVersion();
                }else{
                    original=ordinary(request.target());
                    permissions.requireInitiator(original.getId(),INITIATE);
                    if(db.queryForList("SELECT id FROM interview_session WHERE id=? AND deleted=0 FOR UPDATE",Long.class,original.getId()).size()!=1)throw deny();
                    original=ordinary(request.target());
                    if(original.getVersion().longValue()!=request.expectedVersion())throw conflict();
                    // DRAFT 不绕过原本人确认。已确认的原题必须确实存在，才调用原启动工具。
                    if("QUESTIONS_CONFIRMED".equals(original.getStatus())){
                        if(countConfirmed(original.getCaseId())<1)throw conflict();
                        var started=tools.startInterviewSession(original.getId());
                        if(idValue(started.get("sessionId"))!=original.getId()||!"IN_PROGRESS".equals(started.get("status")))throw conflict();
                        original=ordinary(request.target());
                    }else if(!"DRAFT".equals(original.getStatus()))throw conflict();
                    version=original.getVersion();
                }
                permissions.requireInitiator(original.getId(),INITIATE);
                int updated=db.update("UPDATE interview_studio_v3_receipt SET case_id=?,session_id=?,fact_version=?,candidate_count=? WHERE command_key=? AND session_id IS NULL",
                    original.getCaseId(),original.getId(),version,candidates,request.key());
                if(updated!=1)throw conflict();
                // 授权期限内原事实和原请求指针同事务提交；无凭据、逐字稿或题目原文写入收件账。
                verify(auth,proof,"apply",request.digest(),INITIATE);
                return fact(lookup(request.lookup(),actor,true),original);
            });
            return new FactReply(fact,reply(auth,proof,fact.digest()));
        }
    }
    @Override public FactReply receipt(Lookup request,AuthzResponse auth,Proof proof){
        verify(auth,proof,"receipt",request.digest(),readOperation(auth));
        try(var scope=InterviewAuthorizationScope.open(auth)){
            var rows=db.queryForList("SELECT * FROM interview_studio_v3_receipt WHERE command_key=? AND actor_id=?",request.key(),InterviewAuthorizationScope.requireActorId());
            if(rows.isEmpty())return new FactReply(null,reply(auth,proof,"absent"));
            var row=lookup(request,InterviewAuthorizationScope.requireActorId(),false);
            if(row.get("session_id")==null)return new FactReply(null,reply(auth,proof,"absent"));
            var s=ordinary(number(row,"session_id"));permissions.requireRead(s.getId());
            var fact=fact(row,s);return new FactReply(fact,reply(auth,proof,fact.digest()));
        }
    }
    private Map<String,Object> lookup(Lookup request,long actor,boolean lock){
        var rows=db.queryForList("SELECT * FROM interview_studio_v3_receipt WHERE command_key=?"+(lock?" FOR UPDATE":""),request.key());
        if(rows.size()!=1)throw conflict();var row=rows.get(0);
        if(number(row,"actor_id")!=actor)throw deny();
        if(!request.work().equals(row.get("work_id"))||!request.run().equals(row.get("run_id"))
                ||!request.workSession().equals(row.get("work_session_id"))||!request.commandHash().equals(row.get("command_hash")))throw conflict();
        return row;
    }
    private Fact fact(Map<String,Object> row,InterviewSessionEntity s){
        if(number(row,"case_id")!=s.getCaseId()||number(row,"session_id")!=s.getId())throw conflict();
        long frozen=number(row,"fact_version");
        var action=Action.valueOf((String)row.get("action"));
        if(action.opens()){
            if(frozen!=0||number(row,"candidate_count")<=0||countCandidates(s.getCaseId())<number(row,"candidate_count"))throw conflict();
            if(action==Action.PREPARE)return new Fact(s.getId(),s.getCaseId(),frozen,Phase.PREPARED);
        }
        int afterStart=switch(s.getStatus()){
            case "IN_PROGRESS"->0;case "CLOSING_LOCKED"->1;case "COLLECT_PENDING"->2;case "ARCHIVED"->3;
            default->-1;
        };
        // 原状态机版本只在实际推进时增加。即使工作台稍后独立开台，已有 started_at 与后续合法状态可证明同一开始事实。
        if(afterStart>=0){
            long originalStartVersion=s.getVersion()-afterStart;
            if(s.getStartedAt()==null||originalStartVersion!=2||countConfirmed(s.getCaseId())<1)throw conflict();
            return new Fact(s.getId(),s.getCaseId(),originalStartVersion,Phase.STARTED);
        }
        if(s.getStartedAt()!=null||s.getVersion()<frozen||!("DRAFT".equals(s.getStatus())||"QUESTIONS_CONFIRMED".equals(s.getStatus())))throw conflict();
        return new Fact(s.getId(),s.getCaseId(),frozen,Phase.AWAITING_CONFIRMATION);
    }
    private InterviewSessionEntity ordinary(long id){
        // 当前本人关系由原授权服务检查；正式卖方与历史无绑定的二手场次不进入本普通适配。
        var s=sessions.selectById(id);
        if(s==null||s.getCaseId()==null||s.getVersion()==null||permissions.isOwnerTrade(id)||permissions.isLegacyUnboundOwnerTrade(id))throw deny();
        var c=cases.selectById(s.getCaseId());
        if(c==null||!Set.of("STORE_MANAGER","AGENT_DEAL","NEW_HOUSE_FIELD","COMMUNITY_EXPERT").contains(c.getScene()))throw deny();
        return s;
    }
    private long countCandidates(long cid){
        return questions.selectCount(new LambdaQueryWrapper<InterviewQuestionEntity>().eq(InterviewQuestionEntity::getCaseId,cid));
    }
    private long countConfirmed(long cid){
        return questions.selectCount(new LambdaQueryWrapper<InterviewQuestionEntity>().eq(InterviewQuestionEntity::getCaseId,cid).eq(InterviewQuestionEntity::getConfirmed,1));
    }
    private void verify(AuthzResponse auth,Proof proof,String operation,String digest,String permission){
        if(!permissions.isEnabled())throw deny();var now=Instant.now();verifyCurrent(auth,authority,now,permission);
        if(proof==null)throw deny();
        long deadline=AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness());
        if(proof.expires()>deadline)throw deny();
        StudioInterview.verify(proof,AGENT,INTERVIEW,operation,proof.id(),auth.context().actorId(),requestHash(operation,digest,auth),agentKeys,now);
    }
    private Proof reply(AuthzResponse authorization,Proof request,String digest){
        long now=Instant.now().getEpochSecond(),until=Math.min(request.expires(),AuthzDeadlines.effectiveDeadline(authorization.context(),authorization.snapshot(),authorization.freshness()));
        if(now>=until)throw new AuthzException(AuthzErrorCode.EXPIRED);
        return sign(INTERVIEW,AGENT,request.purpose()+"-reply",request.id(),request.actor(),replyHash(request,digest),now,until,keyId,signingKey);
    }
    private static long number(Map<String,Object> row,String key){return idValue(row.get(key));}
    private static long idValue(Object n){if(!(n instanceof Number v))throw conflict();return v.longValue();}
    private static AuthzException deny(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
