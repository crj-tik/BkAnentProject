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
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 默认关闭的本人独立原文送审、查阅和显式决定；没有申请或投递动作。 */
@RestController
@ConditionalOnProperty(prefix="marketing.independent-text-review-v1", name="enabled", havingValue="true")
public class IndependentTextReviewController {
    static final String ROOT = IndependentTextDraftController.PATH + "{workId}/reviews/{revision}/{sha256}";
    private static final String WRITE = "marketing.draft.write.own";
    private static final String REVIEW = "marketing.draft.review.own";
    private static final ObjectReader INPUT = new ObjectMapper().readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final JdbcTemplate jdbc;

    public IndependentTextReviewController(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @PutMapping(path=ROOT+"/submissions/{commandId}", consumes="application/json")
    @Transactional(rollbackFor=Exception.class)
    public ResponseEntity<ApiResponse<Submission>> submit(@PathVariable(name="workId") String workId,
            @PathVariable(name="revision") String revision, @PathVariable(name="sha256") String sha256,
            @PathVariable(name="commandId") String commandId, @RequestBody byte[] body) {
        var original = reference(workId,revision,sha256);
        var key = uuid(commandId);
        var actor = signed(WRITE,"PUT",original.path()+"/submissions/"+key,body);
        if (!object(body).isEmpty()) throw invalid();
        return submitVerified(original,key,actor);
    }

    // 送审复用原稿锁与原命令账；委托没有写审核决定的路径。
    ResponseEntity<ApiResponse<Submission>> submitVerified(Ref original,String key,Actor actor) {
        AuthzRequestScope.requireOperation(WRITE);
        var work = work(original,actor,true);
        UUID generated = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO marketing_independent_text_review(review_id,work_id,company_id,actor_user_id,original_revision,
                    original_sha256,submit_command_id,submit_scope_sha256,submitted_ms)
                VALUES (?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE review_id=review_id
                """,generated.toString(),original.work(),actor.company(),actor.user(),original.revision(),original.digest(),
                key,actor.scopeHash(),Instant.now().toEpochMilli());
        var review = packet(original,actor,null);
        if (!key.equals(review.submitKey())) throw conflict();
        if (!work.digest().equals(review.digest())) throw conflict();
        AuthzRequestScope.requireOperation(WRITE);
        return noStore(new Submission(UUID.fromString(review.id()),original.work(),original.revision(),original.digest(),"SUBMITTED"));
    }

    @GetMapping(path=ROOT+"/packets/{reviewId}")
    @Transactional(readOnly=true)
    public ResponseEntity<ApiResponse<PacketView>> view(@PathVariable(name="workId") String workId,
            @PathVariable(name="revision") String revision,@PathVariable(name="sha256") String sha256,
            @PathVariable(name="reviewId") String reviewId) {
        var original = reference(workId,revision,sha256);
        var review = uuid(reviewId);
        var actor = signed(REVIEW,"GET",original.path()+"/packets/"+review,new byte[0]);
        var work = work(original,actor,false);
        var packet = packet(original,actor,review);
        // 原文只在本人仍有审核点且同案仍待审时作独立查阅，不出现在写回执中。
        if (decisionFor(packet) != null) throw denied();
        AuthzRequestScope.requireOperation(REVIEW);
        return noStore(new PacketView(UUID.fromString(packet.id()),original.work(),original.revision(),original.digest(),
                "DECLARED_ORIGINAL_TEXT",work.title(),work.text()));
    }

    @PutMapping(path=ROOT+"/packets/{reviewId}/decisions/{commandId}", consumes="application/json")
    @Transactional(rollbackFor=Exception.class)
    public ResponseEntity<ApiResponse<Receipt>> decide(@PathVariable(name="workId") String workId,
            @PathVariable(name="revision") String revision,@PathVariable(name="sha256") String sha256,
            @PathVariable(name="reviewId") String reviewId,@PathVariable(name="commandId") String commandId,@RequestBody byte[] body) {
        var original = reference(workId,revision,sha256);
        var review = uuid(reviewId);
        var key = uuid(commandId);
        var actor = signed(REVIEW,"PUT",original.path()+"/packets/"+review+"/decisions/"+key,body);
        var input = readDecision(body);
        var commandHash = AuthzCanonicalHash.bodyHash((input.kind()+"\n"+input.reason()).getBytes(StandardCharsets.UTF_8));
        work(original,actor,true);
        var packet = packet(original,actor,review);
        // 与送审同顺序锁原稿，同一审核包只容一份决定；重复请求不刷新原始身份或时点。
        var existing = decisionFor(packet);
        if (existing == null) {
            jdbc.update("""
                    INSERT INTO marketing_independent_text_review_decision(review_id,decision_id,company_id,reviewer_user_id,
                        decision_command_id,decision_code,return_reason,command_sha256,decided_scope_sha256,decided_ms)
                    VALUES (?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE decision_id=decision_id
                    """,packet.id(),UUID.randomUUID().toString(),actor.company(),actor.user(),key,input.kind(),
                    input.reason(),commandHash,actor.scopeHash(),Instant.now().toEpochMilli());
            existing = decisionFor(packet);
        }
        if (existing == null || !key.equals(existing.key()) || !commandHash.equals(existing.digest())) throw conflict();
        AuthzRequestScope.requireOperation(REVIEW);
        return noStore(new Receipt(UUID.fromString(existing.id()),UUID.fromString(packet.id()),original.work(),
                original.revision(),original.digest(),existing.kind(),existing.at()));
    }

    private Work work(Ref ref, Actor actor, boolean lock) {
        var rows = jdbc.query("""
                SELECT revision_no,content_sha256,original_title,original_text
                FROM marketing_independent_text_draft WHERE work_id=? AND company_id=? AND actor_user_id=?
                  AND origin_evidence='DECLARED_ORIGINAL_TEXT'
                """+(lock?" FOR UPDATE":""),(r,n)->new Work(r.getLong(1),r.getString(2),r.getString(3),r.getString(4)),
                ref.work(),actor.company(),actor.user());
        if (rows.size()!=1) throw denied();
        var work = rows.get(0);
        var bytes=(work.title().length()+":"+work.title()+work.text()).getBytes(StandardCharsets.UTF_8);
        if (work.revision()!=ref.revision() || !ref.digest().equals(work.digest())
                || !ref.digest().equals(AuthzCanonicalHash.bodyHash(bytes))) throw conflict();
        return work;
    }

    private Packet packet(Ref ref, Actor actor, String exactId) {
        var rows=jdbc.query("""
                SELECT review_id,submit_command_id,original_sha256,original_revision
                FROM marketing_independent_text_review WHERE work_id=? AND company_id=? AND actor_user_id=?
                """,(r,n)->new Packet(r.getString(1),r.getString(2),r.getString(3),r.getLong(4)),
                ref.work(),actor.company(),actor.user());
        if (rows.size()!=1) throw (exactId==null ? conflict() : denied());
        var packet=rows.get(0);
        if (exactId!=null && !exactId.equals(packet.id())) throw denied();
        if (packet.revision()!=ref.revision() || !ref.digest().equals(packet.digest())) throw conflict();
        return packet;
    }

    private Done decisionFor(Packet packet) {
        return jdbc.query("""
                SELECT decision_id,decision_command_id,command_sha256,decision_code,decided_ms
                FROM marketing_independent_text_review_decision WHERE review_id=?
                """,(r,n)->new Done(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5)),
                packet.id()).stream().findFirst().orElse(null);
    }

    static Actor signed(String operation,String method,String path,byte[] body) {
        var auth=AuthzRequestScope.requireCurrent();
        AuthzRequestScope.requireOperation(operation);
        var binding=AuthzRequestScope.requireOriginalIngress().binding();
        var actor=AuthzRequestScope.actorId();
        var company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (actor<=0 || company==null || company<=0 || !company.equals(auth.context().companyId())
                || !"gateway".equals(binding.callerService()) || !"marketing-content-service".equals(binding.audience())
                || !method.equals(binding.method()) || !path.equals(binding.originalPath()) || !path.equals(binding.targetPath())
                || !binding.query().isEmpty() || body==null || body.length>4096
                || !AuthzCanonicalHash.bodyHash(body).equals(binding.bodyHash())) throw denied();
        return new Actor(company,actor,AuthzCanonicalHash.signedResponseHash(auth));
    }

    static Ref reference(String work,String revision,String digest) {
        if (!revision.matches("[1-9][0-9]{0,17}") || !digest.matches("[a-f0-9]{64}")) throw invalid();
        return new Ref(uuid(work),Long.parseLong(revision),digest);
    }

    private static String uuid(String raw) {
        try { if (UUID.fromString(raw).toString().equals(raw)) return raw; }
        catch (IllegalArgumentException malformed) { /* 不回显输入。 */ }
        throw invalid();
    }

    static Input readDecision(byte[] bytes) {
        var n=object(bytes);
        if (!n.path("decision").isTextual()) throw invalid();
        var code=n.path("decision").textValue();
        if ("APPROVE".equals(code) && n.size()==1) return new Input(code,"");
        if (!"RETURN_FOR_CHANGES".equals(code) || n.size()!=2 || !n.path("reason").isTextual()) throw invalid();
        var reason=n.path("reason").textValue();
        if (reason.isBlank() || reason.length()>240 || reason.chars().anyMatch(Character::isISOControl)) throw invalid();
        return new Input(code,reason);
    }

    private static JsonNode object(byte[] body) {
        try {
            var parsed=(JsonNode)INPUT.readValue(body);
            if (!parsed.isObject()) throw invalid();
            return parsed;
        } catch (IOException malformed) { throw invalid(); }
    }

    private static <T> ResponseEntity<ApiResponse<T>> noStore(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(value));
    }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    record Actor(long company,long user,String scopeHash) {}
    record Ref(String work,long revision,String digest) {
        String path() { return IndependentTextDraftController.PATH+work+"/reviews/"+revision+"/"+digest; }
    }
    record Work(long revision,String digest,String title,String text) {
        @Override public String toString() { return "Work[REDACTED]"; }
    }
    record Packet(String id,String submitKey,String digest,long revision) {}
    record Done(String id,String key,String digest,String kind,long at) {}
    record Input(String kind,String reason) {
        @Override public String toString() { return "Input[REDACTED]"; }
    }
    public record Submission(UUID reviewId,String workId,long revision,String contentSha256,String outcome) {}
    public record PacketView(UUID reviewId,String workId,long revision,String contentSha256,String origin,String title,String text) {
        @Override public String toString() { return "PacketView[REDACTED]"; }
    }
    public record Receipt(UUID decisionId,UUID reviewId,String workId,long revision,String contentSha256,String outcome,long decidedMs) {}
}
