package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.model.ApiResponse;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 只受理本人已审原文的部门站内申请，默认关闭，不创建发布计划或消息。 */
@RestController
@ConditionalOnProperty(prefix="marketing.independent-text-department-application-v1", name="enabled", havingValue="true")
public class IndependentTextDepartmentApplicationController {
    static final String PATH=IndependentTextReviewController.ROOT+"/packets/{reviewId}/decisions/{decisionId}/department-applications/{commandId}";
    private static final String OPERATION="marketing.campaign.publish";
    private static final ObjectReader INPUT=new ObjectMapper().readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final JdbcTemplate jdbc;

    public IndependentTextDepartmentApplicationController(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    @PutMapping(path=PATH, consumes="application/json")
    @Transactional(rollbackFor=Exception.class)
    public ResponseEntity<ApiResponse<Receipt>> accept(@PathVariable(name="workId") String workId,
            @PathVariable(name="revision") String revision,@PathVariable(name="sha256") String sha256,
            @PathVariable(name="reviewId") String reviewId,@PathVariable(name="decisionId") String decisionId,
            @PathVariable(name="commandId") String commandId,@RequestBody byte[] body) {
        String work=uuid(workId), review=uuid(reviewId), decision=uuid(decisionId), command=uuid(commandId);
        if (!"1".equals(revision) || !sha256.matches("[a-f0-9]{64}")) throw invalid();
        String path=IndependentTextDraftController.PATH+work+"/reviews/"+revision+"/"+sha256+"/packets/"+review
                +"/decisions/"+decision+"/department-applications/"+command;
        var actor=actor(path,body);
        requireConfirmation(body);
        return acceptVerified(work,revision,sha256,review,decision,command,actor);
    }
    // 只登记原部门申请，不批准原文，不调用最终入队接口。
    ResponseEntity<ApiResponse<Receipt>> acceptVerified(String work,String revision,String sha256,String review,String decision,String command,Actor actor) {
        AuthzRequestScope.requireOperation(OPERATION);
        var input=new Evidence(work,Long.parseLong(revision),sha256,review,decision);
        // 锁顺序与送审/审核一致，先本人稿再原审批，防止读取到与原稿不一致的事实。
        var drafts=jdbc.query("""
                SELECT revision_no,content_sha256,original_title,original_text FROM marketing_independent_text_draft WHERE work_id=?
                  AND company_id=? AND actor_user_id=? AND origin_evidence='DECLARED_ORIGINAL_TEXT' FOR UPDATE
                """, (r,n)->new Edition(r.getLong(1),r.getString(2),r.getString(3),r.getString(4)),work,actor.company(),actor.user());
        var edition=only(drafts);
        var frozen=AuthzCanonicalHash.bodyHash((edition.title().length()+":"+edition.title()+edition.text()).getBytes(StandardCharsets.UTF_8));
        if (edition.revision()!=input.revision() || !sha256.equals(edition.hash()) || !sha256.equals(frozen)) throw conflict();
        var approvals=jdbc.query("""
                SELECT r.review_id,d.decision_id FROM marketing_independent_text_review r
                JOIN marketing_independent_text_review_decision d ON d.review_id=r.review_id
                WHERE r.work_id=? AND r.review_id=? AND r.company_id=? AND r.actor_user_id=?
                  AND r.original_revision=? AND r.original_sha256=? AND d.decision_id=?
                  AND d.company_id=r.company_id AND d.reviewer_user_id=r.actor_user_id
                  AND d.decision_code='APPROVE' FOR UPDATE
                """, (r,n)->r.getString(1),work,review,actor.company(),actor.user(),input.revision(),sha256,decision);
        only(approvals);
        // 仅唯一受签部门能定位目标。通用发布点、作者和管理员都不是目标授权。
        var target=only(jdbc.query("""
                SELECT target_id,target_version FROM marketing_independent_text_department_target
                WHERE company_id=? AND department_id=? AND active=1 FOR UPDATE
                """,(r,n)->new Target(r.getString(1),r.getLong(2)),actor.company(),actor.department()));
        var grant=only(jdbc.query("""
                SELECT grant_version FROM marketing_independent_text_department_grant
                WHERE target_id=? AND actor_user_id=? AND target_version=? AND credential_epoch=? AND active=1 FOR UPDATE
                """,(r,n)->r.getLong(1),target.id(),actor.user(),target.version(),actor.epoch()));
        // 原键同体只读原回执。新权限版本不覆写旧受理，旧原稿也不会再生成一份申请。
        AuthzRequestScope.requireOperation(OPERATION);
        jdbc.update("""
                INSERT INTO marketing_independent_text_department_application
                  (application_id,work_id,original_revision,original_sha256,review_id,decision_id,company_id,department_id,
                   actor_user_id,target_id,target_version,grant_version,credential_epoch,command_id,command_sha256,scope_sha256,accepted_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE application_id=application_id
                """,UUID.randomUUID().toString(),work,input.revision(),sha256,review,decision,actor.company(),actor.department(),
                actor.user(),target.id(),target.version(),grant,actor.epoch(),command,actor.bodyHash(),actor.scopeHash(),System.currentTimeMillis());
        var rows=jdbc.query("""
                SELECT application_id,work_id,original_revision,original_sha256,review_id,decision_id,department_id,
                       target_id,target_version,grant_version,credential_epoch,command_sha256,accepted_ms
                FROM marketing_independent_text_department_application
                WHERE company_id=? AND actor_user_id=? AND command_id=? FOR UPDATE
                """,(r,n)->new Stored(r.getString(1),
                    new Evidence(r.getString(2),r.getLong(3),r.getString(4),r.getString(5),r.getString(6)),r.getLong(7),
                    new Target(r.getString(8),r.getLong(9)),r.getLong(10),r.getLong(11),r.getString(12),r.getLong(13)),
                actor.company(),actor.user(),command);
        if (rows.size()!=1) throw conflict();
        var stored=rows.get(0);
        if (!stored.evidence().equals(input) || stored.department()!=actor.department() || !stored.target().equals(target)
                || stored.grant()!=grant || stored.epoch()!=actor.epoch() || !stored.bodyHash().equals(actor.bodyHash())) throw conflict();
        AuthzRequestScope.requireOperation(OPERATION);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(new Receipt(
                UUID.fromString(stored.id()),UUID.fromString(work),input.revision(),sha256,UUID.fromString(decision),"ACCEPTED",stored.at())));
    }

    static void requireConfirmation(byte[] body) {
        try {
            var node=(JsonNode)INPUT.readValue(body);
            if (!node.isObject() || node.size()!=1 || !node.path("confirm").isBoolean() || !node.path("confirm").booleanValue())
                throw invalid();
        } catch (IOException malformed) {
            throw invalid();
        }
    }

    static Actor actor(String path, byte[] body) {return actor("PUT",path,body);}
    static Actor actor(String method,String path, byte[] body) {
        AuthzRequestScope.requireOperation(OPERATION);
        var response=AuthzRequestScope.requireCurrent();
        var ctx=response.context();
        var binding=AuthzRequestScope.requireOriginalIngress().binding();
        var company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        var department=AuthzRequestScope.businessIdentity(AuthzContract.DEPARTMENT_IDENTITY);
        long user=AuthzRequestScope.actorId();
        if (company==null || company<=0 || department==null || department<=0 || user<=0 || ctx.credentialEpoch()<=0
                || !Objects.equals(company,ctx.companyId()) || !Objects.equals(department,ctx.departmentId())
                || !"gateway".equals(binding.callerService()) || !"marketing-content-service".equals(binding.audience())
                || !method.equals(binding.method()) || !path.equals(binding.originalPath()) || !path.equals(binding.targetPath())
                || !binding.query().isEmpty() || body==null || body.length>64
                || !AuthzCanonicalHash.bodyHash(body).equals(binding.bodyHash())) throw denied();
        return new Actor(company,department,user,ctx.credentialEpoch(),binding.bodyHash(),AuthzCanonicalHash.signedResponseHash(response));
    }

    private static <T> T only(List<T> rows) {
        if (rows.size()!=1) throw denied();
        return rows.get(0);
    }

    static String uuid(String raw) {
        try { if (UUID.fromString(raw).toString().equals(raw)) return raw; }
        catch (IllegalArgumentException malformed) { /* 不回显用户输入。 */ }
        throw invalid();
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    record Actor(long company,long department,long user,long epoch,String bodyHash,String scopeHash) {}
    private record Edition(long revision,String hash,String title,String text) {
        @Override public String toString() { return "Edition[受限]"; }
    }
    private record Evidence(String work,long revision,String hash,String review,String decision) {}
    private record Target(String id,long version) {}
    private record Stored(String id,Evidence evidence,long department,Target target,long grant,long epoch,String bodyHash,long at) {}
    public record Receipt(UUID applicationId,UUID workId,long revision,String contentSha256,UUID decisionId,String outcome,long acceptedMs) {}
}
