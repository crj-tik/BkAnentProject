package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;

@RestController
@ConditionalOnProperty(name = "marketing.publication.work-grant.enabled", havingValue = "true")
@RequestMapping("/marketing/draft-images/library/{workUuid}/publication-grants")
public class PublicationWorkGrantController {
    private static final Set<String> ISSUE_FIELDS = Set.of("granteeUserId", "channel", "expiresAt", "purposeNote");
    private final PublicationWorkGrantService grants;

    public PublicationWorkGrantController(PublicationWorkGrantService grants) { this.grants = grants; }

    @PutMapping("/requests/{requestId}")
    public ResponseEntity<ApiResponse<PublicationWorkGrantService.IssueReceipt>> issue(
            @PathVariable(name = "workUuid") String work, @PathVariable(name = "requestId") String request,
            @RequestBody JsonNode input) {
        if (input == null || !input.isObject() || !input.path("granteeUserId").isTextual()
                || !input.path("channel").isTextual()) throw invalid();
        for (var keys = input.fieldNames(); keys.hasNext();) if (!ISSUE_FIELDS.contains(keys.next())) throw invalid();
        String subject = input.path("granteeUserId").textValue();
        if (!subject.matches("[1-9][0-9]{0,18}")) throw invalid();
        try {
            var expiry = input.path("expiresAt");
            var note = input.path("purposeNote");
            if ((!expiry.isMissingNode() && !expiry.isNull() && !expiry.isTextual())
                    || (!note.isMissingNode() && !note.isNull() && !note.isTextual())) throw invalid();
            return ok(grants.issue(id(work), id(request), Long.parseLong(subject), input.path("channel").textValue(),
                    expiry.isTextual() ? Instant.parse(expiry.textValue()) : null, note.textValue()));
        } catch (DateTimeParseException | NumberFormatException ex) {
            throw invalid();
        }
    }

    @PutMapping("/{grantId}/revocation")
    public ResponseEntity<ApiResponse<PublicationWorkGrantService.RevocationReceipt>> revoke(
            @PathVariable(name = "workUuid") String work, @PathVariable(name = "grantId") String grant) {
        return ok(grants.revoke(id(work), id(grant)));
    }

    @GetMapping("/{grantId}")
    public ResponseEntity<ApiResponse<PublicationWorkGrantLedger.GrantEvidence>> active(
            @PathVariable(name = "workUuid") String work, @PathVariable(name = "grantId") String grant,
            @RequestParam(name = "channel") String channel) {
        return ok(grants.active(id(work), id(grant), channel));
    }

    private static UUID id(String raw) {
        try {
            UUID id = UUID.fromString(raw);
            if (id.toString().equals(raw)) return id;
        } catch (IllegalArgumentException malformed) { /* 仅接受标准 UUID，避免不同文本代表同一请求。 */ }
        throw invalid();
    }
    private static <T> ResponseEntity<ApiResponse<T>> ok(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(value));
    }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
}
