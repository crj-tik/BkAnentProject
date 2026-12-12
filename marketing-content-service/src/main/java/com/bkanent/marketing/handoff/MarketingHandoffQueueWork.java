package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.marketing.campaign.PublicationHandoffCaseGroupLedger;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger;
import com.bkanent.marketing.campaign.PublicationHandoffQueueLedger.Item;
import java.time.Clock;
import java.util.List;
import java.util.function.BiFunction;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只读发布局部切片；不注册控制器，不提供接收、投递或核实能力。 */
final class MarketingHandoffQueueWork {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MarketingHandoffScope gate;

    MarketingHandoffQueueWork(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.gate = new MarketingHandoffScope(new MarketingHandoffEvidenceLedger(jdbc, clock));
    }

    List<Item> read(long outgoing) {
        return readScoped(outgoing, (owner, department) -> PublicationHandoffQueueLedger.read(jdbc, owner, department, clock.instant()));
    }

    List<PublicationHandoffCaseGroupLedger.Item> readGroupCases(long outgoing) {
        return readScoped(outgoing, (owner, department) -> PublicationHandoffCaseGroupLedger.read(jdbc, owner, department));
    }

    private <T> List<T> readScoped(long outgoing, BiFunction<Long, Long, List<T>> source) {
        try {
            var scope = gate.authorize(outgoing);
            long department = department();
            var rows = source.apply(scope.pair().subject().outgoing(), department);
            // 公司指派不能替代部门范围；返回前分别复核，其他部门不会混入本次切片。
            gate.recheck(scope);
            if (department != department()) throw denied();
            return rows;
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private static long department() {
        var department = AuthzRequestScope.businessIdentity(AuthzContract.DEPARTMENT_IDENTITY);
        if (department == null || department < 1) throw denied();
        return department;
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
