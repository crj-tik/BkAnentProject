package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/** Appends an own-identity bridge; it never creates a formal profile or grants access to historical business records. */
@Service
public class CustomerTemporaryBuyerLinkService {
    public static final String LINK = "customer.temporary-buyer.link.own";
    public static final String RESTRICTED_ARCHIVE = "customer.temporary-buyer.archive.identity";
    private final JdbcTemplate jdbc;
    private final CustomerTemporaryBuyerService temporary;
    private final CustomerIdentityAttestationService formal;

    public CustomerTemporaryBuyerLinkService(JdbcTemplate jdbc, CustomerTemporaryBuyerService temporary,
                                             CustomerIdentityAttestationService formal) {
        this.jdbc = jdbc;
        this.temporary = temporary;
        this.formal = formal;
    }

    @Transactional
    public Evidence link(UUID temporaryRef, Command input) {
        Row stored = record(temporaryRef, input, LINK);
        return new Evidence("LINKED_TO_EXISTING_BUYER", temporaryRef.toString(), stored.profile(), Instant.ofEpochMilli(stored.ms()));
    }

    @Transactional
    public ArchiveReceipt archive(UUID temporaryRef, Command input) {
        Row stored = record(temporaryRef, input, RESTRICTED_ARCHIVE);
        // Own and other-owner matches intentionally use the same response fields and status.
        return new ArchiveReceipt("IDENTITY_ARCHIVED", temporaryRef.toString(), Instant.ofEpochMilli(stored.ms()));
    }

    private Row record(UUID temporaryRef, Command input, String operation) {
        AuthzRequestScope.requireOperation(operation);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        if (input == null || !Boolean.TRUE.equals(input.contactRechecked()) || !Boolean.TRUE.equals(input.documentOriginalChecked())
                || input.requestId() == null || !input.requestId().matches("[A-Za-z0-9._:-]{1,96}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        String ref = temporaryRef.toString();
        // Lock order: temporary owner, formal profile, current formal proof, then the append-only link/receipt.
        temporary.requireMatchingContactForLink(temporaryRef, input.name(), input.telephone(), operation);
        var match = RESTRICTED_ARCHIVE.equals(operation)
                ? formal.requireBuyerForRestrictedArchive(input.name(), input.documentNumber())
                : formal.requireOwnBuyerForTemporaryLink(input.name(), input.documentNumber());
        jdbc.update("""
                INSERT INTO customer_temporary_buyer_link(temporary_buyer_ref,owner_user_id,broker_id,formal_profile_id,
                    identity_attestation_id,identity_revision,linked_ms) VALUES (?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE temporary_buyer_ref=temporary_buyer_ref
                """, ref, actor, broker, match.profileId(), match.attestationId(), match.identityRevision(), System.currentTimeMillis());
        var rows = jdbc.query("""
                SELECT broker_id,formal_profile_id,identity_attestation_id,identity_revision,linked_ms
                FROM customer_temporary_buyer_link WHERE temporary_buyer_ref=? AND owner_user_id=? FOR UPDATE
                """, (r, n) -> new Row(r.getLong(1), r.getLong(2), r.getString(3), r.getLong(4), r.getLong(5)), ref, actor);
        if (rows.size() != 1) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var linked = rows.get(0);
        if (linked.broker() != broker || linked.profile() != match.profileId() || linked.revision() != match.identityRevision()
                || !linked.attestation().equals(match.attestationId())) throw conflict();
        jdbc.update("""
                INSERT INTO customer_temporary_buyer_link_receipt(owner_user_id,request_id,temporary_buyer_ref) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE temporary_buyer_ref=temporary_buyer_ref
                """, actor, input.requestId(), ref);
        String accepted = jdbc.queryForObject("""
                SELECT temporary_buyer_ref FROM customer_temporary_buyer_link_receipt WHERE owner_user_id=? AND request_id=? FOR UPDATE
                """, String.class, actor, input.requestId());
        if (!ref.equals(accepted)) throw conflict();
        AuthzRequestScope.requireOperation(operation);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerService.READ);
        return linked;
    }

    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record Command(String requestId, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String name,
                          @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String telephone,
                          @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String documentNumber,
                          Boolean contactRechecked, Boolean documentOriginalChecked) {
        @Override public String toString() { return "TemporaryBuyerLink[redacted]"; }
    }
    public record Evidence(String status, String temporaryBuyerRef, long formalBuyerId, Instant linkedAt) {}
    public record ArchiveReceipt(String status, String temporaryBuyerRef, Instant linkedAt) {}
    private record Row(long broker, long profile, String attestation, long revision, long ms) {}
}
