package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.rpc.ListingAppointmentHistoryRpcService.Appointment;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

@Service
public class CustomerArchivedTimelineService {
    private static final String UUID_PATTERN = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final String MIN_ID = "00000000-0000-0000-0000-000000000000";
    private static final long MAX_TIME = 253402300799999L;
    private static final Comparator<Event> ORDER = Comparator.comparing(Event::recordedAt)
            .thenComparingInt(event -> event.kind().rank).thenComparing(Event::recordId).reversed();

    private final CustomerActualViewingTimelineService actual;
    private final ListingAppointmentHistoryClient listings;

    public CustomerArchivedTimelineService(CustomerActualViewingTimelineService actual,
                                           ListingAppointmentHistoryClient listings) {
        this.actual = actual;
        this.listings = listings;
    }

    public Page history(UUID buyerRef, int limit, String after) {
        if (limit < 1 || limit > 25) throw invalid();
        Anchor anchor = decode(buyerRef, after);
        String proof = actual.archiveDigest(buyerRef);
        var visited = actual.archivedHistory(buyerRef, limit, sourceAfter(anchor, Kind.ACTUAL_VIEWING));
        var planned = listings.history(buyerRef, limit, sourceAfter(anchor, Kind.APPOINTMENT), proof);
        if (!proof.equals(actual.archiveDigest(buyerRef))) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var candidates = new ArrayList<Event>(visited.items().size() + planned.items().size());
        visited.items().forEach(trip -> candidates.add(new Event(Kind.ACTUAL_VIEWING, trip.tripId(),
                trip.recordedAt(), null, trip)));
        planned.items().forEach(appointment -> candidates.add(new Event(Kind.APPOINTMENT, appointment.appointmentId(),
                Instant.ofEpochMilli(appointment.createdMs()), appointment, null)));
        candidates.sort(ORDER);
        var events = List.copyOf(candidates.subList(0, Math.min(limit, candidates.size())));
        boolean more = candidates.size() > limit || visited.nextAfter() != null || planned.nextAfter() != null;
        if (!more) return new Page(events, null);
        if (events.isEmpty()) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        Event last = events.get(events.size() - 1);
        return new Page(events, "v1~" + buyerRef + "~" + last.recordedAt().toEpochMilli() + "~"
                + last.kind().rank + "~" + last.recordId());
    }

    private static String sourceAfter(Anchor anchor, Kind source) {
        if (anchor == null) return "";
        // Both authorities already support exclusive time/ID cutoffs. The nil UUID is below every generated ID.
        // A lower-priority source includes its entire equal-time bucket; a higher-priority source excludes it.
        long cutoff = anchor.ms() + (source.rank < anchor.rank() ? 1 : 0);
        String id = source.rank == anchor.rank() ? anchor.id() : MIN_ID;
        return cutoff + (source == Kind.ACTUAL_VIEWING ? "~1~" : "~") + id;
    }

    private static Anchor decode(UUID buyerRef, String after) {
        if (after == null || after.isEmpty()) return null;
        if (!after.matches("v1~" + UUID_PATTERN + "~[1-9][0-9]{0,14}~[01]~" + UUID_PATTERN)) throw invalid();
        String[] fields = after.split("~");
        long ms = Long.parseLong(fields[2]);
        if (!buyerRef.toString().equals(fields[1]) || ms > MAX_TIME || MIN_ID.equals(fields[4])) throw invalid();
        return new Anchor(ms, Integer.parseInt(fields[3]), fields[4]);
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }

    public enum Kind {
        APPOINTMENT(0), ACTUAL_VIEWING(1);
        private final int rank;
        Kind(int rank) { this.rank = rank; }
    }

    public record Page(List<Event> items, String nextAfter) {}
    public record Event(Kind kind, String recordId, Instant recordedAt, Appointment appointment,
                        CustomerActualViewingTimelineService.Trip actualViewing) {}
    private record Anchor(long ms, int rank, String id) {}
}
