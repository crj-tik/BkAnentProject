package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

@Service
public class CustomerTemporaryBuyerService {
    public static final String VERIFY = "customer.temporary-buyer.verify.own";
    public static final String READ = "customer.temporary-buyer.read.own";
    private final JdbcTemplate jdbc;
    private final byte[] key;

    public CustomerTemporaryBuyerService(JdbcTemplate jdbc,
            @Value("${customer.identity.lookup-key-base64:}") String encodedKey) {
        this.jdbc = jdbc;
        this.key = decode(encodedKey);
    }

    @Transactional
    public Evidence verify(Verification input) {
        AuthzRequestScope.requireOperation(VERIFY);
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        if (input == null || !Boolean.TRUE.equals(input.contactChecked()) || input.requestId() == null
                || !input.requestId().matches("[A-Za-z0-9._:-]{1,96}")) throw invalid();
        String name = name(input.name());
        String phone = phone(input.telephone());
        boundKey(true);
        byte[] lookup = mac("temporary-buyer-contact:v1", name, phone);
        // A global match never provides authorization. The per-owner reference and its first evidence are independent.
        jdbc.update("""
                INSERT INTO customer_temporary_buyer_person(contact_lookup_key) VALUES (?)
                    ON DUPLICATE KEY UPDATE contact_lookup_key=contact_lookup_key
                """, lookup);
        jdbc.update("""
                INSERT INTO customer_temporary_buyer_owner(buyer_ref,contact_lookup_key,owner_user_id,broker_id,verified_ms)
                VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE buyer_ref=buyer_ref
                """, UUID.randomUUID().toString(), lookup, actor, broker, System.currentTimeMillis());
        var own = jdbc.query("""
                SELECT buyer_ref,verified_ms,broker_id FROM customer_temporary_buyer_owner
                WHERE contact_lookup_key=? AND owner_user_id=? FOR UPDATE
                """, (r, i) -> new Row(r.getString(1), r.getLong(2), r.getLong(3)), lookup, actor);
        if (own.size() != 1) throw unavailable();
        Row buyer = own.get(0);
        if (buyer.broker() != broker) throw denied();
        jdbc.update("""
                INSERT INTO customer_temporary_buyer_receipt(owner_user_id,request_id,buyer_ref) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE buyer_ref=buyer_ref
                """, actor, input.requestId(), buyer.ref());
        String accepted = jdbc.queryForObject("""
                SELECT buyer_ref FROM customer_temporary_buyer_receipt WHERE owner_user_id=? AND request_id=? FOR UPDATE
                """, String.class, actor, input.requestId());
        if (!buyer.ref().equals(accepted)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        AuthzRequestScope.requireOperation(VERIFY);
        return evidence(buyer);
    }

    @Transactional(readOnly = true)
    public Evidence read(UUID ref) {
        AuthzRequestScope.requireOperation(READ);
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        var own = jdbc.query("""
                SELECT buyer_ref,verified_ms,broker_id FROM customer_temporary_buyer_owner
                WHERE buyer_ref=? AND owner_user_id=? AND broker_id=?
                """, (r, i) -> new Row(r.getString(1), r.getLong(2), r.getLong(3)), ref.toString(), actor, broker);
        if (own.size() != 1) throw denied();
        AuthzRequestScope.requireOperation(READ);
        return evidence(own.get(0));
    }

    /** Domain-only, under the caller's transaction; never emits contact fingerprints or another broker's match. */
    void requireMatchingContactForLink(UUID ref, String observedName, String observedTelephone, String operation) {
        if (!CustomerTemporaryBuyerLinkService.LINK.equals(operation)
                && !CustomerTemporaryBuyerLinkService.RESTRICTED_ARCHIVE.equals(operation)) throw denied();
        AuthzRequestScope.requireOperation(operation);
        var rows = jdbc.query("""
                SELECT contact_lookup_key FROM customer_temporary_buyer_owner
                WHERE buyer_ref=? AND owner_user_id=? AND broker_id=? FOR UPDATE
                """, (r, n) -> r.getBytes(1), ref.toString(), AuthzRequestScope.actorId(), AuthzRequestScope.requireBrokerIdentity());
        if (rows.size() != 1) throw denied();
        boundKey(false);
        byte[] requested = mac("temporary-buyer-contact:v1", name(observedName), phone(observedTelephone));
        if (!MessageDigest.isEqual(rows.get(0), requested)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }

    private void boundKey(boolean initialize) {
        byte[] fingerprint = mac("temporary-buyer-key-guard:v1");
        var stored = jdbc.queryForList("SELECT key_fingerprint FROM customer_temporary_buyer_key_guard WHERE guard_id=1",
                byte[].class);
        if (initialize && stored.isEmpty()) {
            jdbc.update("""
                    INSERT INTO customer_temporary_buyer_key_guard(guard_id,key_fingerprint) VALUES (1,?)
                    ON DUPLICATE KEY UPDATE guard_id=guard_id
                    """, fingerprint);
            stored = jdbc.queryForList("""
                    SELECT key_fingerprint FROM customer_temporary_buyer_key_guard WHERE guard_id=1 FOR UPDATE
                    """, byte[].class);
        }
        if (stored.size() != 1 || !MessageDigest.isEqual(stored.get(0), fingerprint)) throw unavailable();
    }

    static String name(String value) {
        if (value == null || value.length() > 128) throw invalid();
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC).strip().replaceAll("(?U)\\s+", " ").strip();
        if (normalized.isEmpty() || normalized.length() > 128
                || normalized.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                    || Character.getType(c) == Character.SURROGATE)) throw invalid();
        return normalized;
    }

    static String phone(String value) {
        if (value == null || value.length() > 48) throw invalid();
        String digits = value.strip().replaceAll("[ ()-]", "");
        // v1 accepts Chinese mainland mobile local notation or the same number in E.164. Other regions must
        // provide international notation, so no guessed country or regional collision is introduced.
        if (digits.matches("1[3-9][0-9]{9}")) digits = "+86" + digits;
        if (!digits.matches("\\+[1-9][0-9]{7,14}")) throw invalid();
        return digits;
    }

    private byte[] mac(String purpose, String... values) {
        if (key == null) throw unavailable();
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            field(mac, purpose);
            for (String value : values) field(mac, value);
            return mac.doFinal();
        } catch (GeneralSecurityException malformed) {
            throw unavailable();
        }
    }

    private static void field(Mac mac, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        mac.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
        mac.update(bytes);
    }

    private static byte[] decode(String encoded) {
        if (encoded == null) return null;
        try {
            byte[] decoded = Base64.getDecoder().decode(encoded);
            return decoded.length == 32 ? decoded : null;
        } catch (IllegalArgumentException bad) {
            return null;
        }
    }

    private static Evidence evidence(Row row) {
        return new Evidence(row.ref(), "TEMPORARY_CONTACT_CHECKED", Instant.ofEpochMilli(row.ms()));
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }

    public record Verification(String requestId, String name, String telephone, Boolean contactChecked) {
        @Override public String toString() { return "Verification[redacted]"; }
    }
    public record Evidence(String buyerRef, String status, Instant verifiedAt) {}
    private record Row(String ref, long ms, long broker) {}
}
