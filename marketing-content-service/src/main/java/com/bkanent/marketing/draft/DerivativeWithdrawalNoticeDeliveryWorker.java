package com.bkanent.marketing.draft;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
@ConditionalOnProperty(name = "marketing.derivative-withdrawal.notice-dispatch-enabled", havingValue = "true")
class DerivativeWithdrawalNoticeDeliveryWorker {
    private static final Logger LOG = LoggerFactory.getLogger(DerivativeWithdrawalNoticeDeliveryWorker.class);
    private final DerivativeWithdrawalNoticeDispatch dispatch;
    private final DerivativeWithdrawalNoticeSender sender;

    DerivativeWithdrawalNoticeDeliveryWorker(DerivativeWithdrawalNoticeDispatch dispatch, DerivativeWithdrawalNoticeSender sender) {
        this.dispatch = dispatch;
        this.sender = sender;
    }

    @Scheduled(fixedDelayString = "${marketing.derivative-withdrawal.notice-dispatch-delay-ms:30000}")
    public void tick() {
        for (int i = 0; i < 8; i++) {
            try {
                var attempt = dispatch.claim(Instant.now());
                if (attempt == null) return;
                if (!sender.eligible(attempt.candidate().recipient()) || !dispatch.stillEligible(attempt, Instant.now())) continue;
                Long receipt = sender.send(attempt, Instant.now());
                if (receipt == null || receipt <= 0) throw new IllegalStateException("No confirmed inbox notice receipt");
                dispatch.acknowledge(attempt, receipt, Instant.now());
            } catch (RuntimeException unavailable) {
                LOG.warn("Derivative withdrawal notice delivery will be retried: {}", unavailable.getClass().getSimpleName());
                // Bound dependent failures. A lost reply leaves the claim to expire and a retry uses the same inbox key.
                return;
            }
        }
    }
}
