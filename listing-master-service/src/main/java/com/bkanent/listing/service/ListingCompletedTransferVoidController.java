package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.model.ApiResponse;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.Clock;
import java.util.UUID;

import static com.bkanent.listing.service.ListingCompletedTransferVoidLedger.Action.CONFIRM;
import static com.bkanent.listing.service.ListingCompletedTransferVoidLedger.Action.INITIATE;

@RestController
@ConditionalOnProperty(prefix = "listing.transfer-review", name = "void-enabled", havingValue = "true")
@RequestMapping(ListingCompletedTransferVoidController.ROOT)
public class ListingCompletedTransferVoidController {
    static final String ROOT = "/listings/{id}/signing/registrations/{signingId}/transfer-review/completion/{completionId}/void";
    private final ObjectMapper json;
    private final ListingCompletedTransferVoidLedger ledger;

    public ListingCompletedTransferVoidController(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                                  ListingSigningCurrentVersionService listing, ObjectMapper json,ListingTransferVoidEffect effect,ListingTransferReviewQueueService reviewScope) {
        this.json = json;
        this.ledger = new ListingCompletedTransferVoidLedger(true, jdbc, tx, listing,
                command->current(command,listing,reviewScope), Clock.systemUTC(),effect,reviewScope::completedMaterialSource);
    }

    @GetMapping
    public ResponseEntity<ApiResponse<ListingCompletedTransferVoidLedger.View>> inspect(
            @PathVariable("id") long listing, @PathVariable("signingId") UUID signing,
            @PathVariable("completionId") UUID completion) {
        requireIngress("GET", path(listing, signing, completion), new byte[0]);
        var action = AuthzRequestScope.hasOperation(CONFIRM.operation) ? CONFIRM : INITIATE;
        return reply(ledger.inspect(action, listing, signing, completion,AuthzRequestScope.hasOperation(INITIATE.operation),AuthzRequestScope.hasOperation(CONFIRM.operation)));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<ListingCompletedTransferVoidLedger.Receipt>> initiate(
            @PathVariable("id") long listing, @PathVariable("signingId") UUID signing,
            @PathVariable("completionId") UUID completion, @RequestBody byte[] raw) {
        requireIngress("POST", path(listing, signing, completion), raw);
        var body = body(raw, 3);
        String reason=field(body,"reason").strip();
        if(reason.isBlank()||reason.length()>600)throw invalid();
        return reply(ledger.initiate(new ListingCompletedTransferVoidLedger.Command(INITIATE, listing, signing,
                completion, null, field(body, "completionDigest"), null, field(body, "requestId"),reason)));
    }

    @PostMapping("/{proposalId}/confirm")
    public ResponseEntity<ApiResponse<ListingCompletedTransferVoidLedger.Receipt>> confirm(
            @PathVariable("id") long listing, @PathVariable("signingId") UUID signing,
            @PathVariable("completionId") UUID completion, @PathVariable("proposalId") UUID proposal,
            @RequestBody byte[] raw) {
        requireIngress("POST", path(listing, signing, completion) + "/" + proposal + "/confirm", raw);
        var body = body(raw, 3);
        return reply(ledger.confirm(new ListingCompletedTransferVoidLedger.Command(CONFIRM, listing, signing,
                completion, proposal, field(body, "completionDigest"), field(body, "proposalDigest"), field(body, "requestId"))));
    }

    private static ListingCompletedTransferVoidLedger.Grant current(ListingCompletedTransferVoidLedger.Command command,ListingSigningCurrentVersionService listing,ListingTransferReviewQueueService reviewScope) {
        // 业务类型权限与公司必须出自真实签名；管理员身份不能代替作废操作授权。
        AuthzRequestScope.requireOperation(command.action().operation);
        var ctx = AuthzRequestScope.requireCurrent().context();
        Long company = ctx.companyId();
        if (company == null || company <= 0) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if(command.action()==CONFIRM)reviewScope.excludeActualReviewer(command.listingId(),command.signingId());
        if(command.action()==CONFIRM&&(listing.designatedFollowUp(command.listingId(),command.signingId())||
                listing.isCollaborationParticipant(command.listingId(),command.signingId())))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return new ListingCompletedTransferVoidLedger.Grant(command.action(), AuthzRequestScope.actorId(), company, true,
                AuthzRequestScope.hasOperation(INITIATE.operation), ctx.permissionRevision(), ctx.permissionRevision(), ctx.credentialEpoch(),
                ListingCompletedTransferVoidLedger.commandDigest(command));
    }

    private static void requireIngress(String method, String path, byte[] raw) {
        var b = AuthzRequestScope.requireOriginalIngress().binding();
        if (!"gateway".equals(b.callerService()) || !"listing-master-service".equals(b.audience())
                || !method.equals(b.method()) || !path.equals(b.originalPath()) || !path.equals(b.targetPath())
                || !b.query().isEmpty() || !AuthzCanonicalHash.bodyHash(raw).equals(b.bodyHash()))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }

    private JsonNode body(byte[] raw, int size) {
        if (raw.length > 2048) throw invalid();
        try {
            var node = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
            if (node == null || !node.isObject() || node.size() != size) throw invalid();
            return node;
        } catch (IOException e) {
            throw invalid();
        }
    }

    private static String field(JsonNode body, String name) {
        var value = body.get(name);
        if (value == null || !value.isTextual()) throw invalid();
        return value.textValue();
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }

    private static String path(long listing, UUID signing, UUID completion) {
        return ROOT.replace("{id}", Long.toString(listing)).replace("{signingId}", signing.toString())
                .replace("{completionId}", completion.toString());
    }

    private static <T> ResponseEntity<ApiResponse<T>> reply(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(value));
    }
}
