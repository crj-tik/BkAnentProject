package com.bkanent.marketing.draft;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Optional bounded preparation; no actual inbox or channel delivery is enabled by this worker. */
@Component
@ConditionalOnProperty(name = "marketing.derivative-withdrawal.notice-preparation-enabled", havingValue = "true")
class DerivativeWithdrawalNoticeWorker {
    private static final Logger LOG = LoggerFactory.getLogger(DerivativeWithdrawalNoticeWorker.class);
    private final DerivativeWithdrawalNoticeQueue queue;

    DerivativeWithdrawalNoticeWorker(DerivativeWithdrawalNoticeQueue queue) {
        this.queue = queue;
    }

    @Scheduled(fixedDelayString = "${marketing.derivative-withdrawal.notice-scan-delay-ms:30000}")
    public void tick() {
        try {
            queue.scanPage(20);
        } catch (RuntimeException notPrepared) {
            LOG.warn("Derivative withdrawal notice preparation will be retried: {}", notPrepared.getClass().getSimpleName());
        }
    }
}
