package com.bkanent.marketing.campaign;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Runs the real Marketing sweep with a strictly local reminder sink, never a channel or RPC client. */
public final class LocalImageNoticeRehearsal {
    private final PublicationImageNoticeWorker worker;
    private final Map<String, Receipt> inbox = new LinkedHashMap<>();

    public LocalImageNoticeRehearsal(JdbcTemplate jdbc) {
        var sender = new PublicationImageNoticeWorker.Sender() {
            @Override
            public boolean eligible(PublicationImageNoticeScan.Notice row) {
                return true;
            }

            @Override
            public void send(PublicationImageNoticeScan.Notice row, Instant now) {
                inbox.put(row.id(), new Receipt(row.id(), row.contentId(), row.account(), row.recipient(), row.attemptId(), row.currentVersion()));
            }
        };
        worker = new PublicationImageNoticeWorker(new PublicationImageNoticeScan(jdbc), sender);
    }

    public synchronized List<Receipt> sweep() {
        // Wrap an end-of-sweep cursor and observe late verification without waiting for the scheduler.
        worker.tick();
        worker.tick();
        return List.copyOf(inbox.values());
    }

    public record Receipt(String id, String contentId, long account, long recipient, String attemptId, long imageVersion) { }
}
