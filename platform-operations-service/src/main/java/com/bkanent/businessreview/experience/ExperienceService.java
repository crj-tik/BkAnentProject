package com.bkanent.businessreview.experience;

import static com.bkanent.businessreview.experience.ExperienceModel.*;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/** 经营经验独立事实账；跨域来源边界不存在时完全拒绝，不以用户自填证据替代。 */
@Service
@ConditionalOnProperty(prefix="platform-operations.experience",name="enabled",havingValue="true")
public class ExperienceService {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Supplier<ExperienceSourcePort> source;
    private final Clock clock;

    @Autowired
    public ExperienceService(JdbcTemplate db,ObjectMapper json,PlatformTransactionManager tm,ObjectProvider<ExperienceSourcePort> source){
        this(db,json,tm,source::getIfAvailable,Clock.systemUTC());
    }
    ExperienceService(JdbcTemplate db,ObjectMapper json,PlatformTransactionManager tm,Supplier<ExperienceSourcePort> source,Clock clock){
        this.db=db;this.json=json;this.tx=new TransactionTemplate(tm);this.source=source;this.clock=clock;
    }
    private ExperienceSourcePort port(){
        var p=source.get();if(p==null)throw unavailable();return p;
    }
    private long now(){return clock.millis();}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static String uuid(String text){try{if(!UUID.fromString(text).toString().equals(text))throw invalid();return text;}catch(RuntimeException bad){throw invalid();}}
    private static String opaque(String ref,int max){if(ref==null||ref.length()>max||!ref.matches("[A-Za-z0-9._:-]+"))throw invalid();return ref;}
    private static String digest(String ref){if(ref==null||!ref.matches("[a-f0-9]{64}"))throw invalid();return ref;}
    private static String text(String value,int max,boolean optional){
        if(value==null&&optional)return null;if(value==null||value.isBlank()||value.length()>max)throw invalid();return value;
    }
    private static List<String> fields(List<String> values){
        if(values==null||values.size()>20)throw invalid();return values.stream().map(v->text(v,1000,false)).toList();
    }
    private static Actor actor(Actor a){if(a==null||a.company()<=0||a.user()<=0)throw invalid();return a;}
    private static Actor principal(String operation){
        AuthzRequestScope.requireOperation(operation);
        Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if(company==null||company<=0)throw denied();return actor(new Actor(company,AuthzRequestScope.actorId()));
    }
    private String hash(Object... values){return AuthzCanonicalHash.bodyHash(write(Arrays.asList(values)).getBytes(StandardCharsets.UTF_8));}
    private String write(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw unavailable();}}
    private <T>T read(String value,Class<T> type){try{return json.readValue(value,type);}catch(Exception e){throw unavailable();}}
    private <T>T inTx(Supplier<T> body){
        try{return tx.execute(st->body.get());}
        catch(org.springframework.dao.DuplicateKeyException concurrent){throw conflict();}
    }
    private static <T>T one(List<T> rows){if(rows.size()!=1)throw conflict();return rows.get(0);}
    private static <T>T optional(List<T> rows){if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);}
    private void changed(int count){if(count!=1)throw conflict();}
    private <T>T checked(Lease<T> lease){
        if(lease==null||lease.state()==null)throw unavailable();
        if(lease.state()==SourceState.WITHDRAWN||lease.state()==SourceState.FORBIDDEN)throw denied();
        if(lease.state()!=SourceState.AVAILABLE)throw unavailable();
        fresh(lease);if(lease.value()==null)throw unavailable();return lease.value();
    }
    private void fresh(Lease<?> lease){if(lease==null||lease.expiresAtMs()<=now())throw new AuthzException(AuthzErrorCode.EXPIRED);}
    private Lease<Boolean> use(UseRequest request){
        var lease=port().current(request);
        if(!Boolean.TRUE.equals(checked(lease)))throw denied();return lease;
    }
    private Lease<Boolean> readable(UseRequest request){
        var lease=port().current(request);
        if(lease!=null&&(lease.state()==SourceState.WITHDRAWN||lease.state()==SourceState.FORBIDDEN))return null;
        return Boolean.TRUE.equals(checked(lease))?lease:null;
    }
    private static String id(){return UUID.randomUUID().toString();}

    private record Theme(String id,long company,long latest,Long published){}
    private Theme theme(String id,boolean lock){
        return optional(db.query("SELECT theme_id,company_id,latest_revision,published_revision FROM business_experience_theme WHERE theme_id=?"+(lock?" FOR UPDATE":""),
                (r,n)->new Theme(r.getString(1),r.getLong(2),r.getLong(3),r.getObject(4,Long.class)),id));
    }
    private record Revision(String theme,long version,String sourceKey,String sourceRef,String sourceVersion,String sourceDigest,
                            String candidateHash,PublicContent content,Availability state){
        ThemeView view(){return new ThemeView(theme,version,content);}
    }
    private static final String REVISION="SELECT theme_id,revision_no,source_key,source_ref,source_version,source_digest,candidate_hash,content_json,availability FROM business_experience_revision";
    private Revision revisionRow(java.sql.ResultSet r,int n)throws java.sql.SQLException{
        return new Revision(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),
                read(r.getString(8),PublicContent.class),Availability.valueOf(r.getString(9)));
    }
    private Revision revision(String theme,long version,boolean lock){
        var r=optional(db.query(REVISION+" WHERE theme_id=? AND revision_no=?"+(lock?" FOR UPDATE":""),this::revisionRow,theme,version));
        if(r==null)throw denied();return r;
    }
    private static PublicContent publicContent(PublicContent p){
        if(p==null)throw invalid();
        return new PublicContent(text(p.title(),180,false),text(p.practice(),1800,false),fields(p.applicable()),fields(p.prerequisites()),fields(p.contrary()),fields(p.limitations()));
    }
    /**
     * 只收实际已核验、去识别的版本成果。来源签名的完整性由来源端口负责，不接收调用方自行填写的候选。
     * 新证据追加修订；严重风险期间的新候选待人工确认，不能自动换版解禁。
     */
    public CandidateReceipt ingestCandidate(String receipt){
        opaque(receipt,160);var admitted=port().candidate(receipt);var c=checked(admitted);
        if(c.company()<=0||!c.deidentified())throw denied();
        opaque(c.stableTheme(),160);opaque(c.sourceRef(),160);opaque(c.sourceVersion(),80);digest(c.sourceDigest());
        var publicPart=publicContent(c.content());
        String stable=hash(c.company(),c.stableTheme()),key=hash(c.company(),c.sourceRef(),c.sourceVersion(),"EXPERIENCE_ANALYSIS"),
                payload=hash(c.company(),stable,key,c.sourceDigest(),publicPart);
        return inTx(()->{
            fresh(admitted);
            db.update("INSERT INTO business_experience_theme(theme_id,company_id,stable_key,latest_revision,created_ms) VALUES(?,?,?,0,?) ON DUPLICATE KEY UPDATE theme_id=theme_id",id(),c.company(),stable,now());
            String themeId=one(db.queryForList("SELECT theme_id FROM business_experience_theme WHERE company_id=? AND stable_key=? FOR UPDATE",String.class,c.company(),stable));
            var t=theme(themeId,true);
            var old=optional(db.query(REVISION+" WHERE source_key=?",this::revisionRow,key));
            if(old!=null){if(!old.theme().equals(themeId)||!old.candidateHash().equals(payload))throw conflict();return new CandidateReceipt(old.theme(),old.version(),old.state());}
            Availability state=Availability.ACTIVE;
            if(t.latest()>0&&revision(t.id(),t.latest(),true).state()!=Availability.ACTIVE)state=Availability.PENDING_REVIEW;
            if(t.published()!=null&&revision(t.id(),t.published(),true).state()!=Availability.ACTIVE)state=Availability.PENDING_REVIEW;
            long next=Math.addExact(t.latest(),1);
            changed(db.update("""
                INSERT INTO business_experience_revision(theme_id,revision_no,source_key,source_ref,source_version,source_digest,candidate_hash,content_json,availability,created_ms)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """,themeId,next,key,c.sourceRef(),c.sourceVersion(),c.sourceDigest(),payload,write(publicPart),state.name(),now()));
            changed(db.update("UPDATE business_experience_theme SET latest_revision=?,published_revision=? WHERE theme_id=? AND latest_revision=?",
                    next,state==Availability.ACTIVE?Long.valueOf(next):t.published(),themeId,t.latest()));
            fresh(admitted);return new CandidateReceipt(themeId,next,state);
        });
    }
    public ThemePage search(String query,String before,int limit){return searchFor(principal(READ),null,query,before,limit);}
    /** 经受权真实业务上下文选取建议；本次业务最新的负反馈不再主动推荐同主题。 */
    public ThemePage advice(String receipt,String query,String before,int limit){
        var admitted=port().adviceContext(opaque(receipt,160));var ctx=checked(admitted);
        actor(ctx.actor());opaque(ctx.sessionRef(),160);opaque(ctx.businessRef(),160);
        var result=searchFor(ctx.actor(),ctx,query,before,limit);fresh(admitted);return result;
    }
    private ThemePage searchFor(Actor user,Context ctx,String query,String before,int limit){
        port();if(limit<1||limit>50)throw invalid();
        String q=query==null?"":query.strip();if(q.length()>100)throw invalid();
        if(before!=null)uuid(before);
        // 分页总数只属于已验证脱密投影；不返回不可用历史或证据反查字段。
        var params=new ArrayList<Object>(List.of(user.company()));
        String where=" AND t.published_revision=r.revision_no AND r.availability='ACTIVE'";
        if(before!=null){where+=" AND r.theme_id>?";params.add(before);}
        if(!q.isEmpty()){where+=" AND LOWER(r.content_json) LIKE ? ESCAPE '!'";params.add("%"+q.toLowerCase(Locale.ROOT).replace("!","!!").replace("%","!%").replace("_","!_")+"%");}
        params.add(limit+1);
        var rows=db.query("""
             SELECT r.theme_id,r.revision_no,r.source_key,r.source_ref,r.source_version,r.source_digest,r.candidate_hash,r.content_json,r.availability
             FROM business_experience_revision r JOIN business_experience_theme t ON t.theme_id=r.theme_id
             WHERE t.company_id=?
            """+where+" ORDER BY r.theme_id LIMIT ?",this::revisionRow,params.toArray());
        var items=new ArrayList<ThemeView>();var leases=new ArrayList<Lease<Boolean>>();
        for(var r:rows.subList(0,Math.min(limit,rows.size()))){
            Use purpose=ctx==null?Use.SHARED_READ:Use.ADVICE_READ;
            if(ctx!=null&&notUseful(ctx,r.theme()))continue;
            var admitted=readable(new UseRequest(purpose,user,r.sourceRef(),r.version(),ctx==null?null:ctx.sessionRef(),ctx==null?null:ctx.businessRef(),List.of(r.sourceVersion(),r.sourceDigest())));
            if(admitted==null)continue;
            // 跨域核源后再检查精确当前修订，严重暂停/新源并发不能泄漏旧修订。
            var current=theme(r.theme(),false);
            if(current==null||!Objects.equals(current.published(),r.version())||revision(r.theme(),r.version(),false).state()!=Availability.ACTIVE)continue;
            items.add(r.view());leases.add(admitted);
        }
        leases.forEach(this::fresh);
        return new ThemePage(List.copyOf(items),rows.size()>limit?rows.get(limit-1).theme():null);
    }
    private boolean notUseful(Context ctx,String theme){
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM business_experience_delivery d JOIN business_experience_window w ON w.window_id=d.window_id
            JOIN business_experience_session s ON s.session_key=w.session_key JOIN business_experience_feedback f ON f.delivery_id=d.delivery_id
            WHERE s.company_id=? AND s.actor_id=? AND w.business_ref=? AND d.theme_id=?
             AND f.choice_code='NOT_USEFUL' AND f.revision_no=(SELECT MAX(g.revision_no) FROM business_experience_feedback g WHERE g.delivery_id=d.delivery_id))
            """,Boolean.class,ctx.actor().company(),ctx.actor().user(),ctx.businessRef(),theme));
    }

    private record Session(String key,Actor actor,String ref,long sequence){}
    private Session session(Actor actor,String ref,boolean lock){
        String key=hash(actor.company(),actor.user(),ref);
        if(lock)db.update("INSERT INTO business_experience_session(session_key,company_id,actor_id,session_ref,last_sequence) VALUES(?,?,?,?,0) ON DUPLICATE KEY UPDATE session_key=session_key",key,actor.company(),actor.user(),ref);
        var s=optional(db.query("SELECT session_key,company_id,actor_id,session_ref,last_sequence FROM business_experience_session WHERE session_key=?"+(lock?" FOR UPDATE":""),
                (r,n)->new Session(r.getString(1),new Actor(r.getLong(2),r.getLong(3)),r.getString(4),r.getLong(5)),key));
        if(s==null||!s.actor().equals(actor)||!s.ref().equals(ref))throw denied();return s;
    }
    private record Window(String id,String key,String business,int target,int observed,boolean extended,String state){}
    private static final String WINDOW="SELECT window_id,session_key,business_ref,target_rounds,observed_rounds,extended_flag,state FROM business_experience_window";
    private static Window windowRow(java.sql.ResultSet r,int n)throws java.sql.SQLException{
        return new Window(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),r.getInt(5),r.getInt(6)==1,r.getString(7));
    }
    private Window window(String id){var w=optional(db.query(WINDOW+" WHERE window_id=?",ExperienceService::windowRow,id));if(w==null)throw denied();return w;}
    private Window active(Session s,String business){
        return optional(db.query(WINDOW+" WHERE session_key=? AND business_ref=? AND active_slot=1 FOR UPDATE",ExperienceService::windowRow,s.key(),business));
    }
    private Window open(Session s,String business){
        String id=id();changed(db.update("""
            INSERT INTO business_experience_window(window_id,session_key,business_ref,active_slot,target_rounds,observed_rounds,extended_flag,state,opened_ms)
            VALUES(?,?,?,1,3,0,0,'OPEN',?)
            """,id,s.key(),business,now()));return window(id);
    }
    private void insufficient(Window w,String reason){
        if(w==null)return;
        if(w.observed()>=w.target())throw conflict();
        changed(db.update("UPDATE business_experience_window SET state='INSUFFICIENT_SAMPLE',active_slot=NULL,end_reason=?,sealed_ms=? WHERE window_id=? AND state='OPEN'",
                reason,now(),w.id()));
    }
    /**
     * 仅接收实际已收用户轮次及最终交付回执（含全部逐条建议），拒绝旧或乱序的新事件。
     * 同用户/会话的持久序号推进，源端应按真实接收顺序可重放；不同会话不累计。
     */
    public TurnReceipt completedTurn(String receipt){
        var admitted=port().completedTurn(opaque(receipt,160));var t=checked(admitted);
        actor(t.actor());opaque(t.sessionRef(),160);opaque(t.businessRef(),160);opaque(t.messageRef(),160);
        if(t.sourceSequence()<=0||t.kind()==null||t.advice()==null||t.advice().size()>20)throw invalid();
        if(t.switchFrom()!=null){opaque(t.switchFrom(),160);if(t.businessRef().equals(t.switchFrom()))throw invalid();}
        if(!t.advice().isEmpty())opaque(t.replyRef(),160);
        if(t.kind()==TurnKind.END&&(!t.advice().isEmpty()||t.switchFrom()!=null))throw invalid();
        var seen=new HashSet<String>();
        for(var a:t.advice()){if(a==null||a.revision()<=0||!seen.add(opaque(a.adviceRef(),160)))throw invalid();uuid(a.themeId());digest(a.sourceDigest());}
        return inTx(()->{
            fresh(admitted);var s=session(t.actor(),t.sessionRef(),true);
            String event=hash(s.key(),t.messageRef()),body=hash(t);
            var prior=optional(db.query("SELECT event_hash,receipt_json FROM business_experience_turn WHERE event_key=?",
                    (r,n)->Map.entry(r.getString(1),r.getString(2)),event));
            if(prior!=null){if(!prior.getKey().equals(body))throw conflict();return read(prior.getValue(),TurnReceipt.class);}
            if(s.sequence()!=0&&t.sourceSequence()!=Math.addExact(s.sequence(),1))throw conflict();
            var openBusiness=db.queryForList("SELECT business_ref FROM business_experience_window WHERE session_key=? AND active_slot=1",String.class,s.key());
            if(openBusiness.size()>1)throw conflict();
            if(!openBusiness.isEmpty()&&!openBusiness.get(0).equals(t.businessRef())&&!Objects.equals(t.switchFrom(),openBusiness.get(0)))throw conflict();
            if(t.switchFrom()!=null)insufficient(active(s,t.switchFrom()),"BUSINESS_SWITCH");
            Window w=active(s,t.businessRef());
            boolean existed=w!=null;
            var delivered=new ArrayList<DeliveryView>();
            String job=null;
            if(t.kind()==TurnKind.END){
                insufficient(w,"EXPLICIT_END");if(w!=null)w=window(w.id());
            }else{
                if(w==null&&!t.advice().isEmpty())w=open(s,t.businessRef());
                if(w!=null){
                    // 多主题按稳定键先锁，避免两次不同会话交叉锁定相同主题。
                    for(String themeId:t.advice().stream().map(Advice::themeId).distinct().sorted().toList())theme(themeId,true);
                    int deliveredRound=existed&&t.kind()==TurnKind.QUESTION?w.observed()+1:w.observed();
                    for(int i=0;i<t.advice().size();i++)delivered.add(deliver(t,w,t.advice().get(i),i+1,deliveredRound));
                    if(existed&&t.kind()==TurnKind.QUESTION){
                        int target=w.target(),observed=w.observed()+1;
                        if(!delivered.isEmpty()&&!w.extended())target=4;
                        changed(db.update("INSERT INTO business_experience_question(window_id,ordinal_no,event_key,message_ref) VALUES(?,?,?,?)",
                                w.id(),observed,event,t.messageRef()));
                        changed(db.update("UPDATE business_experience_window SET target_rounds=?,observed_rounds=?,extended_flag=? WHERE window_id=? AND observed_rounds=? AND state='OPEN'",
                                target,observed,target-3,w.id(),w.observed()));
                        if(observed==target){
                            changed(db.update("UPDATE business_experience_window SET state='SEALED',active_slot=NULL,sealed_ms=? WHERE window_id=? AND state='OPEN'",now(),w.id()));
                            job=id();changed(db.update("INSERT INTO business_experience_analysis_job(job_id,window_id,state,queued_ms,attempt_no) VALUES(?,?,'QUEUED',?,0)",job,w.id(),now()));
                        }
                    }
                    w=window(w.id());
                }
            }
            var result=new TurnReceipt(w==null?null:w.id(),w==null?"NO_WINDOW":w.state(),w==null?0:w.observed(),w==null?0:w.target(),List.copyOf(delivered),job);
            changed(db.update("INSERT INTO business_experience_turn(event_key,session_key,message_ref,event_hash,receipt_json,recorded_ms) VALUES(?,?,?,?,?,?)",
                    event,s.key(),t.messageRef(),body,write(result),now()));
            changed(db.update("UPDATE business_experience_session SET last_sequence=? WHERE session_key=? AND last_sequence=?",t.sourceSequence(),s.key(),s.sequence()));
            fresh(admitted);return result;
        });
    }
    private DeliveryView deliver(Turn t,Window w,Advice a,int order,int round){
        var theme=theme(a.themeId(),true);var rev=revision(a.themeId(),a.revision(),true);
        if(theme==null||theme.company()!=t.actor().company()||rev.state()!=Availability.ACTIVE
                ||!rev.sourceDigest().equals(a.sourceDigest()))throw denied();
        // 失权/暂停之前的实际交付回执只有原来源重放才有效；不能由新调用伪造。
        String advice=hash(w.key(),w.business(),a.adviceRef()),body=hash(t.replyRef(),a,w.id(),t.sourceSequence(),order,round),delivery=id();
        changed(db.update("""
            INSERT INTO business_experience_delivery(delivery_id,advice_key,window_id,theme_id,theme_revision,advice_ref,reply_ref,source_sequence,delivery_order,delivery_round,source_digest,delivery_hash,recorded_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,delivery,advice,w.id(),rev.theme(),rev.version(),a.adviceRef(),t.replyRef(),t.sourceSequence(),order,round,a.sourceDigest(),body,now()));
        return new DeliveryView(delivery,rev.theme(),rev.version());
    }
    private record Delivered(String id,String window,String theme,long revision,String source,String advice,String reply,Actor actor,String session,String business){}
    private Delivered delivery(String id){
        var x=optional(db.query("""
            SELECT d.delivery_id,d.window_id,d.theme_id,d.theme_revision,r.source_ref,d.advice_ref,d.reply_ref,s.company_id,s.actor_id,s.session_ref,w.business_ref
            FROM business_experience_delivery d JOIN business_experience_window w ON w.window_id=d.window_id
              JOIN business_experience_session s ON s.session_key=w.session_key
              JOIN business_experience_revision r ON r.theme_id=d.theme_id AND r.revision_no=d.theme_revision WHERE d.delivery_id=?
            """,(r,n)->new Delivered(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getString(5),r.getString(6),r.getString(7),
                new Actor(r.getLong(8),r.getLong(9)),r.getString(10),r.getString(11)),uuid(id)));
        if(x==null)throw denied();return x;
    }
    private Lease<Boolean> feedbackGate(Actor actor,Delivered d){
        if(!actor.equals(d.actor()))throw denied();
        return use(new UseRequest(Use.FEEDBACK,actor,d.id(),d.revision(),d.session(),d.business(),List.of(d.source(),d.advice(),d.reply())));
    }
    private FeedbackView feedbackRow(java.sql.ResultSet r,int n)throws java.sql.SQLException{
        return new FeedbackView(r.getString(1),r.getLong(2),Choice.valueOf(r.getString(3)),r.getString(4),Instant.ofEpochMilli(r.getLong(5)),"反馈成功");
    }
    private static final String FEEDBACK_ROW="SELECT delivery_id,revision_no,choice_code,reason_text,recorded_ms FROM business_experience_feedback";
    public FeedbackView feedback(String delivery,FeedbackRequest req){
        Actor current=principal(FEEDBACK);if(req==null||req.expectedRevision()==null||req.expectedRevision()<0||req.choice()==null)throw invalid();
        String request=opaque(req.requestId(),96),reason=req.reason()==null||req.reason().isBlank()?null:text(req.reason(),500,false);
        var d=delivery(delivery);var allow=feedbackGate(current,d);
        String payload=hash(delivery,req.expectedRevision(),req.choice(),reason);
        return inTx(()->{
            session(current,d.session(),true);fresh(allow);
            var old=optional(db.query("SELECT delivery_id,payload_hash,revision_no FROM business_experience_feedback_request WHERE company_id=? AND actor_id=? AND request_id=?",
                    (r,n)->List.of(r.getString(1),r.getString(2),r.getString(3)),current.company(),current.user(),request));
            if(old!=null){if(!old.get(0).equals(delivery)||!old.get(1).equals(payload))throw conflict();
                return one(db.query(FEEDBACK_ROW+" WHERE delivery_id=? AND revision_no=?",this::feedbackRow,delivery,Long.parseLong(old.get(2))));}
            var tail=optional(db.query(FEEDBACK_ROW+" WHERE delivery_id=? ORDER BY revision_no DESC LIMIT 1",this::feedbackRow,delivery));
            long version=tail==null?0:tail.revision();
            if(!Objects.equals(version,req.expectedRevision()))throw conflict();
            long next=Math.addExact(version,1);
            changed(db.update("INSERT INTO business_experience_feedback(delivery_id,revision_no,actor_id,choice_code,reason_text,recorded_ms) VALUES(?,?,?,?,?,?)",
                    delivery,next,current.user(),req.choice().name(),reason,now()));
            changed(db.update("INSERT INTO business_experience_feedback_request(company_id,actor_id,request_id,delivery_id,payload_hash,revision_no) VALUES(?,?,?,?,?,?)",
                    current.company(),current.user(),request,delivery,payload,next));
            fresh(allow);
            return one(db.query(FEEDBACK_ROW+" WHERE delivery_id=? AND revision_no=?",this::feedbackRow,delivery,next));
        });
    }
    public FeedbackView feedback(String delivery){
        var current=principal(FEEDBACK);var d=delivery(delivery);var allowed=feedbackGate(current,d);
        var result=optional(db.query(FEEDBACK_ROW+" WHERE delivery_id=? ORDER BY revision_no DESC LIMIT 1",this::feedbackRow,delivery));
        fresh(allowed);return result;
    }

    private record GovernanceEvent(String hash,String kind){}
    private GovernanceEvent governance(String key){
        return optional(db.query("SELECT event_hash,event_kind FROM business_experience_governance WHERE event_key=?",
                (r,n)->new GovernanceEvent(r.getString(1),r.getString(2)),key));
    }
    private void govern(String key,String hash,Revision r,String kind,Long actor,String reason,Long corrected){
        changed(db.update("""
            INSERT INTO business_experience_governance(event_key,theme_id,revision_no,event_kind,actor_id,reason_code,reviewed_revision,event_hash,recorded_ms)
            VALUES(?,?,?,?,?,?,?,?,?)
            """,key,r.theme(),r.version(),kind,actor,reason,corrected,hash,now()));
    }
    /** 严重风险实时暂停确切问题版，不等观察结束；只有独立受权人的正式复核可恢复。 */
    public GovernanceReceipt pause(String receipt){
        var admitted=port().severeRisk(opaque(receipt,160));var risk=checked(admitted);
        opaque(risk.eventRef(),160);uuid(risk.themeId());
        if(risk.company()<=0||risk.revision()<=0||!Set.of("PRIVACY_SUSPECTED","RULE_CONFLICT").contains(risk.reasonCode()))throw invalid();
        String key=hash("risk",risk.company(),risk.eventRef()),body=hash(risk);
        return inTx(()->{
            fresh(admitted);var t=theme(risk.themeId(),true);if(t==null||t.company()!=risk.company())throw denied();
            var r=revision(risk.themeId(),risk.revision(),true);
            var saved=governance(key);
            if(saved!=null){if(!saved.hash().equals(body)||!"RISK_PAUSE".equals(saved.kind()))throw conflict();
                return new GovernanceReceipt(r.theme(),r.version(),r.state());}
            if(r.state()==Availability.ACTIVE||r.state()==Availability.PENDING_REVIEW)
                changed(db.update("UPDATE business_experience_revision SET availability='SUSPENDED' WHERE theme_id=? AND revision_no=? AND availability=?",
                        r.theme(),r.version(),r.state().name()));
            govern(key,body,r,"RISK_PAUSE",null,risk.reasonCode(),null);
            fresh(admitted);return new GovernanceReceipt(r.theme(),r.version(),revision(r.theme(),r.version(),false).state());
        });
    }
    public GovernanceReceipt review(ReviewRequest req){
        var reviewer=principal(REVIEW);
        if(req==null||req.revision()<=0||req.decision()==null)throw invalid();
        uuid(req.themeId());opaque(req.requestId(),96);
        var admitted=port().review(opaque(req.proofRef(),160));var permit=checked(admitted);
        // 真实来源许可必须绑定人、请求、当事版与精确决定；不允许服务或 Agent 自行恢复。
        if(!reviewer.equals(permit.reviewer())||!req.requestId().equals(permit.requestId())||!req.themeId().equals(permit.themeId())
                ||req.revision()!=permit.revision()||req.decision()!=permit.decision()||!Objects.equals(req.correctedRevision(),permit.correctedRevision()))throw denied();
        boolean correction=req.decision()==ReviewDecision.APPROVE_CORRECTION;
        if(correction!=(req.correctedRevision()!=null)||correction&&req.correctedRevision()<=req.revision())throw invalid();
        var original=revision(req.themeId(),req.revision(),false);
        var target=correction?revision(req.themeId(),req.correctedRevision(),false):original;
        // 确认问题停用不依赖问题来源继续可读；恢复/新版发布必须核当前实际来源。
        Lease<Boolean> usePermit=req.decision()==ReviewDecision.CONFIRM_RISK?null:
                use(new UseRequest(Use.RISK_REVIEW,reviewer,target.theme(),target.version(),null,null,List.of(target.sourceRef(),target.sourceVersion(),target.sourceDigest())));
        String key=hash("review",reviewer.company(),reviewer.user(),req.requestId()),body=hash(reviewer,req.themeId(),req.revision(),req.decision(),req.correctedRevision());
        return inTx(()->{
            fresh(admitted);if(usePermit!=null)fresh(usePermit);
            var t=theme(req.themeId(),true);if(t==null||t.company()!=reviewer.company())throw denied();
            var r=revision(req.themeId(),req.revision(),true);
            var previous=governance(key);
            if(previous!=null){
                if(!previous.hash().equals(body)||!previous.kind().equals(req.decision().name()))throw conflict();
                var answer=correction?revision(t.id(),req.correctedRevision(),false):r;
                return new GovernanceReceipt(answer.theme(),answer.version(),answer.state());
            }
            if(req.decision()==ReviewDecision.RESTORE_FALSE_POSITIVE){
                if(r.state()!=Availability.SUSPENDED)throw conflict();
                changed(db.update("UPDATE business_experience_revision SET availability='ACTIVE' WHERE theme_id=? AND revision_no=? AND availability='SUSPENDED'",r.theme(),r.version()));
            }else if(req.decision()==ReviewDecision.CONFIRM_RISK){
                if(r.state()!=Availability.SUSPENDED)throw conflict();
                changed(db.update("UPDATE business_experience_revision SET availability='DISABLED' WHERE theme_id=? AND revision_no=? AND availability='SUSPENDED'",r.theme(),r.version()));
            }else{
                var repaired=revision(r.theme(),req.correctedRevision(),true);
                if(!(r.state()==Availability.SUSPENDED||r.state()==Availability.DISABLED)||repaired.state()!=Availability.PENDING_REVIEW
                        ||t.published()!=null&&t.published()>repaired.version())throw conflict();
                if(r.state()==Availability.SUSPENDED)changed(db.update("UPDATE business_experience_revision SET availability='DISABLED' WHERE theme_id=? AND revision_no=? AND availability='SUSPENDED'",r.theme(),r.version()));
                changed(db.update("UPDATE business_experience_revision SET availability='ACTIVE' WHERE theme_id=? AND revision_no=? AND availability='PENDING_REVIEW'",repaired.theme(),repaired.version()));
                changed(db.update("UPDATE business_experience_theme SET published_revision=? WHERE theme_id=?",repaired.version(),t.id()));
            }
            govern(key,body,r,req.decision().name(),reviewer.user(),"HUMAN_REVIEW",req.correctedRevision());
            fresh(admitted);if(usePermit!=null)fresh(usePermit);
            var answer=revision(t.id(),correction?req.correctedRevision():r.version(),false);
            return new GovernanceReceipt(answer.theme(),answer.version(),answer.state());
        });
    }

    private record Job(String id,String window,String state,Long cutoff,String inputHash,String inputJson,int attempt,
                       String startRef,String resultHash,String resultJson){}
    private Job job(String id,boolean lock){
        var j=optional(db.query("""
            SELECT job_id,window_id,state,cutoff_ms,input_hash,input_json,attempt_no,last_start_ref,result_hash,result_json
            FROM business_experience_analysis_job WHERE job_id=?
            """+(lock?" FOR UPDATE":""),(r,n)->new Job(r.getString(1),r.getString(2),r.getString(3),r.getObject(4,Long.class),r.getString(5),
                    r.getString(6),r.getInt(7),r.getString(8),r.getString(9),r.getString(10)),uuid(id)));
        if(j==null)throw denied();return j;
    }
    private Session owner(Window w){
        return one(db.query("SELECT session_key,company_id,actor_id,session_ref,last_sequence FROM business_experience_session WHERE session_key=?",
                (r,n)->new Session(r.getString(1),new Actor(r.getLong(2),r.getLong(3)),r.getString(4),r.getLong(5)),w.key()));
    }
    private List<String> questions(Window w){
        var list=db.queryForList("SELECT message_ref FROM business_experience_question WHERE window_id=? ORDER BY ordinal_no",String.class,w.id());
        if(!"SEALED".equals(w.state())||list.size()!=w.target()||w.observed()!=w.target())throw conflict();return list;
    }
    private List<AnalysisDelivery> deliveries(Window w){
        return db.query("""
            SELECT delivery_id,theme_id,theme_revision,advice_ref,reply_ref,source_sequence,delivery_round
              FROM business_experience_delivery WHERE window_id=? ORDER BY source_sequence,delivery_order
            """,(r,n)->new AnalysisDelivery(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5),r.getLong(6),r.getInt(7)),w.id());
    }
    private AnalysisView view(Job j){
        return new AnalysisView(j.id(),j.state(),j.inputHash(),!"RUNNING".equals(j.state())||j.inputJson()==null?null:read(j.inputJson(),AnalysisInput.class),j.attempt());
    }
    private Lease<Boolean> analysisGate(Job j,Window w,Session s){
        var refs=new ArrayList<String>(questions(w));
        for(var delivery:deliveries(w)){
            var d=delivery(delivery.deliveryId());var r=revision(d.theme(),d.revision(),false);
            if(r.state()==Availability.SUSPENDED||r.state()==Availability.DISABLED)
                return new Lease<>(false,SourceState.WITHDRAWN,now()+1);
            refs.add(d.id());refs.add(d.advice());refs.add(d.reply());refs.add(r.sourceRef());refs.add(r.sourceVersion());refs.add(r.sourceDigest());
        }
        try{return port().current(new UseRequest(Use.ANALYSIS,s.actor(),j.id(),null,s.ref(),w.business(),List.copyOf(refs)));}
        catch(AuthzException e){return new Lease<>(false,e.code()==AuthzErrorCode.PERMISSION_DENIED?SourceState.FORBIDDEN:SourceState.UNAVAILABLE,now()+1);}
        catch(RuntimeException failure){return new Lease<>(false,SourceState.UNAVAILABLE,now()+1);}
    }
    private boolean stoppedAnalysis(Window w){
        // 严重风险的本地精确版状态与执行提交串行；不只相信早先的跨域短证明。
        var ds=deliveries(w);
        for(var themeId:ds.stream().map(AnalysisDelivery::themeId).distinct().sorted().toList())theme(themeId,true);
        for(var d:ds){
            var state=revision(d.themeId(),d.themeRevision(),true).state();
            if(state==Availability.SUSPENDED||state==Availability.DISABLED)return true;
        }
        return false;
    }
    private String failedState(Lease<Boolean> lease){
        if(lease==null||lease.state()==null||lease.state()==SourceState.UNAVAILABLE)return Outcome.DEPENDENCY_FAILED.name();
        if(lease.state()==SourceState.FORBIDDEN||lease.state()==SourceState.WITHDRAWN||Boolean.FALSE.equals(lease.value()))return Outcome.SOURCE_REVOKED.name();
        if(lease.expiresAtMs()<=now()||lease.value()==null)return Outcome.DEPENDENCY_FAILED.name();
        return null;
    }
    /** 真实执行才冻结截止意见。同一封窗的失败重试复用原输入，不读取后来改选。 */
    public AnalysisView startAnalysis(String receipt){
        var admitted=port().analysisStart(opaque(receipt,160));var request=checked(admitted);opaque(request.startRef(),160);
        var initial=job(request.jobId(),false);var w=window(initial.window());var s=owner(w);
        var gate=analysisGate(initial,w,s);
        return inTx(()->{
            session(s.actor(),s.ref(),true);fresh(admitted);
            var j=job(request.jobId(),true);
            boolean duplicate=request.startRef().equals(j.startRef());
            if(duplicate&&!"RUNNING".equals(j.state()))return view(j);
            if(Set.of("LOW_RELEVANCE","ANALYZED","SOURCE_REVOKED").contains(j.state())||("RUNNING".equals(j.state())&&!duplicate))throw conflict();
            String fail=stoppedAnalysis(w)?Outcome.SOURCE_REVOKED.name():failedState(gate);
            if(fail!=null){
                changed(db.update("UPDATE business_experience_analysis_job SET state=?,last_start_ref=?,finished_ms=? WHERE job_id=?",
                        fail,request.startRef(),now(),j.id()));return view(job(j.id(),false));
            }
            fresh(gate);
            if(duplicate)return view(j);
            String inputJson=j.inputJson(),inputHash=j.inputHash();
            Long cutoff=j.cutoff();
            if(inputJson==null){
                cutoff=now();var ds=deliveries(window(j.window()));var feedback=new ArrayList<SelectedFeedback>();
                // 同一会话锁序保证并发反馈不能跨过本次真正开始的截止快照。
                for(var d:ds){
                    var f=optional(db.query(FEEDBACK_ROW+" WHERE delivery_id=? ORDER BY revision_no DESC LIMIT 1",this::feedbackRow,d.deliveryId()));
                    if(f!=null)feedback.add(new SelectedFeedback(d.deliveryId(),f.revision(),f.choice(),f.reason()));
                }
                var snap=new AnalysisInput(j.id(),j.window(),cutoff,questions(window(j.window())),List.copyOf(ds),List.copyOf(feedback));
                inputJson=write(snap);inputHash=hash(snap);
            }
            changed(db.update("""
                UPDATE business_experience_analysis_job SET state='RUNNING',cutoff_ms=?,input_hash=?,input_json=?,attempt_no=?,
                    last_start_ref=?,result_hash=NULL,result_json=NULL,finished_ms=NULL WHERE job_id=?
                """,cutoff,inputHash,inputJson,Math.addExact(j.attempt(),1),request.startRef(),j.id()));
            fresh(admitted);fresh(gate);return view(job(j.id(),false));
        });
    }
    public AnalysisView finishAnalysis(String receipt){
        var admitted=port().analysisResult(opaque(receipt,160));var result=checked(admitted);
        if(result.outcome()==null||result.attempt()<1||result.associations()==null||result.associations().size()>80)throw invalid();
        digest(result.inputHash());var initial=job(result.jobId(),false);var w=window(initial.window());var s=owner(w);
        var gate=analysisGate(initial,w,s);String resultHash=hash(result);
        return inTx(()->{
            session(s.actor(),s.ref(),true);fresh(admitted);var j=job(result.jobId(),true);
            if(j.attempt()!=result.attempt()||!Objects.equals(j.inputHash(),result.inputHash()))throw conflict();
            if(j.resultHash()!=null){if(!j.resultHash().equals(resultHash))throw conflict();return view(j);}
            if(!"RUNNING".equals(j.state())||j.inputJson()==null)throw conflict();
            var input=read(j.inputJson(),AnalysisInput.class);
            boolean analysis=result.outcome()==Outcome.ANALYZED;
            if(analysis==result.associations().isEmpty())throw invalid();
            var refs=new HashSet<String>();
            for(var a:result.associations()){
                if(a==null||!refs.add(a.deliveryId()+"\n"+a.questionRef()))throw denied();
                int question=input.questionRefs().indexOf(a.questionRef())+1;
                var delivered=input.deliveries().stream().filter(d->d.deliveryId().equals(a.deliveryId())).findFirst().orElseThrow(ExperienceService::denied);
                // 同轮响应新给出的建议属于该问题之后，不得把此前问题或本轮问题归给它。
                if(question<=delivered.deliveryRound())throw denied();
                text(a.relationshipBasis(),1800,false);fields(a.applicable());fields(a.unknowns());
            }
            String failed=stoppedAnalysis(w)?Outcome.SOURCE_REVOKED.name():failedState(gate),resultState=failed==null?result.outcome().name():failed;
            // 无法判断、低相关、来源失权和依赖失败绝不存一个伪成功正文。
            String privateResult=Outcome.ANALYZED.name().equals(resultState)?write(List.copyOf(result.associations())):null;
            changed(db.update("UPDATE business_experience_analysis_job SET state=?,result_hash=?,result_json=?,finished_ms=? WHERE job_id=? AND state='RUNNING' AND attempt_no=?",
                    resultState,resultHash,privateResult,now(),j.id(),result.attempt()));
            if(failed==null)fresh(gate);fresh(admitted);return view(job(j.id(),false));
        });
    }
}
