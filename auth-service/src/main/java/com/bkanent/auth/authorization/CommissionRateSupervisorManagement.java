package com.bkanent.auth.authorization;

import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 直属上级关系只用于签约费率审批，不修改全局岗位、组织成员或角色授权。 */
@Service
@ConditionalOnProperty(prefix="auth.authorization",name="enabled",havingValue="true")
public class CommissionRateSupervisorManagement {
    public static final String CONFIG="auth.commission.rate.supervisor.configure";
    public static final String REVIEW="auth.commission.rate.supervisor.review";
    private static final String STORE_REVIEW="listing.commission.rate.review.store";
    private final AuthTokenService tokens;
    private final AuthorizationRepository repository;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Autowired
    public CommissionRateSupervisorManagement(AuthTokenService tokens,AuthorizationRepository repository){
        this(tokens,repository,Clock.systemUTC());
    }
    CommissionRateSupervisorManagement(AuthTokenService tokens,AuthorizationRepository repository,Clock clock){
        this.tokens=tokens;this.repository=repository;this.clock=clock;
    }
    private record Actor(long id,long company,long revision,boolean configure,boolean review){}
    private record Membership(long id,long org,long store,long mapping,String type){}
    private record Row(String id,long version,long company,long manager,long storeOrg,long storeBusiness,long storeMembership,long storeMapping,
                       long superior,String status,long from,long until,String kind,String prior,long priorVersion,long configurer,
                       Long reviewer,long created,Long reviewed,String hash,String command,String reason,String reviewCommand,String reviewReason,Boolean approved){}
    public record ProposalInput(String requestId,String managerUserId,String supervisorUserId,Long expectedVersion,String operation,
                                Instant validFrom,Instant validUntil,String reason){}
    public record ReviewInput(String requestId,Long expectedVersion,String proposalHash,Boolean approved,String reason){}
    public record Relation(String relationId,long relationVersion,String managerUserId,String supervisorUserId,String companyId,
                           String storeOrgId,String storeBusinessId,String operation,String status,Instant validFrom,Instant validUntil,
                           String priorRelationId,long priorRelationVersion,String configuredBy,String reviewedBy,Instant createdAt,
                           Instant reviewedAt,String proposalHash,String reason,String reviewReason,Boolean approved,boolean effective,boolean canReview){}
    public record Page(String companyId,boolean canConfigure,boolean canReview,List<Relation> items,String nextBefore){}
    public record Candidate(String userId,String displayName,String orgId,String orgType,String storeBusinessId,
                            boolean canBeManager,boolean canBeSupervisor,long latestVersion,String activeRelationId,long activeRelationVersion){}
    public record Candidates(List<Candidate> items,String nextBefore){}
    private static ResponseStatusException bad(){return new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid supervisor relation");}
    private static ResponseStatusException denied(){return new ResponseStatusException(HttpStatus.FORBIDDEN,"Supervisor relation permission or company denied");}
    private static ResponseStatusException conflict(){return new ResponseStatusException(HttpStatus.CONFLICT,"Supervisor relation version conflict");}
    private static ResponseStatusException unauthorized(){return new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Valid access token required");}
    private static String str(long n){return Long.toString(n);}
    private static String nullable(Long n){return n==null?null:n.toString();}
    private static Instant instant(Long ms){return ms==null?null:Instant.ofEpochMilli(ms);}
    private static long id(String s){
        try {if(s==null||!s.matches("[1-9][0-9]{0,18}"))throw bad();return Long.parseLong(s);}catch(NumberFormatException e){throw bad();}
    }
    private static String uuid(String s){
        try {if(s==null||!UUID.fromString(s).toString().equals(s))throw bad();return s;}catch(IllegalArgumentException e){throw bad();}
    }
    private static String command(String s){if(s==null||!s.matches("[A-Za-z0-9._:-]{1,96}"))throw bad();return s;}
    private static String reason(String s){if(s==null||s.isBlank()||s.strip().length()>500)throw bad();return s.strip();}
    private static String digest(Object... xs){
        var b=new StringBuilder("listing-rate-supervisor:v1");
        for(var x:xs){var v=Objects.toString(x,"");b.append('|').append(v.length()).append(':').append(v);}
        return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));
    }
    private static int limit(int n){if(n<1||n>100)throw bad();return n;}
    private Actor actor(String token,Instant now){
        var principal=tokens.parse(token);if(principal==null||!"access".equals(principal.tokenType())||principal.expiresAt()<=now.getEpochSecond())throw unauthorized();
        var snap=repository.snapshot(principal.userId(),now).orElseThrow(CommissionRateSupervisorManagement::unauthorized);
        if(!"ACTIVE".equals(snap.status()))throw unauthorized();
        Long company=snap.businessIdentities().get(AuthzContract.COMPANY_IDENTITY);
        // 不以旧 administrator flag、角色名或公司根猜授权；必须独立明确配置的权限。
        boolean configure=snap.hasPermission(CONFIG,now),review=snap.hasPermission(REVIEW,now);
        if(company==null||company<=0||!configure&&!review||member(principal.userId(),company,now)==null)throw denied();
        return new Actor(principal.userId(),company,snap.permissionRevision(),configure,review);
    }
    private Membership member(long user,long company,Instant now){
        var snap=repository.snapshot(user,now).orElse(null);
        if(snap==null||!"ACTIVE".equals(snap.status())||!Long.valueOf(company).equals(snap.businessIdentities().get(AuthzContract.COMPANY_IDENTITY)))return null;
        var t=Timestamp.from(now);
        var rows=repository.jdbc().query("""
            SELECT m.id,o.id,o.store_business_id,o.revision,o.org_type
              FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
              JOIN auth_org_unit c ON c.id=o.parent_id AND c.org_type='COMPANY' AND c.parent_id IS NULL AND c.status='ACTIVE'
             WHERE m.user_id=? AND m.is_primary=1 AND m.status='ACTIVE'
              AND (m.valid_from IS NULL OR m.valid_from<=?) AND (m.valid_until IS NULL OR m.valid_until>?)
              AND o.status='ACTIVE' AND c.id=? AND o.org_type IN ('STORE','DEPARTMENT') LIMIT 2
            """,(r,n)->new Membership(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5)),user,t,t,company);
        if(rows.size()!=1)return null;
        var m=rows.get(0);
        String key="STORE".equals(m.type())?AuthzContract.ORG_STORE_IDENTITY:AuthzContract.DEPARTMENT_IDENTITY;
        // 职能部门的实际主管不能同时有有效门店关系或冲突的旧门店映射。
        if("DEPARTMENT".equals(m.type())&&(snap.businessIdentities().containsKey("STORE")||snap.businessIdentities().containsKey(AuthzContract.ORG_STORE_IDENTITY)
                ||Boolean.TRUE.equals(repository.jdbc().queryForObject("""
                      SELECT EXISTS(SELECT 1 FROM auth_org_membership x JOIN auth_org_unit o ON o.id=x.org_id AND o.org_type='STORE'
                        WHERE x.user_id=? AND x.status='ACTIVE' AND (x.valid_from IS NULL OR x.valid_from<=?) AND (x.valid_until IS NULL OR x.valid_until>?))
                      OR EXISTS(SELECT 1 FROM auth_user_store_identity WHERE user_id=?)
                      """,Boolean.class,user,t,t,user))))return null;
        return m.id()>0&&m.org()>0&&m.mapping()>0&&Long.valueOf(m.org()).equals(snap.businessIdentities().get(key))?m:null;
    }
    private Membership manager(long user,long company,Instant now){
        var m=member(user,company,now);
        var s=repository.snapshot(user,now).orElse(null);
        if(m==null||s==null||!"STORE".equals(m.type())||m.store()<=0||!s.hasPermission(STORE_REVIEW,now)
                ||s.businessIdentities().get("BROKER")==null
                ||!Long.valueOf(m.store()).equals(s.businessIdentities().get("STORE"))
                ||!repository.hasUniqueCurrentStore(user,company,m.org(),now))return null;
        return m;
    }
    private static Row read(ResultSet r,int n)throws SQLException{
        return new Row(r.getString("relation_id"),r.getLong("relation_version"),r.getLong("company_id"),r.getLong("manager_user_id"),
                r.getLong("store_org_id"),r.getLong("store_business_id"),r.getLong("store_membership_id"),r.getLong("store_mapping_version"),
                r.getLong("supervisor_user_id"),r.getString("status"),r.getLong("valid_from_ms"),r.getLong("valid_until_ms"),
                r.getString("operation_kind"),r.getString("prior_relation_id"),r.getLong("prior_relation_version"),r.getLong("configured_by"),
                r.getObject("reviewed_by",Long.class),r.getLong("created_ms"),r.getObject("reviewed_ms",Long.class),
                r.getString("proposal_hash"),r.getString("command_hash"),r.getString("reason"),r.getString("review_command_hash"),
                r.getString("review_reason"),r.getObject("review_approved",Boolean.class));
    }
    private List<Row> readRows(String sql,Object... params){return repository.jdbc().query(sql,CommissionRateSupervisorManagement::read,params);}
    private Row one(List<Row> rows){if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);}
    private Row get(String relation,long company){var r=one(readRows("SELECT * FROM auth_listing_commission_rate_supervisor WHERE relation_id=? AND company_id=?",relation,company));if(r==null)throw denied();return r;}
    private long latest(long company,long manager){Long n=repository.jdbc().queryForObject("SELECT COALESCE(MAX(relation_version),0) FROM auth_listing_commission_rate_supervisor WHERE company_id=? AND manager_user_id=?",Long.class,company,manager);return Objects.requireNonNull(n);}
    private Row active(long company,long manager){return one(readRows("SELECT * FROM auth_listing_commission_rate_supervisor WHERE company_id=? AND manager_user_id=? AND status='ACTIVE'",company,manager));}
    private static boolean exactStore(Row r,Membership m){return m!=null&&m.id()==r.storeMembership()&&m.org()==r.storeOrg()&&m.store()==r.storeBusiness()&&m.mapping()==r.storeMapping();}
    private boolean effective(Row r,Instant now){
        return "ACTIVE".equals(r.status())&&"ASSIGN".equals(r.kind())&&Boolean.TRUE.equals(r.approved())&&r.reviewer()!=null&&r.reviewer()!=r.configurer()
                &&r.from()<=now.toEpochMilli()&&now.toEpochMilli()<r.until()
                &&exactStore(r,manager(r.manager(),r.company(),now))&&member(r.superior(),r.company(),now)!=null;
    }
    private boolean canReview(Row r,Actor a){
        return a.review()&&"PENDING".equals(r.status())&&a.id()!=r.configurer()&&a.id()!=r.manager()&&a.id()!=r.superior()&&latest(r.company(),r.manager())==r.version();
    }
    private Relation view(Row r,Actor a,Instant now){return new Relation(r.id(),r.version(),str(r.manager()),str(r.superior()),str(r.company()),str(r.storeOrg()),str(r.storeBusiness()),
            r.kind(),r.status(),Instant.ofEpochMilli(r.from()),Instant.ofEpochMilli(r.until()),r.prior(),r.priorVersion(),str(r.configurer()),nullable(r.reviewer()),Instant.ofEpochMilli(r.created()),
            instant(r.reviewed()),r.hash(),r.reason(),r.reviewReason(),r.approved(),effective(r,now),canReview(r,a));}
    public Page list(String token,int limit,String before){
        int n=limit(limit);if(before!=null)uuid(before);
        return repository.withWriterLock(()->{
            var now=clock.instant();var a=actor(token,now);if(before!=null)get(before,a.company());
            var rows=readRows("SELECT * FROM auth_listing_commission_rate_supervisor WHERE company_id=? AND (? IS NULL OR relation_id>?) ORDER BY relation_id LIMIT ?",
                    a.company(),before,before,n+1);
            var out=rows.stream().limit(n).map(r->view(r,a,now)).toList();
            return new Page(str(a.company()),a.configure(),a.review(),out,rows.size()>n?out.get(out.size()-1).relationId():null);
        });
    }
    public Relation get(String token,String relation){
        uuid(relation);return repository.withWriterLock(()->{var now=clock.instant();var a=actor(token,now);return view(get(relation,a.company()),a,now);});
    }
    public Candidates candidates(String token,String search,int limit,String before){
        int n=limit(limit);long after=before==null?0:id(before);String q=search==null?"":search.strip();
        if(q.length()>64)throw bad();
        return repository.withWriterLock(()->{
            var now=clock.instant();var a=actor(token,now);if(!a.configure())throw denied();
            var t=Timestamp.from(now);
            boolean exactId=q.matches("[1-9][0-9]{0,18}");
            var rows=repository.jdbc().query("""
                SELECT DISTINCT u.id,u.display_name FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
                JOIN user_account u ON u.id=m.user_id JOIN auth_user_authorization_state st ON st.user_id=u.id
                WHERE o.parent_id=? AND o.status='ACTIVE' AND m.is_primary=1 AND m.status='ACTIVE'
                AND (m.valid_from IS NULL OR m.valid_from<=?) AND (m.valid_until IS NULL OR m.valid_until>?) AND st.status='ACTIVE'
                AND u.id>? AND (?='' OR (?=TRUE AND u.id=?) OR (?=FALSE AND LOWER(u.display_name) LIKE LOWER(?)))
                ORDER BY u.id LIMIT ?
                """,(r,i)->new CandidateRaw(r.getLong(1),r.getString(2)),a.company(),t,t,after,q,exactId,exactId?id(q):0,exactId,"%"+q+"%",n+1);
            var out=new ArrayList<Candidate>();for(var raw:rows.stream().limit(n).toList()){
                var m=member(raw.id(),a.company(),now);if(m==null)continue;
                var current=active(a.company(),raw.id());out.add(new Candidate(str(raw.id()),raw.name(),str(m.org()),m.type(),
                        m.store()>0?str(m.store()):null,manager(raw.id(),a.company(),now)!=null,true,latest(a.company(),raw.id()),
                        current==null?null:current.id(),current==null?0:current.version()));
            }
            return new Candidates(List.copyOf(out),rows.size()>n?str(rows.get(n-1).id()):null);
        });
    }
    private record CandidateRaw(long id,String name){}
    public Relation configure(String token,ProposalInput in){
        if(in==null||in.expectedVersion()==null||in.expectedVersion()<0||in.operation()==null||!List.of("ASSIGN","REVOKE").contains(in.operation()))throw bad();
        command(in.requestId());long manager=id(in.managerUserId());String reason=reason(in.reason());
        long superior="ASSIGN".equals(in.operation())?id(in.supervisorUserId()):0;
        if("ASSIGN".equals(in.operation())&&(in.validFrom()==null||in.validUntil()==null||!in.validFrom().isBefore(in.validUntil())||superior==manager)
                ||"REVOKE".equals(in.operation())&&(in.supervisorUserId()!=null||in.validFrom()!=null||in.validUntil()!=null))throw bad();
        String cmd=digest(in.operation(),manager,superior,in.expectedVersion(),in.validFrom(),in.validUntil(),reason);
        return repository.withWriterLock(()->{
            var now=clock.instant();var a=actor(token,now);if(!a.configure()||a.id()==manager)throw denied();
            var old=one(readRows("SELECT * FROM auth_listing_commission_rate_supervisor WHERE configured_by=? AND request_id=?",a.id(),in.requestId()));
            if(old!=null){if(old.company()!=a.company()||!cmd.equals(old.command()))throw conflict();return view(old,a,now);}
            long previous=latest(a.company(),manager);if(previous!=in.expectedVersion())throw conflict();
            var prior=active(a.company(),manager);
            Membership m;long sup,from,until;
            if("ASSIGN".equals(in.operation())){
                m=manager(manager,a.company(),now);sup=superior;if(m==null||member(sup,a.company(),now)==null||a.id()==sup)throw denied();
                from=in.validFrom().toEpochMilli();until=in.validUntil().toEpochMilli();
                if(from<0||until<=now.toEpochMilli()||prior!=null&&from>now.toEpochMilli())throw bad();
            }else{
                if(prior==null||a.id()==prior.superior())throw conflict();
                m=new Membership(prior.storeMembership(),prior.storeOrg(),prior.storeBusiness(),prior.storeMapping(),"STORE");
                sup=prior.superior();from=prior.from();until=prior.until();
            }
            long version=Math.addExact(previous,1);String rid=UUID.randomUUID().toString();
            String proposal=digest(rid,a.company(),manager,sup,m.id(),m.org(),m.store(),m.mapping(),version,in.operation(),from,until,
                    prior==null?null:prior.id(),prior==null?0:prior.version(),reason);
            // 一次新提报只使上一未决请求失效，不取消已生效关系；批准才切换原关系。
            repository.jdbc().update("UPDATE auth_listing_commission_rate_supervisor SET status='STALE' WHERE company_id=? AND manager_user_id=? AND status='PENDING'",a.company(),manager);
            String ev=audit(a,manager,"RATE_SUPERVISOR_CONFIGURED");
            repository.jdbc().update("""
                INSERT INTO auth_listing_commission_rate_supervisor(relation_id,relation_version,company_id,manager_user_id,store_org_id,store_business_id,store_membership_id,store_mapping_version,
                  supervisor_user_id,status,valid_from_ms,valid_until_ms,operation_kind,prior_relation_id,prior_relation_version,configured_by,config_permission_revision,config_event_id,created_ms,proposal_hash,request_id,command_hash,reason)
                VALUES(?,?,?,?,?,?,?,?,?,'PENDING',?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,rid,version,a.company(),manager,m.org(),m.store(),m.id(),m.mapping(),sup,from,until,in.operation(),
                    prior==null?null:prior.id(),prior==null?0:prior.version(),a.id(),a.revision(),ev,now.toEpochMilli(),proposal,in.requestId(),cmd,reason);
            var finalActor=actor(token,clock.instant());
            if(!finalActor.configure()||finalActor.id()!=a.id()||finalActor.company()!=a.company()||finalActor.revision()!=a.revision())throw denied();
            return view(get(rid,a.company()),a,now);
        });
    }
    public Relation review(String token,String relation,ReviewInput in){
        uuid(relation);if(in==null||in.expectedVersion()==null||in.approved()==null||in.expectedVersion()<=0||in.proposalHash()==null||!in.proposalHash().matches("[0-9a-f]{64}"))throw bad();
        command(in.requestId());String reason=reason(in.reason());
        String cmd=digest(relation,in.expectedVersion(),in.proposalHash(),in.approved(),reason);
        return repository.withWriterLock(()->{
            var now=clock.instant();var a=actor(token,now);if(!a.review())throw denied();
            var r=get(relation,a.company());
            if(a.id()==r.configurer()||a.id()==r.manager()||a.id()==r.superior())throw denied();
            var replay=one(readRows("SELECT * FROM auth_listing_commission_rate_supervisor WHERE reviewed_by=? AND review_request_id=?",a.id(),in.requestId()));
            if(replay!=null){if(!relation.equals(replay.id())||!cmd.equals(replay.reviewCommand())||replay.company()!=a.company())throw conflict();return view(replay,a,now);}
            if(!canReview(r,a)||r.version()!=in.expectedVersion()||!r.hash().equals(in.proposalHash()))throw conflict();
            var prior=active(a.company(),r.manager());
            if(!Objects.equals(r.prior(),prior==null?null:prior.id())||r.priorVersion()!=(prior==null?0:prior.version()))throw conflict();
            if(in.approved()&&"ASSIGN".equals(r.kind())){
                if(!exactStore(r,manager(r.manager(),r.company(),now))||member(r.superior(),r.company(),now)==null
                    ||r.until()<=now.toEpochMilli()||prior!=null&&r.from()>now.toEpochMilli())throw conflict();
            }
            if(in.approved()&&"REVOKE".equals(r.kind())&&prior==null)throw conflict();
            String state=in.approved()?("REVOKE".equals(r.kind())?"REVOCATION_APPLIED":"ACTIVE"):"REJECTED";
            if(in.approved()&&prior!=null){
                if(repository.jdbc().update("UPDATE auth_listing_commission_rate_supervisor SET status=? WHERE relation_id=? AND status='ACTIVE'",
                        "REVOKE".equals(r.kind())?"REVOKED":"SUPERSEDED",prior.id())!=1)throw conflict();
            }
            String ev=audit(a,r.manager(),in.approved()?"RATE_SUPERVISOR_REVIEW_APPROVED":"RATE_SUPERVISOR_REVIEW_REJECTED");
            if(repository.jdbc().update("""
                UPDATE auth_listing_commission_rate_supervisor SET status=?,reviewed_by=?,review_permission_revision=?,review_event_id=?,reviewed_ms=?,
                    review_request_id=?,review_command_hash=?,review_reason=?,review_approved=?
                WHERE relation_id=? AND status='PENDING' AND relation_version=? AND proposal_hash=?
                """,state,a.id(),a.revision(),ev,now.toEpochMilli(),in.requestId(),cmd,reason,in.approved(),r.id(),r.version(),r.hash())!=1)throw conflict();
            // 生效版本在同一授权目录锁提交；后续费率短证只接受实际当前版本而非过去审批动作。
            var finalActor=actor(token,clock.instant());
            if(!finalActor.review()||finalActor.id()!=a.id()||finalActor.company()!=a.company()||finalActor.revision()!=a.revision())throw denied();
            return view(get(r.id(),a.company()),a,now);
        });
    }
    private String audit(Actor a,long target,String operation){
        String event=UUID.randomUUID().toString();
        repository.jdbc().update("INSERT INTO auth_authorization_audit(audit_id,actor_id,actor_revision,action,target_type,target_id,event_id) VALUES(?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(),a.id(),a.revision(),operation,"USER",target,event);return event;
    }
}
