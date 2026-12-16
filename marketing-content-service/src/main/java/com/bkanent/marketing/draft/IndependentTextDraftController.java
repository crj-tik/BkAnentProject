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
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 私有独立文字原稿；不开放申请、审核、对外发布或权利认定。 */
@RestController
@ConditionalOnProperty(prefix="marketing.independent-text-draft-v1", name="enabled", havingValue="true")
public class IndependentTextDraftController {
    static final String PATH = "/marketing/drafts/independent-text/v1/";
    private static final String WRITE = "marketing.draft.write.own";
    private static final ObjectReader INPUT = new ObjectMapper().readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final Pattern EXTERNAL = Pattern.compile("(?iu)(?:\\b(?:https?|ftp|file|data|s3):|\\bwww\\.|<\\s*/?[a-z][^>]*>)");
    private final JdbcTemplate jdbc;

    public IndependentTextDraftController(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @PutMapping(path=PATH + "{commandId}", consumes="application/json")
    @Transactional(rollbackFor=Exception.class)
    public ApiResponse<Receipt> create(@PathVariable(name="commandId") String commandId, @RequestBody byte[] bytes) {
        var auth = AuthzRequestScope.requireCurrent();
        AuthzRequestScope.requireOperation(WRITE);
        long actor = AuthzRequestScope.actorId();
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (actor <= 0 || company == null || company <= 0 || !company.equals(auth.context().companyId())) throw denied();
        // 正文、URI 与本人写点只认同一次 Gateway 签入，不采纳客户端声明的身份或来源。
        var binding = AuthzRequestScope.requireOriginalIngress().binding();
        var target = PATH + canonicalUuid(commandId);
        if (!"gateway".equals(binding.callerService()) || !"marketing-content-service".equals(binding.audience())
                || !"PUT".equals(binding.method()) || !target.equals(binding.originalPath()) || !target.equals(binding.targetPath())
                || !binding.query().isEmpty() || bytes == null || bytes.length > 24_000
                || !AuthzCanonicalHash.bodyHash(bytes).equals(binding.bodyHash())) throw denied();
        var text = parse(bytes);
        // 文本禁止制表符以外的控制字符；分隔符不会和原字段发生歧义。
        var digest = AuthzCanonicalHash.bodyHash((text.title().length()+":"+text.title()+text.text()).getBytes(StandardCharsets.UTF_8));
        var work = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO marketing_independent_text_draft(work_id,company_id,actor_user_id,command_id,revision_no,
                    original_title,original_text,content_sha256,origin_evidence,ingress_binding_sha256,signed_scope_sha256,recorded_ms)
                VALUES (?,?,?,?,1,?,?,?,'DECLARED_ORIGINAL_TEXT',?,?,?)
                ON DUPLICATE KEY UPDATE work_id=work_id
                """, work.toString(), company, actor, commandId, text.title(), text.text(), digest,
                AuthzCanonicalHash.requestBindingHash(binding), AuthzCanonicalHash.signedResponseHash(auth), Instant.now().toEpochMilli());
        var result = jdbc.queryForObject("""
                SELECT work_id,revision_no,content_sha256 FROM marketing_independent_text_draft
                WHERE company_id=? AND actor_user_id=? AND command_id=? FOR UPDATE
                """, (r,n) -> new Receipt(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3)),company,actor,commandId);
        if (result == null || !digest.equals(result.contentSha256())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        // 同键取原回执，始终复核短权；存证仅承认本站本人声明，不是版权或用权证明。
        AuthzRequestScope.requireOperation(WRITE);
        return ApiResponse.ok(result);
    }

    static Text parse(byte[] raw) {
        try {
            var node = (JsonNode) INPUT.readValue(raw);
            if (!node.isObject() || node.size()!=2 || !node.path("title").isTextual() || !node.path("text").isTextual()) throw invalid();
            return new Text(plain(node.path("title").textValue(),160,false),plain(node.path("text").textValue(),5000,true));
        } catch (IOException malformed) {
            // 不把解析异常里的原用户文字放进响应或日志。
            throw invalid();
        }
    }

    private static String plain(String value, int limit, boolean multiline) {
        if (value.isBlank() || value.length()>limit || EXTERNAL.matcher(value).find()
                || value.codePoints().anyMatch(c -> Character.isISOControl(c) && !(multiline && (c=='\n' || c=='\t'))
                || c>=Character.MIN_SURROGATE && c<=Character.MAX_SURROGATE)) throw invalid();
        return value;
    }

    private static String canonicalUuid(String value) {
        try {
            if (UUID.fromString(value).toString().equals(value)) return value;
        } catch (IllegalArgumentException malformed) { /* 按统一错误码拒绝，不泄露请求内容。 */ }
        throw invalid();
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    record Text(String title,String text) {}
    public record Receipt(UUID workId,long revision,String contentSha256) {}
}
