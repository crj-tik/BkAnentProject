package com.bkanent.common.a2a.workflow;

import java.util.Objects;

/** 内部核对：两库本地证据对得上也不代表全量盘点、请求可重发或可以交接办结。 */
public final class MarketingSaveLineage {
    private MarketingSaveLineage() { }

    public static Result compare(AgentCommand agent, MarketingSave marketing) {
        if (agent == null || marketing == null || !Objects.equals(agent.origin(), marketing.origin())) {
            return Result.UNPROVEN;
        }
        var saved = marketing.outcome();
        if (saved == null) return agent.accepted() == null ? Result.NO_TRUSTED_MARKETING_RESULT : Result.UNPROVEN;
        if (!saved.continuation().equals(agent.continuation())
                || agent.accepted() != null && !agent.accepted().equals(saved)) return Result.UNPROVEN;
        if (!marketing.current()) return Result.HISTORICAL_ONLY;
        // 已有真实保存但 Agent 未确认：关联两条证据，保留待恢复命令，不自动重试或按已办结合并。
        return agent.accepted() == null ? Result.SAVED_AGENT_OUTCOME_UNKNOWN : Result.MATCHED_CURRENT;
    }

    public record Origin(String actor, long company, long department, String run, String request, String rootMessage) {
        public Origin {
            if (actor == null || !actor.matches("[1-9][0-9]{0,18}") || company < 1 || department < 1
                    || !identifier(run) || !identifier(request) || !identifier(rootMessage)) throw invalid();
        }
    }

    public record Saved(String continuation, String receipt, String content, long revision, String hash) {
        public Saved {
            if (!identifier(continuation) || !identifier(receipt) || content == null
                    || !content.matches("mwd-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}") || revision < 1
                    || hash == null || !hash.matches("[a-f0-9]{64}")) throw invalid();
        }
    }

    public record AgentCommand(Origin origin, String continuation, Saved accepted) {
        public AgentCommand {
            if (origin == null || continuation != null && !identifier(continuation)
                    || accepted != null && !accepted.continuation().equals(continuation)) throw invalid();
        }
    }

    public record MarketingSave(Origin origin, Saved outcome, boolean current) {
        public MarketingSave {
            if (origin == null || outcome == null && current) throw invalid();
        }
    }

    public enum Result { UNPROVEN, NO_TRUSTED_MARKETING_RESULT, SAVED_AGENT_OUTCOME_UNKNOWN, HISTORICAL_ONLY, MATCHED_CURRENT }

    private static boolean identifier(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("原营销保存证据不完整"); }
}
