package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 常规盘点只读；只允许在签收的同一串行事务按确切消息键重读。 */
final class QueueLossHandoffRead {
    private QueueLossHandoffRead() { }

    static String receiptKey(String key) {
        if (key == null || !key.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        return key;
    }

    static void require(JdbcTemplate jdbc, long owner, long department, Instant at, String key) {
        if (owner < 1 || department < 1 || at == null) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                || (key == null ? !TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    : !Integer.valueOf(Connection.TRANSACTION_SERIALIZABLE).equals(
                            TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    static Object[] args(long owner, long department, String key, int limit, Object... tail) {
        var args = new ArrayList<Object>(List.of(owner, department, VerifiedPublicationPort.Queue.LEDGER_PLATFORM));
        if (key != null) args.add(key);
        args.add(limit);
        args.addAll(List.of(tail));
        return args.toArray();
    }
}
