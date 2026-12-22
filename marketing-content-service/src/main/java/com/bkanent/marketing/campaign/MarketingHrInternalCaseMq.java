package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.*;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.*;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Attempt;
import com.bkanent.marketing.draft.TradeCaseImageRightSubject;
import com.bkanent.marketing.draft.TradeCaseGroupRightSubject;
import com.bkanent.marketing.draft.TradeMarketingImageCandidateService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 原作者、独立审查人与原部门办理人分别用本人请求。只绑定原案固定图文，不授账号/部门/普通读权。 */
@Component
@org.springframework.context.annotation.Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name="marketing.hr-internal-case-mq.enabled",havingValue="true")
public final class MarketingHrInternalCaseMq {
    private static final String REVIEW="marketing.campaign.rights.review";
    private static final String PUBLISH=CampaignAuthorizationService.PLAN_CONFIRM;
    private static final String AUTHOR="marketing.draft.review.own";
    private static final String UUID="[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private final JdbcTemplate jdbc;
    private final TradeCaseImageRightSubject subjects;
    private final TradeCaseGroupRightSubject groups;
    @org.springframework.beans.factory.annotation.Autowired
    MarketingHrInternalCaseMq(JdbcTemplate jdbc,org.springframework.core.env.Environment env){
        this(jdbc);
        HandoffIsolatedAdminSupport.requireLoopback(env);
        if(!env.getProperty("handoff.hr-rehearsal.trade-draft-origin-enabled",Boolean.class,false))
            throw new IllegalStateException("内部案例 MQ 必须同装受管原店生产者");
        HrHandoffManagedStorage.require(jdbc.getDataSource(),HrHandoffManagedStorage.Domain.MARKETING);
        requireManaged();
    }
    MarketingHrInternalCaseMq(JdbcTemplate jdbc){
        this.jdbc=jdbc;this.subjects=new TradeCaseImageRightSubject(jdbc);this.groups=new TradeCaseGroupRightSubject(jdbc);
    }

    public record Route(long departmentId,long operatorUserId) { }
    public record GroupRoute(long departmentId,long operatorUserId,long reviewerUserId) { }
    record Consent(String packet,String draft,long revision,String confirmation,String frozen,String preview,long company,
                   long author,long store,long broker,long department,long operator,String auth) { }
    public record QueueState(String messageKey,String receiptId,String status,Instant originalDeadline,boolean externalPublished) { }
    private record Right(String id,String packet,String part,String hash,long reviewer,String evidence,long expiry,Long revoked) { }
    record Decision(String id,String packet,long reviewer,String body,String image,String digest,String second,String listingProof,Long approvedAt) {
        Decision(String i,String p,long r,String b,String m,String d){this(i,p,r,b,m,d,null,null,null);}
    }
    private record GroupAssignment(Consent consent,long reviewer,long expires,Long revoked) { }
    private record SourceProof(String id,long checked,long expires) { }
    record GroupAdmission(GroupAssignment origin,Decision decision,TradeCaseGroupRightSubject.Target target,
                          TradeCaseGroupRightSubject.Subject group,long expiry) {
        Consent consent(){return origin.consent();}
    }
    record Admission(Consent consent,Decision decision,TradeCaseImageRightSubject.Subject subject,long expiry) { }
    private record Scope(long actor,long company,Long department,Long store,Long broker,String auth) { }

    public void recordGroupAuthor(TradeCaseGroupRightSubject.Target t,GroupRoute route){
        tx();var a=scope(AUTHOR);
        if(route==null||route.departmentId()<1||route.operatorUserId()<1||route.reviewerUserId()<1
                ||route.operatorUserId()==a.actor()||route.reviewerUserId()==a.actor()||route.reviewerUserId()==route.operatorUserId()
                ||a.department()!=null||a.store()==null||a.broker()==null||
                !("/marketing/drafts/v2/trade/"+t.draftId()+"/image-group-evidence/"+t.groupId()+"/internal-confirmation")
                    .equals(AuthzRequestScope.requireOriginalIngress().binding().targetPath()))throw denied();
        var g=groups.lockInternal(a.actor(),t);
        if(g==null)throw denied();
        // 仍持同一原稿头锁；只接受正式同案盘点也能唯一认定的原组，不从已有多个图组中挑一组。
        if(!List.of(t.groupId()).equals(jdbc.queryForList("""
            SELECT group_id FROM marketing_trade_image_group_evidence WHERE draft_id=? FOR UPDATE
            """,String.class,t.draftId())))throw conflict();
        if(!one(jdbc.query("""
            SELECT o.draft_id FROM marketing_hr_trade_draft_store_origin o JOIN marketing_trade_draft_revision v
             ON v.draft_id=o.draft_id AND v.revision=o.revision_no AND v.actor_user_id=o.author_user_id
               AND v.content_digest=o.content_digest AND v.source_system='legacy-local' AND v.marketing_use='COMPLETED_CASE'
            WHERE o.draft_id=? AND o.revision_no=? AND o.company_id=? AND o.author_user_id=? AND o.store_id=? AND o.author_broker_id=?
            """,(r,n)->r.getString(1),t.draftId(),t.revision(),a.company(),a.actor(),a.store(),a.broker())).equals(t.draftId()))throw denied();
        originalWriteFence(a.actor());
        long expires=System.currentTimeMillis()+30*60_000L;
        if(jdbc.update("""
            INSERT INTO marketing_hr_internal_case_mq_consent(packet_id,draft_id,draft_revision,confirmation_id,frozen_hash,preview_hash,
                company_id,author_user_id,original_store_id,original_broker_id,department_id,operator_user_id,auth_hash,group_reviewer_id,group_preview_expires_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,t.groupId(),t.draftId(),t.revision(),t.confirmationId(),t.groupHash(),t.groupHash(),a.company(),a.actor(),a.store(),a.broker(),
                route.departmentId(),route.operatorUserId(),a.auth(),route.reviewerUserId(),expires)!=1)throw conflict();
        scope(AUTHOR);
    }

    boolean isInternalGroup(TradeCaseGroupRightSubject.Target t){
        return t!=null&&t.groupId()!=null&&t.groupId().matches("mtg-"+UUID)
                &&Integer.valueOf(1).equals(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM marketing_hr_internal_case_mq_consent WHERE packet_id=? AND group_reviewer_id>0
                    """,Integer.class,t.groupId()));
    }
    private GroupAssignment groupForReviewer(long dept,TradeCaseGroupRightSubject.Target t){
        var who=departmentScope(REVIEW,dept);var x=groupAssignment(t.groupId());
        requireGroupSubject(x,t,who.company(),dept);
        if(x.reviewer()!=who.actor()||x.revoked()!=null||x.expires()<=System.currentTimeMillis())throw denied();
        return x;
    }
    private GroupAssignment groupAssignment(String group){
        if(group==null||!group.matches("mtg-"+UUID))throw invalid();
        var c=readConsent(group,true);
        return one(jdbc.query("""
            SELECT group_reviewer_id,group_preview_expires_ms,group_preview_revoked_ms
              FROM marketing_hr_internal_case_mq_consent WHERE packet_id=? AND group_reviewer_id>0 FOR UPDATE
            """,(r,n)->new GroupAssignment(c,r.getLong(1),r.getLong(2),r.getObject(3,Long.class)),group));
    }
    private static void requireGroupSubject(GroupAssignment x,TradeCaseGroupRightSubject.Target t,long company,long dept){
        var c=x.consent();
        if(c.company()!=company||c.department()!=dept||c.operator()==x.reviewer()||c.author()==x.reviewer()
                ||!c.draft().equals(t.draftId())||!c.confirmation().equals(t.confirmationId())||!c.packet().equals(t.groupId())
                ||c.revision()!=t.revision()||!c.frozen().equals(t.groupHash()))throw denied();
    }
    private TradeCaseGroupRightSubject.Target groupByHandoff(String handoff){
        if(handoff==null||!handoff.matches("mgi-"+UUID))throw invalid();
        return one(jdbc.query("""
            SELECT c.draft_id,c.revision,c.group_id,c.group_hash,c.submission_id,c.confirmation_id
              FROM marketing_trade_image_group_confirmation c
              JOIN marketing_hr_internal_case_mq_consent h ON h.confirmation_id=c.confirmation_id
                 AND h.packet_id=c.group_id AND h.author_user_id=c.actor_user_id AND h.draft_id=c.draft_id
             WHERE c.confirmation_id=?
            """,(r,n)->new TradeCaseGroupRightSubject.Target(r.getString(1),r.getLong(2),r.getString(3),HexFormat.of().formatHex(r.getBytes(4)),
               r.getString(5),r.getString(6)),"mgc-"+handoff.substring(4)));
    }

    GroupPreviewView reviewGroup(long dept,String handoff){
        tx();var t=groupByHandoff(handoff);var x=groupForReviewer(dept,t);
        var copy=groups.lockReviewCopy(x.consent().author(),t,true);
        if(copy==null||x.expires()<=System.currentTimeMillis())throw denied();
        departmentScope(REVIEW,dept);
        return new GroupPreviewView(handoff,t.groupHash(),copy.title(),copy.body(),copy.contentDigest(),copy.orderedPreviewSha256(),false);
    }
    TradeCaseGroupRightSubject.ReviewImage reviewGroupImage(long dept,String handoff,int position){
        tx();var t=groupByHandoff(handoff);var x=groupForReviewer(dept,t);
        var image=groups.lockReviewImage(x.consent().author(),t,position,true);
        if(image==null||x.expires()<=System.currentTimeMillis())throw denied();
        departmentScope(REVIEW,dept);
        return image;
    }
    void revokeGroupReview(long dept,String handoff,long revision){
        tx();validateDepartment(dept,revision);
        var a=scope("marketing.draft.write.own");var t=groupByHandoff(handoff);var x=groupAssignment(t.groupId());var c=x.consent();
        if(c.company()!=a.company()||c.department()!=dept||c.author()!=a.actor()||!Long.valueOf(c.store()).equals(a.store()))throw denied();
        jdbc.update("UPDATE marketing_hr_internal_case_mq_consent SET group_preview_revoked_ms=? WHERE packet_id=? AND group_preview_revoked_ms IS NULL",
            System.currentTimeMillis(),t.groupId());
    }
    GroupRightsReviewView inspectGroup(long dept,GroupRightsInspection request){
        tx();validateDepartment(dept,request.expectedBindingVersion());
        var t=request.target();var x=groupForReviewer(dept,t);var g=groupSubject(x,t);
        var hashes=List.of(g.bodyHash(),partHash(t,g,1),partHash(t,g,2));
        var active=new java.util.ArrayList<Boolean>();
        for(int i=0;i<3;i++)active.add(Integer.valueOf(1).equals(jdbc.queryForObject("""
            SELECT CASE WHEN COUNT(*)>0 THEN 1 ELSE 0 END FROM marketing_hr_internal_case_mq_right
             WHERE packet_id=? AND part=? AND part_hash=? AND revoked_epoch IS NULL AND expires_epoch>?
             """,Integer.class,t.groupId(),partLabel(i),hashes.get(i),now())));
        return new GroupRightsReviewView("TRADE_COMPLETED_CASE",hashes,
            new GroupRightsCoverage(active.get(0),active.get(1),active.get(2),!active.contains(false),false));
    }
    CaseRightReceipt approveGroupPart(long dept,GroupPartRequest request){
        tx();validateDepartment(dept,request.expectedBindingVersion());namedKey(request.requestId());
        int i=request.position();
        if(i<0||i>2||!Boolean.TRUE.equals(request.evidenceVerified())||!"TRADE_COMPLETED_CASE".equals(request.purpose())
                ||request.evidenceRef()==null||!request.evidenceRef().matches("[A-Za-z0-9_-]{1,128}")
                ||request.expiresAtEpochSecond()<=0||request.expiresAtEpochSecond()>now()+366L*24*3600)throw invalid();
        var t=request.target();var x=groupForReviewer(dept,t);var g=groupSubject(x,t);
        if(!partHash(t,g,i).equals(request.partHash()))throw denied();
        var value=new Right(key("group-right:"+i,dept,x.reviewer(),request.requestId()),t.groupId(),partLabel(i),
            request.partHash(),x.reviewer(),request.evidenceRef(),request.expiresAtEpochSecond(),null);
        var old=rightOptional(value.id());
        if(old.isEmpty()){
            if(value.expiry()<=now()||x.expires()<=System.currentTimeMillis())throw denied();
            if(jdbc.update("""
                INSERT INTO marketing_hr_internal_case_mq_right(right_id,packet_id,part,part_hash,reviewer_id,evidence_ref,expires_epoch)
                VALUES(?,?,?,?,?,?,?)
                """,value.id(),value.packet(),value.part(),value.hash(),value.reviewer(),value.evidence(),value.expiry())!=1)throw conflict();
        }else{
            var r=old.get();
            if(!value.equals(new Right(r.id(),r.packet(),r.part(),r.hash(),r.reviewer(),r.evidence(),r.expiry(),null)))throw conflict();
        }
        departmentScope(REVIEW,dept);
        return new CaseRightReceipt(value.id(),old.isPresent()&&old.get().revoked()!=null?"RIGHT_REVOKED":
            value.expiry()<=now()?"RIGHT_EXPIRED":"RIGHT_RECORDED",false);
    }
    boolean revokeGroupPart(long dept,long version,String id){
        if(!uuid(id))return false;
        var drafts=jdbc.queryForList("""
           SELECT c.packet_id FROM marketing_hr_internal_case_mq_right r JOIN marketing_hr_internal_case_mq_consent c
             ON r.packet_id=c.packet_id WHERE r.right_id=? AND c.group_reviewer_id>0
            """,String.class,id);
        if(drafts.isEmpty())return false;
        tx();validateDepartment(dept,version);
        var a=departmentScope(REVIEW,dept);var x=groupAssignment(one(drafts));var c=x.consent();
        var r=rightOptional(id).orElseThrow(MarketingHrInternalCaseMq::denied);
        if(c.company()!=a.company()||c.department()!=dept||!r.packet().equals(c.packet()))throw denied();
        // 即时撤回不依赖已过期的分享期限，也不能在交接后恢复旧许可。
        jdbc.update("UPDATE marketing_hr_internal_case_mq_right SET revoked_by=?,revoked_epoch=? WHERE right_id=? AND revoked_epoch IS NULL",
            a.actor(),now(),id);
        departmentScope(REVIEW,dept);
        return true;
    }
    GroupFinalApprovalReceipt approveGroupFinal(long dept,String handoff,GroupFinalApprovalRequest request){
        tx();validateDepartment(dept,request.expectedBindingVersion());namedKey(request.requestId());
        if(!Boolean.TRUE.equals(request.confirmDeidentifiedCombination())||
                request.sourceProofId()==null||!request.sourceProofId().matches("mgl-"+UUID))throw invalid();
        var t=groupByHandoff(handoff);var x=groupForReviewer(dept,t);var g=groupSubject(x,t);
        if(!t.groupHash().equals(request.groupHash())||!g.bodyHash().equals(request.contentDigest())
                ||!g.images().stream().map(TradeMarketingImageCandidateService.GroupImage::previewSha256).toList()
                    .equals(request.orderedPreviewSha256()))throw denied();
        var parts=groupRights(t,x,g,request.bodyRightId(),request.firstImageRightId(),request.secondImageRightId());
        var source=sourceProof(t,x.consent().author(),g,request.sourceProofId());
        var decided=decisions(t.groupId());long now=System.currentTimeMillis();
        if(now>=x.expires()||now<source.checked()||now>=source.expires())throw denied();
        String id=key("group-final",dept,x.reviewer(),request.requestId());
        String digest=groupDigest(x,parts,source.id());
        if(decided.isEmpty()){
            if(jdbc.update("""
                INSERT INTO marketing_hr_internal_case_mq_approval(decision_id,packet_id,reviewer_id,body_right_id,image_right_id,
                    second_image_right_id,target_digest,listing_source_proof_id,group_approved_ms,auth_hash)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """,id,t.groupId(),x.reviewer(),parts.get(0).id(),parts.get(1).id(),parts.get(2).id(),digest,
                    source.id(),now,departmentScope(REVIEW,dept).auth())!=1)throw conflict();
        }else{
            var old=one(decided);
            if(!old.id().equals(id)||!old.digest().equals(digest)||!old.listingProof().equals(source.id())
                ||old.approvedAt()==null||old.approvedAt()<source.checked()||old.approvedAt()>=source.expires())throw conflict();
            now=old.approvedAt();
        }
        return new GroupFinalApprovalReceipt(id,Instant.ofEpochMilli(now),"APPROVED_INTERNAL",false);
    }
    GroupAdmission lockForGroupQueue(long dept,CasePublicationQueueWorkflow.GroupCommand command){
        tx();validateDepartment(dept,command.expectedBindingVersion());namedKey(command.requestId());
        if(!uuid(command.decisionId())||!Boolean.TRUE.equals(command.confirmFirstSend()))throw invalid();
        var a=departmentScope(PUBLISH,dept);var t=command.target();var x=groupAssignment(t.groupId());
        requireGroupSubject(x,t,a.company(),dept);
        if(x.consent().operator()!=a.actor()||x.revoked()!=null)throw denied();
        var g=groupSubject(x,t);var d=one(decisions(t.groupId()));
        if(!d.id().equals(command.decisionId())||d.reviewer()!=x.reviewer()||d.approvedAt()==null||d.approvedAt()>=x.expires())throw denied();
        var parts=groupRights(t,x,g,d.body(),d.image(),d.second());
        var proof=sourceProof(t,x.consent().author(),g,d.listingProof());
        if(d.approvedAt()<proof.checked()||d.approvedAt()>=proof.expires()||!d.digest().equals(groupDigest(x,parts,proof.id())))throw denied();
        return new GroupAdmission(x,d,t,g,deadline(parts.stream().mapToLong(Right::expiry).min().orElseThrow()));
    }
    private static long deadline(long until){
        var auth=AuthzRequestScope.requireCurrent();
        until=Math.min(until,Math.min(auth.context().expiresAtEpochSecond(),auth.context().runHardDeadlineEpochSecond()));
        until=Math.min(until,auth.freshness().notAfterEpochSecond());
        if(auth.snapshot().grantDeadlineEpochSecond()!=null)until=Math.min(until,auth.snapshot().grantDeadlineEpochSecond());
        if(until<=now())throw new AuthzException(AuthzErrorCode.EXPIRED);
        return until;
    }
    private TradeCaseGroupRightSubject.Subject groupSubject(GroupAssignment x,TradeCaseGroupRightSubject.Target t){
        var g=groups.lockInternal(x.consent().author(),t);
        if(g==null||g.images().size()!=2)throw denied();
        return g;
    }
    private List<Right> groupRights(TradeCaseGroupRightSubject.Target t,GroupAssignment x,TradeCaseGroupRightSubject.Subject g,
                                    String body,String first,String second){
        if(!uuid(body)||!uuid(first)||!uuid(second)||new HashSet<>(List.of(body,first,second)).size()!=3)throw invalid();
        var ids=List.of(body,first,second);
        var locked=new java.util.HashMap<String,Right>();
        for(var id:new TreeSet<>(ids))locked.put(id,rightOptional(id).orElseThrow(MarketingHrInternalCaseMq::denied));
        var parts=ids.stream().map(locked::get).toList();
        for(int i=0;i<3;i++)if(!usable(parts.get(i),x.consent(),partLabel(i),partHash(t,g,i))||parts.get(i).reviewer()!=x.reviewer())throw denied();
        return parts;
    }
    private SourceProof sourceProof(TradeCaseGroupRightSubject.Target t,long author,TradeCaseGroupRightSubject.Subject g,String id){
        if(id==null||!id.matches("mgl-"+UUID))throw denied();
        return one(jdbc.query("""
            SELECT proof_id,evidence_hash,checked_ms,expires_ms FROM marketing_trade_image_group_source_proof
             WHERE proof_id=? AND confirmation_id=? AND actor_user_id=? FOR UPDATE
            """,(r,n)->{
            var expected=TradeCaseGroupRightSubject.sourceHash(author,t,g);
            long checked=r.getLong(3),end=r.getLong(4);
            if(!java.security.MessageDigest.isEqual(expected,r.getBytes(2))||checked<1||checked>=end||end-checked>30_000)throw denied();
            return new SourceProof(r.getString(1),checked,end);
        },id,t.confirmationId(),author));
    }
    private static String partLabel(int position){return List.of("BODY","IMAGE","IMAGE2").get(position);}
    private static String partHash(TradeCaseGroupRightSubject.Target t,TradeCaseGroupRightSubject.Subject g,int i){
        if(i==0)return g.bodyHash();
        var x=g.images().get(i-1);
        return DepartmentPublicationAuthority.frozenGroupImagePart(t.groupHash(),i,x.candidateId(),x.imageUuid(),
            x.imageVersion(),x.imageHash(),x.previewSha256());
    }
    private static String groupDigest(GroupAssignment x,List<Right> parts,String proof){
        return digest(decisionDigest(x.consent(),x.reviewer(),parts),parts.get(2).id(),parts.get(2).expiry(),proof,x.expires());
    }

    public void recordAuthor(String draft,String packet,long revision,String confirmation,String preview,Route route) {
        if(route==null||route.departmentId()<1||route.operatorUserId()<1)throw invalid();
        tx();
        var author=scope(AUTHOR);
        var ingress=AuthzRequestScope.requireOriginalIngress().binding();
        if(!"POST".equals(ingress.method())||!("/marketing/drafts/v2/trade/"+draft+"/image-review-packets/"+packet+"/internal-confirmation")
                  .equals(ingress.targetPath())||author.department()!=null||author.store()==null||author.broker()==null
                ||author.actor()==route.operatorUserId())throw denied();
        var subject=subject(new CaseImageTarget(draft,packet,revision,preview));
        if(subject.owner()!=author.actor()||!one(jdbc.query("""
            SELECT s.draft_id FROM marketing_hr_trade_draft_store_origin s
             JOIN marketing_trade_draft_revision v ON v.draft_id=s.draft_id AND v.revision=s.revision_no
              AND v.actor_user_id=s.author_user_id AND v.content_digest=s.content_digest
            WHERE s.draft_id=? AND s.revision_no=? AND s.author_user_id=? AND s.company_id=? AND s.store_id=?
              AND s.author_broker_id=? AND CHAR_LENGTH(s.body_hash)=64 AND CHAR_LENGTH(s.auth_digest)=64
              AND v.marketing_use='COMPLETED_CASE' AND v.source_system='legacy-local'
            """,(r,n)->r.getString(1),draft,revision,author.actor(),author.company(),author.store(),author.broker())).equals(draft))
            throw denied();
        originalWriteFence(author.actor());
        // 写在既有确认的同一事务；旧记录不能补写，不允许换同版部门或把原去识别确认当部门入队授权。
        if(jdbc.update("""
            INSERT INTO marketing_hr_internal_case_mq_consent(packet_id,draft_id,draft_revision,confirmation_id,frozen_hash,preview_hash,
                company_id,author_user_id,original_store_id,original_broker_id,department_id,operator_user_id,auth_hash)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,packet,draft,revision,confirmation,subject.frozenHash(),preview,author.company(),author.actor(),author.store(),
                author.broker(),route.departmentId(),route.operatorUserId(),author.auth())!=1)throw conflict();
        scope(AUTHOR);
    }

    CaseRightReceipt approve(long department,long revisionOfTarget,String key,CaseImageTarget target,
                             String evidence,Long expiry,String part){
        tx();validateDepartment(department,revisionOfTarget);namedKey(key);
        if(evidence==null||!evidence.matches("[A-Za-z0-9_-]{1,128}")||expiry==null
                ||expiry<1||expiry>now()+366L*24*3600||!Set.of("BODY","IMAGE").contains(part))throw invalid();
        var who=departmentScope(REVIEW,department);
        var s=subject(target);var c=consent(target,who.company(),department,s);
        if(who.actor()==c.author())throw denied();
        var value=new Right(key("right:"+part,department,who.actor(),key),c.packet(),part,
                "BODY".equals(part)?s.bodyHash():s.imageHash(),who.actor(),evidence,expiry,null);
        var old=rightOptional(value.id());
        if(old.isEmpty()){
            if(expiry<=now())throw invalid();
            if(jdbc.update("""
                INSERT INTO marketing_hr_internal_case_mq_right(right_id,packet_id,part,part_hash,reviewer_id,evidence_ref,expires_epoch)
                VALUES(?,?,?,?,?,?,?)
                """,value.id(),value.packet(),value.part(),value.hash(),value.reviewer(),value.evidence(),value.expiry())!=1)throw conflict();
        }else{
            var r=old.get();
            if(!value.equals(new Right(r.id(),r.packet(),r.part(),r.hash(),r.reviewer(),r.evidence(),r.expiry(),null)))throw conflict();
        }
        departmentScope(REVIEW,department);
        return new CaseRightReceipt(value.id(),old.isPresent()&&old.get().revoked()!=null?"RIGHT_REVOKED":
            expiry<=now()?"RIGHT_EXPIRED":"RIGHT_RECORDED",false);
    }

    boolean revokeIfOwned(long department,String id,String part){
        if(!uuid(id))return false;
        tx();
        var original=jdbc.query("""
            SELECT c.packet_id FROM marketing_hr_internal_case_mq_right r JOIN marketing_hr_internal_case_mq_consent c
             ON r.packet_id=c.packet_id WHERE r.right_id=? AND c.group_reviewer_id IS NULL
            """,(r,n)->r.getString(1),id);
        if(original.isEmpty())return false;
        var who=departmentScope(REVIEW,department);
        var c=readConsent(one(original),true);
        if(c.company()!=who.company()||c.department()!=department||who.actor()==c.author())throw denied();
        var r=rightOptional(id).orElseThrow(MarketingHrInternalCaseMq::denied);
        if(!c.packet().equals(r.packet())||!part.equals(r.part()))throw denied();
        jdbc.update("""
            UPDATE marketing_hr_internal_case_mq_right SET revoked_by=?,revoked_epoch=? WHERE right_id=? AND revoked_epoch IS NULL
            """,who.actor(),now(),id);
        departmentScope(REVIEW,department);
        return true;
    }

    CaseFinalReceipt approveFinal(long department,CaseFinalRequest req){
        tx();validateDepartment(department,req.expectedBindingVersion());namedKey(req.requestId());
        if(!Boolean.TRUE.equals(req.confirmDeidentifiedCombination())||!uuid(req.bodyRightId())||!uuid(req.imageRightId())
                ||req.bodyRightId().equals(req.imageRightId()))throw invalid();
        var who=departmentScope(REVIEW,department);
        var s=subject(req.target());var c=consent(req.target(),who.company(),department,s);
        if(who.actor()==c.author())throw denied();
        var rights=rights(req.bodyRightId(),req.imageRightId(),s,c);
        var desired=new Decision(key("final",department,who.actor(),req.requestId()),c.packet(),who.actor(),
                rights.get(0).id(),rights.get(1).id(),decisionDigest(c,who.actor(),rights));
        var old=decisions(c.packet());
        if(old.isEmpty()){
            if(jdbc.update("""
                INSERT INTO marketing_hr_internal_case_mq_approval(decision_id,packet_id,reviewer_id,body_right_id,image_right_id,target_digest,auth_hash)
                VALUES(?,?,?,?,?,?,?)
                """,desired.id(),c.packet(),who.actor(),desired.body(),desired.image(),desired.digest(),who.auth())!=1)throw conflict();
        }else if(!desired.equals(one(old)))throw conflict();
        departmentScope(REVIEW,department);
        return new CaseFinalReceipt(desired.id(),"APPROVED_INTERNAL",false);
    }

    Admission lockForQueue(long department,CaseFirstSendWorkflow.Command command){
        tx();validateDepartment(department,command.expectedBindingVersion());namedKey(command.requestId());
        if(!uuid(command.decisionId())||!Boolean.TRUE.equals(command.confirmFirstSend()))throw invalid();
        var who=departmentScope(PUBLISH,department);
        var s=subject(command.target());var c=consent(command.target(),who.company(),department,s);
        if(c.operator()!=who.actor()||c.author()==who.actor())throw denied();
        var approved=one(decisions(c.packet()));
        if(!approved.id().equals(command.decisionId())||approved.reviewer()==c.author())throw denied();
        var rights=rights(approved.body(),approved.image(),s,c);
        if(!approved.digest().equals(decisionDigest(c,approved.reviewer(),rights)))throw denied();
        long until=Math.min(rights.get(0).expiry(),rights.get(1).expiry());
        var auth=AuthzRequestScope.requireCurrent();
        until=Math.min(until,Math.min(auth.context().expiresAtEpochSecond(),auth.context().runHardDeadlineEpochSecond()));
        until=Math.min(until,auth.freshness().notAfterEpochSecond());
        if(auth.snapshot().grantDeadlineEpochSecond()!=null)until=Math.min(until,auth.snapshot().grantDeadlineEpochSecond());
        if(until<=now())throw new AuthzException(AuthzErrorCode.EXPIRED);
        return new Admission(c,approved,s,until);
    }

    void recordAttempt(Attempt a,Admission source,long until){
        tx();
        recordAttempt(a,source.consent(),source.decision(),source.expiry(),until);
    }
    void recordGroupAttempt(Attempt a,GroupAdmission source,long until){
        recordAttempt(a,source.consent(),source.decision(),source.expiry(),until);
    }
    private void recordAttempt(Attempt a,Consent source,Decision decision,long original,long until){
        var owned=departmentScope(PUBLISH,source.department());
        if(owned.actor()!=source.operator()||owned.company()!=source.company()
            ||a.facts().actorUserId()!=owned.actor()||!a.facts().planId().equals(decision.id())||until!=original
            ||a.status()!=DepartmentPublicationDeliveryLedger.Status.PENDING||a.attemptVersion()!=1)throw denied();
        originalWriteFence(source.author());
        if(jdbc.update("""
            INSERT INTO marketing_hr_internal_case_mq_attempt(attempt_id,receipt_id,decision_id,facts_hash,original_deadline_epoch,queue_auth_hash)
            VALUES (?,?,?,?,?,?)
            """,a.attemptId(),a.receiptId(),decision.id(),a.facts().snapshotHash(),until,owned.auth())!=1)throw conflict();
    }

    private void originalWriteFence(long author){
        // 原店角色准备、同版有效处理与首次领号串行；普通读和依法撤权不依赖这把锁。
        jdbc.update("INSERT INTO marketing_hr_private_scope_fence(actor_id) VALUES(?) ON DUPLICATE KEY UPDATE actor_id=actor_id",author);
        if(!one(jdbc.query("""
            SELECT f.case_ref IS NULL OR k.phase IN ('STALE','REJECTED')
              FROM marketing_hr_private_scope_fence f LEFT JOIN marketing_hr_case_version k
                ON k.case_ref=f.case_ref AND k.version_no=f.version_no
             WHERE f.actor_id=? FOR UPDATE
            """,(r,n)->r.getBoolean(1),author)))throw conflict();
    }
    public Optional<QueueState> coveredDraft(String draft,long revision,long author,long company,long store){
        if(draft==null||!draft.matches("mtd-"+UUID)||revision<1||author<1||company<1||store<1)throw invalid();
        var originals=jdbc.queryForList("""
            SELECT packet_id FROM marketing_hr_internal_case_mq_consent WHERE draft_id=?
            """,String.class,draft);
        if(originals.isEmpty())return Optional.empty();
        // 已存在内部办理原件但无正式原键、属于另一稿版/来源、或还不可判定时，不视作空白普通稿。
        var q=status("c.draft_id=? AND c.draft_revision=? AND c.author_user_id=? AND c.company_id=? AND c.original_store_id=?",
                     draft,revision,author,company,store).orElseThrow(MarketingHrInternalCaseMq::conflict);
        if(originals.size()!=1)throw conflict();
        if(originals.get(0).startsWith("mtg-")){
            if(!one(jdbc.query("""
               SELECT h.packet_id FROM marketing_hr_internal_case_mq_consent h
                 JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=h.confirmation_id
                     AND c.group_id=h.packet_id AND c.actor_user_id=h.author_user_id AND c.draft_id=h.draft_id AND c.revision=h.draft_revision
                     AND CAST(h.frozen_hash AS BINARY)=CAST(LOWER(HEX(c.group_hash)) AS BINARY)
                     AND c.request_id LIKE 'hr-mq-internal:%'
                 JOIN marketing_trade_image_group_evidence g ON g.group_id=c.group_id AND g.group_hash=c.group_hash
                   AND g.actor_user_id=c.actor_user_id AND g.draft_id=c.draft_id AND g.revision=c.revision
                 JOIN marketing_trade_image_group_submission s ON s.submission_id=c.submission_id AND s.group_id=g.group_id
                  AND s.group_hash=c.group_hash AND s.actor_user_id=c.actor_user_id AND s.draft_id=c.draft_id AND s.revision=c.revision
                JOIN marketing_trade_image_group_decision z ON z.submission_id=s.submission_id AND z.decision_id=c.confirmation_id
                  AND z.request_id=c.request_id AND z.actor_user_id=c.actor_user_id AND z.decision_kind='CONFIRM'
                WHERE c.draft_id=? AND c.revision=? AND c.actor_user_id=?
                    AND (SELECT COUNT(*) FROM marketing_trade_image_group_evidence x WHERE x.draft_id=c.draft_id)=1
                    AND (SELECT COUNT(*) FROM marketing_trade_image_candidate x WHERE x.draft_id=c.draft_id)=2
                    AND (SELECT COUNT(*) FROM marketing_trade_image_candidate x WHERE x.draft_id=c.draft_id
                                    AND x.candidate_id IN(g.candidate_a_id,g.candidate_b_id))=2
                    AND NOT EXISTS(SELECT 1 FROM marketing_trade_draft_review x WHERE x.draft_id=c.draft_id)
                    AND NOT EXISTS(SELECT 1 FROM marketing_trade_image_review_packet x WHERE x.draft_id=c.draft_id)
                """,(r,n)->r.getString(1),draft,revision,author)).equals(originals.get(0)))throw conflict();
            return Optional.of(q);
        }
        if(!one(jdbc.query("""
            SELECT p.packet_id FROM marketing_trade_image_review_packet p
            JOIN marketing_trade_image_internal_confirmation v ON p.packet_id=v.packet_id AND p.actor_user_id=v.actor_user_id
              AND v.preview_hash=p.preview_hash AND v.request_id LIKE 'hr-mq-internal:%'
            JOIN marketing_hr_internal_case_mq_consent c ON c.packet_id=p.packet_id AND c.confirmation_id=v.confirmation_id
                AND c.draft_id=p.draft_id AND c.draft_revision=p.revision AND c.author_user_id=p.actor_user_id
                AND CAST(c.preview_hash AS BINARY)=CAST(LOWER(HEX(p.preview_hash)) AS BINARY)
            WHERE p.draft_id=? AND p.revision=? AND p.actor_user_id=?
              AND (SELECT COUNT(*) FROM marketing_trade_image_review_packet x WHERE x.draft_id=p.draft_id)=1
              AND (SELECT COUNT(*) FROM marketing_trade_image_candidate x WHERE x.draft_id=p.draft_id AND x.candidate_id=p.candidate_id)=1
              AND (SELECT COUNT(*) FROM marketing_trade_image_candidate x WHERE x.draft_id=p.draft_id)=1
              AND NOT EXISTS(SELECT 1 FROM marketing_trade_draft_review x WHERE x.draft_id=p.draft_id)
              AND NOT EXISTS(SELECT 1 FROM marketing_trade_image_finding x WHERE x.packet_id=p.packet_id)
             """,(r,n)->r.getString(1),draft,revision,author)).equals(originals.get(0)))throw conflict();
        return Optional.of(q);
    }
    public static String handoffDigest(QueueState q){
        // 状态可从待核到可信入队；但封存的是原请求号/租约归宿与原截止，绝不移交或延长。
        return digest("hr-internal-case-mq-handoff:v1",q.messageKey(),q.receiptId(),q.originalDeadline());
    }

    Optional<QueueState> readByOriginalDepartment(String draft,long revision){
        var who=scope(PUBLISH);
        if(who.department()==null||who.store()!=null)throw denied();
        return status("c.draft_id=? AND c.draft_revision=? AND c.company_id=? AND c.department_id=? AND c.operator_user_id=?",
                   draft,revision,who.company(),who.department(),who.actor());
    }
    /** 独立受管同案调用方必须先验证原清单、实际接手人、本域会员与四域办结；此处不签发权限。 */
    public Optional<QueueState> readOriginal(long company,long store,long author,String originalKey){
        if(company<1||store<1||author<1||!uuid(originalKey))throw invalid();
        return status("c.company_id=? AND c.original_store_id=? AND c.author_user_id=? AND a.attempt_id=?",
                   company,store,author,originalKey);
    }
    private Optional<QueueState> status(String predicate,Object... facts){
        var matches=jdbc.query("""
            SELECT a.attempt_id,a.receipt_id,a.status,a.attempt_version,a.lease_expires_at,a.recorded_at,q.original_deadline_epoch
              FROM marketing_hr_internal_case_mq_consent c
              JOIN marketing_hr_internal_case_mq_approval d ON d.packet_id=c.packet_id
              JOIN marketing_hr_internal_case_mq_attempt q ON q.decision_id=d.decision_id
              JOIN marketing_publication_delivery_attempt a ON a.attempt_id=q.attempt_id AND a.receipt_id=q.receipt_id
                AND a.actor_user_id=c.operator_user_id AND a.department_id=c.department_id AND a.account_id=c.department_id
                AND a.binding_version=1 AND a.plan_version=1 AND a.plan_id=d.decision_id AND a.external_id IS NULL
                AND a.platform='PUBLICATION_MQ' AND a.message_id='first-send'
                AND a.task_id=CONCAT('trade-case-internal-mq:',c.company_id,':',c.draft_id)
                AND a.content_id=c.draft_id AND a.content_revision=c.draft_revision AND c.frozen_hash=a.content_hash
                AND a.snapshot_hash=q.facts_hash
              JOIN marketing_hr_trade_draft_store_origin o ON o.draft_id=c.draft_id AND o.revision_no=c.draft_revision
                AND o.company_id=c.company_id AND o.store_id=c.original_store_id AND o.author_user_id=c.author_user_id
                AND o.author_broker_id=c.original_broker_id
             WHERE """+" "+predicate+" LIMIT 2",(r,n)->{
            var key=r.getString(1);var receipt=r.getString(2);var state=r.getString(3);var v=r.getLong(4);
            var lease=r.getTimestamp(5);var recorded=r.getTimestamp(6);var deadline=r.getLong(7);
            if(!uuid(key)||!uuid(receipt)||lease==null||deadline<1)throw conflict();
            if("CLAIMED".equals(state)){if(v!=2||recorded!=null)throw conflict();state="QUEUE_OUTCOME_UNKNOWN";}
            else if(v!=3||recorded==null||!Set.of("ENQUEUED","FAILED","OUTCOME_UNKNOWN").contains(state))throw conflict();
            if("OUTCOME_UNKNOWN".equals(state))state="QUEUE_OUTCOME_UNKNOWN";
            return new QueueState(key,receipt,state,Instant.ofEpochSecond(deadline),false);
        },facts);
        if(matches.size()>1)throw conflict();
        return matches.stream().findFirst();
    }
    private void requireManaged(){
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) c->{
            if(!"bk_marketing".equals(c.getCatalog())||!"MySQL".equals(c.getMetaData().getDatabaseProductName()))
                throw new IllegalStateException("内部案例 MQ 缺确切受管营销库");
            try(var q=c.prepareStatement("SELECT file_sha256,check_sha256 FROM bk_schema_migration WHERE migration_id=?")){
                q.setQueryTimeout(3);q.setString(1,"marketing-hr-internal-case-mq-20261222-v1");
                try(var r=q.executeQuery()){
                    if(!r.next()||!"c8d154bd0a09d6274721fd581fbb21ddec5950fde143f749b1bf0c03fdf279c0".equals(r.getString(1))||
                         !"c2198c2e3651c5c1becd1e1b8dc7213cb7687fcdac437293ae523db30f1dfe86".equals(r.getString(2))||r.next())
                        throw new IllegalStateException("内部案例 MQ 缺完整受管迁移");
                }
                q.setString(1,"marketing-hr-internal-case-group-mq-20261222-v1");
                try(var r=q.executeQuery()){
                    if(!r.next()||!"dfd4cecdfb00e4943db3818e17449c85ca9805b3e2b57fb37055f78c32aa25a1".equals(r.getString(1))||
                        !"8d6035aed78c0fa9f1a8d1b6a9b680a2aa5d7066c6aeff7dea2255139ef70d49".equals(r.getString(2))||r.next())
                        throw new IllegalStateException("内部案例 MQ 缺完整受管双图迁移");
                }
            }
            return null;
        });
    }

    private record SiteLock(String packet,String draft,boolean group) { }
    record SiteApproval(Consent consent,Decision decision) { }
    record SiteMaterial(String asset,long version,String originalHash,String pngHash,int position) { }
    record SiteEvidence(String title,String body,String contentDigest,List<SiteMaterial> pictures) { }

    SiteApproval siteApproval(String decision){
        var origin=one(jdbc.query("""
            SELECT d.packet_id,c.draft_id,d.second_image_right_id FROM marketing_hr_internal_case_mq_approval d
            JOIN marketing_hr_internal_case_mq_consent c ON c.packet_id=d.packet_id WHERE d.decision_id=?
            """,(r,n)->new SiteLock(r.getString(1),r.getString(2),r.getString(3)!=null),decision));
        // 原单图流程先锁稿头；双图原审查先锁 consent。历史读保留同锁序，不要求历史稿仍是当前版。
        if(!origin.group())one(jdbc.queryForList("SELECT draft_id FROM marketing_trade_draft WHERE draft_id=? FOR UPDATE",
                String.class,origin.draft()));
        var c=readConsent(origin.packet(),true);var d=one(decisions(origin.packet()));
        if(!d.id().equals(decision)||d.reviewer()==c.author()||!sha(d.digest()))throw denied();
        return new SiteApproval(c,d);
    }
    void requireSitePublisher(SiteApproval a){
        var c=a.consent();var who=departmentScope(PUBLISH,c.department());
        if(who.actor()!=c.operator()||who.company()!=c.company())throw denied();
    }
    SiteEvidence proveNewSite(SiteApproval a,String command){
        var c=a.consent();var d=a.decision();
        requireSitePublisher(a);
        if(d.second()==null){
            lockForQueue(c.department(),new CaseFirstSendWorkflow.Command(1,d.id(),
                    new CaseImageTarget(c.draft(),c.packet(),c.revision(),c.preview()),command,true,true));
        }else{
            var t=groupByHandoff("mgi-"+c.confirmation().substring(4));
            lockForGroupQueue(c.department(),new CasePublicationQueueWorkflow.GroupCommand(1,d.id(),t,command,true));
        }
        // 重用同一原终审的逐项授权检验，但这里不创建任何投递占用或 ACK。
        return siteEvidence(a);
    }

    SiteEvidence siteEvidence(SiteApproval a){
        var c=a.consent();var d=a.decision();
        var copy=one(jdbc.query("""
            SELECT title,body,content_digest FROM marketing_trade_draft_revision
              WHERE draft_id=? AND revision=? AND actor_user_id=? AND marketing_use='COMPLETED_CASE'
            """,(r,n)->new SiteEvidence(r.getString(1),r.getString(2),HexFormat.of().formatHex(r.getBytes(3)),List.of()),
            c.draft(),c.revision(),c.author()));
        List<SiteMaterial> items;
        if(d.second()==null){
            items=jdbc.query("""
                SELECT x.image_uuid,x.image_revision,x.image_hash,p.preview_hash
                FROM marketing_trade_image_review_packet p
                JOIN marketing_trade_image_candidate x ON x.candidate_id=p.candidate_id AND x.draft_id=p.draft_id
                    AND x.revision=p.revision AND x.actor_user_id=p.actor_user_id
                JOIN marketing_trade_image_internal_confirmation f ON f.packet_id=p.packet_id
                    AND f.preview_hash=p.preview_hash AND f.actor_user_id=p.actor_user_id
                WHERE p.packet_id=? AND p.draft_id=? AND p.revision=? AND p.actor_user_id=? AND f.confirmation_id=?
                """,(r,n)->siteMaterial(r,1,1),c.packet(),c.draft(),c.revision(),c.author(),c.confirmation());
            if(items.size()!=1||!items.get(0).pngHash().equals(c.preview()))throw conflict();
        }else{
            items=one(jdbc.query("""
                SELECT x.image_uuid,x.image_revision,x.image_hash,g.preview_a_hash,
                       y.image_uuid,y.image_revision,y.image_hash,g.preview_b_hash,g.group_hash
                FROM marketing_trade_image_group_evidence g
                JOIN marketing_trade_image_candidate x ON x.candidate_id=g.candidate_a_id AND x.draft_id=g.draft_id
                    AND x.revision=g.revision AND x.actor_user_id=g.actor_user_id
                JOIN marketing_trade_image_candidate y ON y.candidate_id=g.candidate_b_id AND y.draft_id=g.draft_id
                    AND y.revision=g.revision AND y.actor_user_id=g.actor_user_id
                JOIN marketing_trade_image_group_confirmation f ON f.group_id=g.group_id AND f.group_hash=g.group_hash
                    AND f.actor_user_id=g.actor_user_id
                WHERE g.group_id=? AND g.draft_id=? AND g.revision=? AND g.actor_user_id=? AND f.confirmation_id=?
                """,(r,n)->{
                    if(!HexFormat.of().formatHex(r.getBytes(9)).equals(c.frozen()))throw conflict();
                    return List.of(siteMaterial(r,1,1),siteMaterial(r,5,2));
                },c.packet(),c.draft(),c.revision(),c.author(),c.confirmation()));
        }
        if(items.stream().map(SiteMaterial::asset).distinct().count()!=items.size())throw conflict();
        return new SiteEvidence(copy.title(),copy.body(),copy.contentDigest(),items);
    }
    private static SiteMaterial siteMaterial(java.sql.ResultSet r,int col,int position)throws java.sql.SQLException{
        var id=r.getString(col);var version=r.getLong(col+1);var original=r.getString(col+2);
        var png=HexFormat.of().formatHex(r.getBytes(col+3));
        if(!uuid(id)||version<1||!sha(original)||original.equals(png))throw conflict();
        return new SiteMaterial(id,version,original,png,position);
    }

    boolean hasSiteRight(SiteApproval a,SiteEvidence proof,int pos){
        var c=a.consent();var d=a.decision();var id=pos==0?d.body():pos==1?d.image():d.second();
        if(!uuid(id))return false;
        String hash;
        if(pos==0)hash=proof.contentDigest();
        else if(d.second()==null)hash=proof.pictures().get(0).originalHash();
        else{
            var material=proof.pictures().get(pos-1);
            String column=pos==1?"candidate_a_id":"candidate_b_id";
            var candidate=one(jdbc.queryForList("SELECT "+column+" FROM marketing_trade_image_group_evidence WHERE group_id=?",
                    String.class,c.packet()));
            hash=DepartmentPublicationAuthority.frozenGroupImagePart(c.frozen(),pos,candidate,material.asset(),
                    material.version(),material.originalHash(),material.pngHash());
        }
        var right=rightOptional(id).orElseThrow(MarketingHrInternalCaseMq::conflict);
        return usable(right,c,partLabel(pos),hash)&&(d.second()==null||right.reviewer()==d.reviewer());
    }

    byte[] siteImage(SiteApproval a,SiteMaterial m){
        var c=a.consent();
        String sql=a.decision().second()==null
                ?"SELECT preview_png FROM marketing_trade_image_review_packet WHERE packet_id=? AND draft_id=? AND revision=? AND actor_user_id=?"
                :"SELECT preview_"+(m.position()==1?"a":"b")+"_png FROM marketing_trade_image_group_evidence WHERE group_id=? AND draft_id=? AND revision=? AND actor_user_id=?";
        byte[] png=one(jdbc.query(sql,(r,n)->r.getBytes(1),c.packet(),c.draft(),c.revision(),c.author()));
        if(png==null||png.length<45||!AuthzCanonicalHash.bodyHash(png).equals(m.pngHash()))throw conflict();
        return png;
    }

    private List<Decision> decisions(String packet){
        return jdbc.query("""
            SELECT decision_id,packet_id,reviewer_id,body_right_id,image_right_id,target_digest,
                 second_image_right_id,listing_source_proof_id,group_approved_ms
              FROM marketing_hr_internal_case_mq_approval WHERE packet_id=? FOR UPDATE
            """,(r,n)->new Decision(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5),r.getString(6),
                r.getString(7),r.getString(8),r.getObject(9,Long.class)),packet);
    }
    private Optional<Right> rightOptional(String id){
        var rows=jdbc.query("""
            SELECT right_id,packet_id,part,part_hash,reviewer_id,evidence_ref,expires_epoch,revoked_epoch
              FROM marketing_hr_internal_case_mq_right WHERE right_id=? FOR UPDATE
            """,(r,n)->new Right(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),
                r.getString(6),r.getLong(7),r.getObject(8,Long.class)),id);
        if(rows.size()>1)throw conflict();
        return rows.stream().findFirst();
    }
    private List<Right> rights(String body,String image,TradeCaseImageRightSubject.Subject s,Consent c){
        // 固定原件锁序；任一当下撤回、过期或被替换都不沿用旧批准。
        boolean order=body.compareTo(image)<0;
        var a=rightOptional(order?body:image).orElseThrow(MarketingHrInternalCaseMq::denied);
        var b=rightOptional(order?image:body).orElseThrow(MarketingHrInternalCaseMq::denied);
        var x=order?a:b;var y=order?b:a;
        if(!usable(x,c,"BODY",s.bodyHash())||!usable(y,c,"IMAGE",s.imageHash()))throw denied();
        return List.of(x,y);
    }
    private static boolean usable(Right r,Consent c,String kind,String hash){
        return r.packet().equals(c.packet())&&r.part().equals(kind)&&r.hash().equals(hash)&&r.reviewer()>0
            &&r.reviewer()!=c.author()&&r.revoked()==null&&r.expiry()>now();
    }

    private Consent readConsent(String packet,boolean lock){
        return one(jdbc.query("""
            SELECT packet_id,draft_id,draft_revision,confirmation_id,frozen_hash,preview_hash,company_id,author_user_id,
                original_store_id,original_broker_id,department_id,operator_user_id,auth_hash
              FROM marketing_hr_internal_case_mq_consent WHERE packet_id=?
            """+(lock?" FOR UPDATE":""),(r,n)->new Consent(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),
                r.getString(5),r.getString(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getLong(11),r.getLong(12),r.getString(13)),packet));
    }
    private Consent consent(CaseImageTarget t,long company,long department,TradeCaseImageRightSubject.Subject subject){
        var c=readConsent(t.packetId(),true);
        if(c.company()!=company||c.department()!=department||c.author()!=subject.owner()||c.author()==c.operator()
                ||!t.draftId().equals(c.draft())||t.revision()!=c.revision()||!t.previewSha256().equals(c.preview())
                ||!subject.frozenHash().equals(c.frozen())||!sha(c.auth())||!c.confirmation().matches("mtv-"+UUID))throw denied();
        return c;
    }
    private TradeCaseImageRightSubject.Subject subject(CaseImageTarget t){
        if(t==null||t.revision()<1||!sha(t.previewSha256())||t.draftId()==null||!t.draftId().matches("mtd-"+UUID)
                ||t.packetId()==null||!t.packetId().matches("mtp-"+UUID))throw invalid();
        var s=subjects.lock(t.draftId(),t.packetId(),t.revision(),t.previewSha256(),true);
        if(s==null)throw denied();
        return s;
    }
    private Scope scope(String op){
        AuthzRequestScope.requireOperation(op);
        var signed=AuthzRequestScope.requireCurrent();var c=signed.context();var b=AuthzRequestScope.requireOriginalIngress().binding();
        var company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if(company==null||company<1||!company.equals(c.companyId())||!"gateway".equals(b.callerService())
                ||!"marketing-content-service".equals(b.audience())||!b.originalPath().equals(b.targetPath())
                ||!b.query().isEmpty()||b.runId()!=null||b.sessionId()!=null)throw denied();
        return new Scope(AuthzRequestScope.actorId(),company,c.departmentId(),c.orgStoreId(),c.businessIdentities().get("BROKER"),
                AuthzCanonicalHash.signedResponseHash(signed));
    }
    private Scope departmentScope(String op,long dept){
        var c=scope(op);
        if(!Long.valueOf(dept).equals(c.department())||c.store()!=null)throw denied();
        return c;
    }
    private void tx(){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw denied();
    }
    private static String decisionDigest(Consent c,long reviewer,List<Right> parts){
        return digest("hr-internal-case-mq-approval:v1",c.packet(),c.draft(),c.revision(),c.confirmation(),c.frozen(),c.preview(),
            c.company(),c.author(),c.department(),c.operator(),c.auth(),reviewer,parts.get(0).id(),parts.get(0).expiry(),
            parts.get(1).id(),parts.get(1).expiry());
    }
    static String digest(Object... values){
        return HrHandoffCompletionEvidence.digest(Arrays.stream(values).map(Object::toString).collect(java.util.stream.Collectors.joining("\n")));
    }
    private static String key(String action,long dept,long who,String request){
        return java.util.UUID.nameUUIDFromBytes(("hr-internal-case-mq:"+action+":v1\n"+dept+"\n"+who+"\n"+request)
            .getBytes(StandardCharsets.UTF_8)).toString();
    }
    private static void validateDepartment(long dept,long targetRevision){
        // 本版以公司内已签入的真实部门 ID 作为内部路由，不重用外部账号号段的语义。未配置该版本不回退。
        if(dept<1||targetRevision!=1)throw invalid();
    }
    private static long now(){return Instant.now().getEpochSecond();}
    private static void namedKey(String k){if(k==null||!k.matches("[A-Za-z0-9_-]{1,96}"))throw invalid();}
    private static boolean uuid(String x){return x!=null&&x.matches(UUID);}
    private static boolean sha(String x){return x!=null&&x.matches("[a-f0-9]{64}");}
    private static <T> T one(List<T> xs){if(xs.size()!=1)throw denied();return xs.get(0);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
