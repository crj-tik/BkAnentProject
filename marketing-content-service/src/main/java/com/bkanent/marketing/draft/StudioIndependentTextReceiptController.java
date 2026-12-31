package com.bkanent.marketing.draft;
import com.bkanent.common.authz.*;
import com.bkanent.common.model.ApiResponse;
import java.util.*;
import java.nio.charset.StandardCharsets;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** 两个原单精确回读；未授权不返回历史回执，不投影正文或推断发布成功。 */
@RestController
@ConditionalOnProperty(name="marketing.studio-v3.independent-text-enabled",havingValue="true")
public class StudioIndependentTextReceiptController {
    static final String WRITE="marketing.draft.write.own",PUBLISH="marketing.campaign.publish";
    private static final String ROOT=IndependentTextReviewController.ROOT+"/receipts/";
    private final JdbcTemplate db;
    public StudioIndependentTextReceiptController(JdbcTemplate db){this.db=db;}
    @GetMapping(ROOT+"submissions/{reviewId}") @Transactional(readOnly=true)
    public ResponseEntity<ApiResponse<IndependentTextReviewController.Submission>> review(
            @PathVariable("workId") String work,@PathVariable("revision") String revision,@PathVariable("sha256") String sha,
            @PathVariable("reviewId") String id){
        var ref=IndependentTextReviewController.reference(work,revision,sha);id=IndependentTextDepartmentApplicationController.uuid(id);
        var actor=IndependentTextReviewController.signed(WRITE,"GET",ref.path()+"/receipts/submissions/"+id,new byte[0]);
        return ok(reviewReceipt(ref,actor,id,null));
    }
    @GetMapping(ROOT+"department-applications/{applicationId}") @Transactional(readOnly=true)
    public ResponseEntity<ApiResponse<IndependentTextDepartmentApplicationController.Receipt>> department(
            @PathVariable("workId") String work,@PathVariable("revision") String revision,@PathVariable("sha256") String sha,
            @PathVariable("applicationId") String id){
        var ref=IndependentTextReviewController.reference(work,revision,sha);id=IndependentTextDepartmentApplicationController.uuid(id);
        var actor=IndependentTextDepartmentApplicationController.actor("GET",ref.path()+"/receipts/department-applications/"+id,new byte[0]);
        return ok(applicationReceipt(ref,actor,id,null));
    }
    IndependentTextReviewController.Submission reviewReceipt(IndependentTextReviewController.Ref r,IndependentTextReviewController.Actor a,String id,String command){
        AuthzRequestScope.requireOperation(WRITE);
        var row=only(db.query("""
            SELECT q.review_id,q.submit_command_id,d.original_title,d.original_text FROM marketing_independent_text_review q
            JOIN marketing_independent_text_draft d ON d.work_id=q.work_id AND d.company_id=q.company_id
             AND d.actor_user_id=q.actor_user_id AND d.revision_no=q.original_revision AND d.content_sha256=q.original_sha256
             AND d.origin_evidence='DECLARED_ORIGINAL_TEXT'
            WHERE q.work_id=? AND q.company_id=? AND q.actor_user_id=? AND q.original_revision=? AND q.original_sha256=?
            """,(rs,n)->{checkText(r,rs.getString(3),rs.getString(4));return new Review(rs.getString(1),rs.getString(2));},
            r.work(),a.company(),a.user(),r.revision(),r.digest()));
        require(id,row.id());if(command!=null)require(command,row.command());AuthzRequestScope.requireOperation(WRITE);
        return new IndependentTextReviewController.Submission(UUID.fromString(row.id()),r.work(),r.revision(),r.digest(),"SUBMITTED");
    }
    IndependentTextDepartmentApplicationController.Receipt applicationReceipt(IndependentTextReviewController.Ref r,IndependentTextDepartmentApplicationController.Actor a,String id,String command){
        AuthzRequestScope.requireOperation(PUBLISH);
        // 目前仍属于原公司、原部门及目标授权版本才能回看这份申请。
        var row=only(db.query("""
            SELECT p.application_id,p.decision_id,p.command_id,p.accepted_ms,d.original_title,d.original_text FROM marketing_independent_text_department_application p
            JOIN marketing_independent_text_draft d ON d.work_id=p.work_id AND d.company_id=p.company_id
             AND d.actor_user_id=p.actor_user_id AND d.revision_no=p.original_revision AND d.content_sha256=p.original_sha256
             AND d.origin_evidence='DECLARED_ORIGINAL_TEXT'
            JOIN marketing_independent_text_review q ON q.review_id=p.review_id AND q.work_id=p.work_id AND q.company_id=p.company_id
             AND q.actor_user_id=p.actor_user_id AND q.original_revision=p.original_revision AND q.original_sha256=p.original_sha256
            JOIN marketing_independent_text_review_decision v ON v.review_id=q.review_id AND v.decision_id=p.decision_id
             AND v.company_id=p.company_id AND v.reviewer_user_id=p.actor_user_id AND v.decision_code='APPROVE'
            JOIN marketing_independent_text_department_target t ON t.target_id=p.target_id AND t.company_id=p.company_id
             AND t.department_id=p.department_id AND t.target_version=p.target_version AND t.active=1
            JOIN marketing_independent_text_department_grant g ON g.target_id=t.target_id AND g.actor_user_id=p.actor_user_id
             AND g.target_version=p.target_version AND g.grant_version=p.grant_version AND g.credential_epoch=p.credential_epoch AND g.active=1
            WHERE p.work_id=? AND p.original_revision=? AND p.original_sha256=? AND p.company_id=? AND p.department_id=? AND p.actor_user_id=? AND p.credential_epoch=?
            """,(rs,n)->{checkText(r,rs.getString(5),rs.getString(6));return new App(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4));},
            r.work(),r.revision(),r.digest(),a.company(),a.department(),a.user(),a.epoch()));
        require(id,row.id());if(command!=null)require(command,row.command());AuthzRequestScope.requireOperation(PUBLISH);
        return new IndependentTextDepartmentApplicationController.Receipt(UUID.fromString(row.id()),UUID.fromString(r.work()),r.revision(),r.digest(),
                UUID.fromString(row.decision()),"ACCEPTED",row.at());
    }
    private static void checkText(IndependentTextReviewController.Ref r,String title,String text){
        if(title==null||text==null||!r.digest().equals(AuthzCanonicalHash.bodyHash((title.length()+":"+title+text).getBytes(StandardCharsets.UTF_8))))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }
    private static void require(String expected,String actual){if(expected==null||!expected.equals(actual))throw denied();}
    static <T>T only(List<T> rows){if(rows.size()!=1)throw denied();return rows.get(0);}
    static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static <T>ResponseEntity<ApiResponse<T>> ok(T x){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(x));}
    private record Review(String id,String command){}
    private record App(String id,String decision,String command,long at){}
}
