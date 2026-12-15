package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.auth.entity.UserAccountEntity;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.InMemoryTokenRevocationStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 昨日移店夹具走真实 Auth 目录事务，只注入生效时钟，不绕业务权限和应答签名。 */
public class PackagedRegistrationDayDirectory {
    public static void main(String[] args) {
        if (args.length != 1 || !args[0].matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/bk_auth\\?.+")) {
            throw new IllegalArgumentException("仅限本轮回环 Auth 数据库");
        }
        var data = new DriverManagerDataSource(args[0], "bk_sale_auth_app",
                Objects.requireNonNull(System.getenv("BK_SALE_AUTH_APP_PW")));
        var jdbc = new JdbcTemplate(data);
        var repo = new AuthorizationRepository(jdbc, new DataSourceTransactionManager(data), true);
        var props = new AuthTokenProperties();
        props.setSecret("isolated-real-day-directory-fixture-only");
        var tokens = new AuthTokenService(props, new InMemoryTokenRevocationStore());
        tokens.initialize();
        var admin = new UserAccountEntity();
        admin.setId(101L);
        var access = tokens.issueAccessToken(admin);
        var yesterday = java.time.LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
        var start = yesterday.atTime(9,0).atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        var noon = yesterday.atTime(12,0).atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        new OrganizationManagementService(tokens, repo, Clock.fixed(start, ZoneOffset.UTC), true)
                .addPrimaryMember(access, 881, 105);
        new OrganizationManagementService(tokens, repo, Clock.fixed(noon, ZoneOffset.UTC), true)
                .movePrimaryMember(access, 881, 105, 882);
        System.out.println("LISTING_DAY_STORE_PREVIOUS_DAY_REAL_AUTH_DIRECTORY_MOVE_OK");
    }
}
