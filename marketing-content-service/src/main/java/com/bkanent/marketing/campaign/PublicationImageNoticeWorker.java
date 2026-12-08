package com.bkanent.marketing.campaign;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.function.Function;

/** Bounded sweeps re-evaluate late human verification and claims that finalized after an image update. */
@Component
@ConditionalOnExpression("${marketing.publication-image-update.notices-enabled:false} or "
        + "${marketing.publication-image-update.share-withdrawal-notices-enabled:false}")
class PublicationImageNoticeWorker {
    private static final Logger LOG = LoggerFactory.getLogger(PublicationImageNoticeWorker.class);
    private static final PublicationImageNoticeScan.Cursor START = new PublicationImageNoticeScan.Cursor("", "");
    private final PublicationImageNoticeScan notices;
    private final Sender sender;
    private final boolean updatesEnabled;
    private final boolean withdrawalsEnabled;
    private PublicationImageNoticeScan.Cursor updateCursor = START;
    private PublicationImageNoticeScan.Cursor withdrawalCursor = START;

    PublicationImageNoticeWorker(PublicationImageNoticeScan notices, Sender sender) {
        this(notices, sender, true, false);
    }

    @Autowired
    PublicationImageNoticeWorker(PublicationImageNoticeScan notices, Sender sender,
            @Value("${marketing.publication-image-update.notices-enabled:false}") boolean updatesEnabled,
            @Value("${marketing.publication-image-update.share-withdrawal-notices-enabled:false}") boolean withdrawalsEnabled) {
        this.notices = notices;
        this.sender = sender;
        this.updatesEnabled = updatesEnabled;
        this.withdrawalsEnabled = withdrawalsEnabled;
    }

    @Scheduled(fixedDelayString = "${marketing.publication-image-update.scan-delay-ms:30000}")
    public void tick() {
        if (updatesEnabled) updateCursor = poll(updateCursor, c -> notices.after(c, 20));
        if (withdrawalsEnabled) withdrawalCursor = poll(withdrawalCursor, c -> notices.afterWithdrawal(c, 20));
    }

    private PublicationImageNoticeScan.Cursor poll(PublicationImageNoticeScan.Cursor cursor,
            Function<PublicationImageNoticeScan.Cursor, List<PublicationImageNoticeScan.Notice>> read) {
        try {
            var page = read.apply(cursor);
            for (var notice : page) {
                try {
                    if (!notices.acknowledged(notice) && sender.eligible(notice) && notices.current(notice)) {
                        // The receiver deduplicates the stable key, including after a lost response or worker restart.
                        sender.send(notice, Instant.now());
                        notices.acknowledge(notice);
                    }
                } catch (RuntimeException unavailable) {
                    LOG.warn("Publication image reminder will be retried: {}", unavailable.getClass().getSimpleName());
                }
            }
            return page.isEmpty() ? START : page.get(page.size() - 1).cursor();
        } catch (RuntimeException unavailable) {
            LOG.warn("Publication image reminder scan will be retried: {}", unavailable.getClass().getSimpleName());
            return cursor;
        }
    }

    interface Sender {
        boolean eligible(PublicationImageNoticeScan.Notice notice);
        void send(PublicationImageNoticeScan.Notice notice, Instant now);
    }
}
