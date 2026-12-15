package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.auth.entity.UserAccountEntity;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.InMemoryTokenRevocationStore;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 只用合成目录动作，Auth 审计由现有目录服务持久化；不查询客户或生成审核票。 */
public class PackagedHistoricalViewingStoreDirectory {
    private static final long BROKER_USER = 99202;
    private static final long COMPANY = 99203;
    private static final long OLD = 99204;
    private static final long NEW = 99205;
    private static final Instant OBSERVED = Instant.parse("2026-12-31T16:00:00Z");

    public static void main(String[] args) {
        if (args.length != 2 || !args[0].matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/bk_auth\\?.+")
                || !java.util.Set.of("warm", "cold").contains(args[1])) {
            throw new IllegalArgumentException("仅本轮回环 Auth");
        }
        var data = new DriverManagerDataSource(args[0], "bk_sale_auth_app", Objects.requireNonNull(System.getenv("BK_SALE_AUTH_APP_PW")));
        var repository = new AuthorizationRepository(new JdbcTemplate(data), new DataSourceTransactionManager(data), true);
        var reader = new WorkStoreDayAttribution(repository);
        if (args[1].equals("warm")) {
            var properties = new AuthTokenProperties();
            properties.setSecret("isolated-historical-viewing-directory-fixture");
            var tokens = new AuthTokenService(properties, new InMemoryTokenRevocationStore());
            tokens.initialize();
            var admin = new UserAccountEntity();
            admin.setId(99201L);
            var token = tokens.issueAccessToken(admin);
            at(tokens, repository,"2026-12-15T01:00:00Z").addPrimaryMember(token, OLD, BROKER_USER);
            at(tokens, repository,"2026-12-15T04:00:00Z").movePrimaryMember(token, OLD, BROKER_USER, NEW);
            at(tokens, repository,"2026-12-15T16:00:00Z").movePrimaryMember(token, NEW, BROKER_USER, OLD);
            at(tokens, repository,"2026-12-16T08:00:00Z").endPrimaryMember(token, OLD, BROKER_USER);
        }
        var restored = repository.withWriterLock(() -> reader.readHistorical(BROKER_USER, COMPANY,
                Instant.parse("2026-12-15T06:00:00Z"), OBSERVED));
        require(restored.attributed().organization() == OLD && restored.workingAtOccurrence().organization() == NEW
                && restored.attributed().business() == 199204 && restored.workingAtOccurrence().business() == 199205
                && restored.attributed().mappingVersion() == 1 && restored.workingAtOccurrence().mappingVersion() == 1
                && !restored.attributed().equals(restored.workingAtOccurrence()));
        var atMidnight = repository.withWriterLock(() -> reader.readHistorical(BROKER_USER, COMPANY,
                Instant.parse("2026-12-15T16:00:00Z"), OBSERVED));
        require(atMidnight.attributed().organization() == OLD && atMidnight.workingAtOccurrence().organization() == OLD);
        require(repository.snapshot(BROKER_USER,OBSERVED).orElseThrow().businessIdentities().get("STORE") == null);
        require(repository.snapshot(BROKER_USER,OBSERVED).orElseThrow().businessIdentities().get("BROKER") == null);
        denied(repository,reader,COMPANY,"2026-12-16T08:00:00Z");
        denied(repository,reader,COMPANY+200,"2026-12-15T06:00:00Z");
        System.out.println("HISTORICAL_VIEWING_AUTH_2310_EXACT_DAY_OLD_STORE_AND_OCCURRENCE_WITHOUT_CURRENT_PERMISSION_"
                + args[1].toUpperCase(java.util.Locale.ROOT) + "_OK");
    }

    private static OrganizationManagementService at(AuthTokenService tokens, AuthorizationRepository repository, String moment) {
        return new OrganizationManagementService(tokens,repository,Clock.fixed(Instant.parse(moment),ZoneOffset.UTC),true);
    }

    private static void denied(AuthorizationRepository repo, WorkStoreDayAttribution reader, long company, String moment) {
        try {
            repo.withWriterLock(() -> reader.readHistorical(BROKER_USER,company,Instant.parse(moment),OBSERVED));
            throw new IllegalStateException("历史范围缺证被放行");
        } catch (AuthzException expected) {
            require(expected.code() == AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private static void require(boolean yes) {
        if (!yes) throw new IllegalStateException("原始任职事实不符合隔离预期");
    }
}
