package com.bkanent.marketing.campaign;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Single-instance, short-lived QR capabilities. The durable wait is checked before returning any bytes. */
@Component
public class PublicationLoginQrStore {
    private static final int CAPACITY = 16;
    private final Map<String, Entry> entries = new HashMap<>();
    private final DepartmentPublicationAuthority authority;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public PublicationLoginQrStore(DepartmentPublicationAuthority authority, JdbcTemplate jdbc, ObjectMapper json) {
        this.authority = authority;
        this.jdbc = jdbc;
        this.json = json;
    }

    public synchronized VerifiedPublicationPort.LoginReference register(DepartmentPublicationAuthority.Channel channel,
                                                                       long actor, Instant upstreamExpiry, long planExpiry,
                                                                       byte[] png) {
        Instant now = Instant.now();
        expire(now);
        Instant expires = Instant.ofEpochMilli(Math.min(upstreamExpiry.toEpochMilli(), planExpiry));
        if (png == null || png.length == 0 || png.length > 768 * 1024 || !expires.isAfter(now)
                || expires.isAfter(now.plusSeconds(600)) || entries.size() >= CAPACITY) return null;
        String ref = UUID.randomUUID().toString();
        entries.put(ref, new Entry(channel, actor, expires, png.clone()));
        return new VerifiedPublicationPort.LoginReference(ref, expires.toEpochMilli());
    }

    public byte[] read(long accountId, String ref) {
        if (ref == null || !ref.matches("[a-f0-9-]{36}")) return null;
        long actor = VerifiedDomainAuthorization.requireActorId();
        var access = authority.require(accountId, DepartmentPublicationAuthority.Operation.PUBLISH);
        Entry entry;
        synchronized (this) {
            expire(Instant.now());
            entry = entries.get(ref);
        }
        if (entry == null || entry.actor() != actor || !access.equals(entry.channel())) return null;
        Boolean waiting = jdbc.query("""
                SELECT wait_json FROM marketing_publication_workflow
                WHERE actor_user_id=? AND department_id=? AND stage='WAITING_LOGIN' AND expires_ms>?
                """, rs -> {
                    while (rs.next()) {
                        var raw = rs.getString(1);
                        if (raw == null) continue;
                        try {
                            var view = json.readTree(raw).at("/payload/view");
                            if (ref.equals(view.path("qrRef").textValue())
                                    && Long.toString(accountId).equals(view.at("/target/accountId").textValue())) return true;
                        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                            // An unreadable wait cannot release a QR.
                        }
                    }
                    return false;
                }, actor, access.departmentId(), Instant.now().toEpochMilli());
        if (!Boolean.TRUE.equals(waiting)) return null;
        authority.requireCurrent(access, DepartmentPublicationAuthority.Operation.PUBLISH);
        synchronized (this) {
            if (!entry.expires().isAfter(Instant.now()) || entries.get(ref) != entry) return null;
            return entry.bytes().clone();
        }
    }

    private void expire(Instant now) {
        entries.values().removeIf(entry -> {
            if (entry.expires().isAfter(now)) return false;
            Arrays.fill(entry.bytes(), (byte) 0);
            return true;
        });
    }

    private record Entry(DepartmentPublicationAuthority.Channel channel, long actor, Instant expires, byte[] bytes) { }
}
