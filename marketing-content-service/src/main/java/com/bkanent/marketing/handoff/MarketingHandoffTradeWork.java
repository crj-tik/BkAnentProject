package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService.HandoffDraft;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.EvidencePair;
import java.time.Clock;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/** 交易稿局部证据不注册运行入口，也不是整库快照或接手许可。 */
final class MarketingHandoffTradeWork {
    private final JdbcTemplate jdbc;
    private final MarketingHandoffScope gate;

    MarketingHandoffTradeWork(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.gate = new MarketingHandoffScope(new MarketingHandoffEvidenceLedger(jdbc, clock));
    }

    Cut read(long outgoing) {
        try {
            var scope = gate.authorize(outgoing);
            // 单语句读到同一时刻的稿头与待审状态；读完再校验指派和在岗证据未变化。
            var drafts = TradeMarketingDraftRecoveryService.readHandoffDrafts(jdbc, scope.pair().subject().outgoing(), 500);
            gate.recheck(scope);
            return new Cut(scope.pair(), drafts);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    boolean unchanged(Cut previous) {
        if (previous == null) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        // 回执关闭、稿版变化或被改派，都不能让旧对象成为现行证据。
        var current = read(previous.pair.subject().outgoing());
        return current.pair.equals(previous.pair) && current.drafts.equals(previous.drafts);
    }

    static final class Cut {
        private final EvidencePair pair;
        private final List<HandoffDraft> drafts;

        private Cut(EvidencePair pair, List<HandoffDraft> drafts) {
            this.pair = pair;
            this.drafts = drafts;
        }

        List<HandoffDraft> drafts() { return drafts; }
    }
}
