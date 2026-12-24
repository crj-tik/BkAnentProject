package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.auth.entity.UserAccountEntity;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.InMemoryTokenRevocationStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 既有认证与写锁操作的合成验收，不建立现场账号或追加生产权限。 */
public class PackagedBrokerIdentityHistory {
    private static final long OPERATOR = 99301;
    private static final long USER = 99302;
    private static final long COMPANY = 99303;
    private static final Instant FIRST = Instant.parse("2026-12-12T04:00:00Z");

    public static void main(String[] args) {
        if (args.length != 2 || !args[0].matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/bk_auth\\?.+")
                || !List.of("warm","cold").contains(args[1])) throw new IllegalArgumentException("仅本轮隔离 Auth");
        var source = new DriverManagerDataSource(args[0],"bk_sale_auth_app",Objects.requireNonNull(System.getenv("BK_SALE_AUTH_APP_PW")));
        var jdbc = new JdbcTemplate(source);
        var store = new AuthorizationRepository(jdbc,new DataSourceTransactionManager(source),true);
        if ("warm".equals(args[1])) {
            var properties = new AuthTokenProperties();
            properties.setSecret("isolated-broker-identity-history-directory-test");
            var tokens = new AuthTokenService(properties,new InMemoryTokenRevocationStore());
            tokens.initialize();
            var identity = new UserAccountEntity();
            identity.setId(OPERATOR);
            var admin = tokens.issueAccessToken(identity);
            require(jdbc.queryForObject("SELECT COUNT(*) FROM auth_broker_identity_history", Integer.class) == 0);
            var first = manages(store,tokens,FIRST).setBrokerIdentity(admin,USER,199302L);
            require(first.eventId() != null && first.versions().get(0).permissionRevision() == 3);
            require(manages(store,tokens,FIRST.plusSeconds(1)).setBrokerIdentity(admin,USER,199302L).eventId() == null);
            try {
                manages(store,tokens,FIRST.plusSeconds(2)).setBrokerIdentity(admin,USER,199399L);
                throw new IllegalStateException("历史事件失败时意外接受业务变更");
            } catch (DataAccessException expected) {
                require(store.currentVersion(USER).orElseThrow().permissionRevision() == 3);
                require(store.snapshot(USER,FIRST.plusSeconds(2)).orElseThrow().businessIdentities().get("BROKER") == 199302L);
            }
            var stopped = manages(store,tokens,FIRST.plusSeconds(60)).setBrokerIdentity(admin,USER,null);
            require(stopped.eventId() != null);
            require(store.snapshot(USER,FIRST.plusSeconds(60)).orElseThrow().businessIdentities().get("BROKER") == null);
            require(manages(store,tokens,FIRST.plusSeconds(120)).setBrokerIdentity(admin,USER,199304L,"+12025550146").eventId() != null);
        }
        var rows = jdbc.query("""
                SELECT h.action_code,h.broker_before,h.broker_after,h.revision_before,h.revision_after,h.effective_at,h.subject_company_id
                FROM auth_broker_identity_history h JOIN auth_authorization_outbox o ON o.event_id=h.event_id
                    AND o.reason='BUSINESS_IDENTITY_CHANGED'
                WHERE h.subject_user_id=? AND h.operator_user_id=?
                AND (SELECT COUNT(*) FROM auth_authorization_audit a WHERE a.event_id=h.event_id
                      AND a.actor_id=h.operator_user_id AND a.actor_revision=h.operator_revision AND a.target_type='BROKER'
                      AND ((a.action='BROKER_IDENTITY_REMOVED' AND a.target_id=h.broker_before)
                          OR (a.action='BROKER_IDENTITY_ASSIGNED' AND a.target_id=h.broker_after)))
                    = CASE WHEN h.action_code='REPLACE' THEN 2 ELSE 1 END
                ORDER BY h.revision_after
                """, (r,n)->new Change(r.getString(1),r.getObject(2,Long.class),r.getObject(3,Long.class),r.getLong(4),r.getLong(5),
                r.getTimestamp(6).toInstant(),r.getLong(7)),USER,OPERATOR);
        require(rows.equals(List.of(
                new Change("REPLACE",199301L,199302L,2,3,FIRST,COMPANY),
                new Change("REVOKE",199302L,null,3,4,FIRST.plusSeconds(60),COMPANY),
                new Change("ASSIGN",null,199304L,4,5,FIRST.plusSeconds(120),COMPANY))));
        require(jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox WHERE reason='BUSINESS_IDENTITY_CHANGED'",Integer.class) == 3);
        require(jdbc.queryForObject("SELECT COUNT(*) FROM auth_broker_identity_history",Integer.class) == 3);
        require(store.snapshot(USER,FIRST.plusSeconds(123)).orElseThrow().businessIdentities().get("BROKER") == 199304L);
        System.out.println("AUTH_BROKER_IDENTITY_FORWARD_EXACT_INTERVAL_"+args[1].toUpperCase(java.util.Locale.ROOT)+"_NO_LEGACY_BACKFILL_OK");
    }

    private static RoleAuthorizationManagementService manages(AuthorizationRepository store, AuthTokenService tokens, Instant moment) {
        return new RoleAuthorizationManagementService(tokens,store,Clock.fixed(moment,ZoneOffset.UTC));
    }
    private static void require(boolean yes) {
        if (!yes) throw new IllegalStateException("经纪身份原变更及同事务证据不符合预期");
    }
    private record Change(String action,Long before,Long after,long oldRevision,long newRevision,Instant effective,long company) {}
}
