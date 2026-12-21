import com.bkanent.agent.service.RedisSupervisorRateLimiter;
import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.auth.entity.UserAccountEntity;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.RedisTokenRevocationStore;
import com.bkanent.business.config.AnalyticsRankingProperties;
import com.bkanent.business.config.AnalyticsRedisProperties;
import com.bkanent.business.entity.EmployeeKpiStatEntity;
import com.bkanent.business.service.impl.BusinessAnalyticsServiceImpl;
import com.bkanent.business.service.impl.KpiStatServiceImpl;
import com.bkanent.common.a2a.VerifiedKnowledgeContext;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.SslOptions;
import io.lettuce.core.event.command.CommandListener;
import io.lettuce.core.event.command.CommandSucceededEvent;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.File;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicInteger;

/** Windows 宿主进程直连 TLS；不启动 Spring 容器、不调用模型或读写业务数据库。 */
public class HostRedisBusinessProbe {
    private static final String TOKEN = "auth:token:revoked:";
    private static final List<String> SCOPES = List.of("PERSONAL", "STORE", "REGION");

    private static final class Client implements AutoCloseable {
        final Set<String> commands = new ConcurrentSkipListSet<>();
        final LettuceConnectionFactory factory;
        final StringRedisTemplate redis;

        Client(String prefix, int database) {
            var config = new RedisStandaloneConfiguration("127.0.0.1", 6380);
            config.setUsername(System.getenv(prefix + "_REDIS_USERNAME"));
            config.setPassword(System.getenv(prefix + "_REDIS_PASSWORD"));
            config.setDatabase(database);
            var ssl = SslOptions.builder().jdkSslProvider().trustManager(new File(System.getenv("R01_CA"))).build();
            var options = ClientOptions.builder().sslOptions(ssl).build();
            var client = LettuceClientConfiguration.builder().clientOptions(options).commandTimeout(Duration.ofSeconds(4))
                    .useSsl().and().build();
            factory = new LettuceConnectionFactory(config, client);
            factory.afterPropertiesSet();
            factory.getRequiredNativeClient().addListener(new CommandListener() {
                @Override
                public void commandSucceeded(CommandSucceededEvent event) {
                    // 只保留成功命令名，不采集参数、正文、键、口令或令牌。
                    if (event.getCommand().getOutput().getError() == null) {
                        commands.add(event.getCommand().getType().toString());
                    }
                }
            });
            redis = new StringRedisTemplate(factory);
        }

        void observed(String... expected) {
            check(commands.containsAll(List.of(expected)), "Missing successful command: " + commands);
        }

        public void close() { factory.destroy(); }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void denied(Runnable operation) {
        try {
            operation.run();
        } catch (RuntimeException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof RedisCommandExecutionException && cause.getMessage().startsWith("NOPERM")) return;
            }
            throw new AssertionError("Expected Redis NOPERM, not " + failure.getClass().getSimpleName());
        }
        throw new AssertionError("Missing server-side denial");
    }

    private static void rateLimit(Client agent, String key) throws InterruptedException {
        var limit = new RedisSupervisorRateLimiter(agent.redis);
        try {
            check(limit.tryAcquire(key, 1, 1000), "first request rejected");
            check(!limit.tryAcquire(key, 1, 1000), "second request not limited");
            Thread.sleep(1200);
            check(limit.tryAcquire(key, 1, 1000), "window failed to reset");
            agent.observed("INCR", "PEXPIRE");
        } finally {
            // 没有 DEL/EXISTS 权限。仅提前过期本轮已知 UUID 键，再验证它确实不存在。
            agent.redis.expire(key, Duration.ZERO);
            check(Boolean.FALSE.equals(agent.redis.expire(key, Duration.ZERO)), "rate fixture remained");
        }
    }

    private static EmployeeKpiStatEntity employee(String name, int amount) {
        var e = new EmployeeKpiStatEntity();
        e.setEmployeeName(name); e.setStoreName("fixture-store"); e.setRegionName("fixture-region");
        e.setPerformanceAmount(BigDecimal.valueOf(amount));
        return e;
    }

    private static void rankings(Client platform, String month) {
        var calls = new AtomicInteger();
        var kpis = new KpiStatServiceImpl() {
            @Override
            public List<EmployeeKpiStatEntity> listByMonth(String requested) {
                // 只允许重建时取一次固定输入；读取若回退到 MySQL，不能伪装成 Redis 命中。
                check(requested.equals(month) && calls.incrementAndGet() == 1, "ranking unexpectedly fell back to SQL");
                return List.of(employee("fixture-a", 70), employee("fixture-b", 30));
            }
        };
        var service = new BusinessAnalyticsServiceImpl(kpis, null, null, null, null,
                new AnalyticsRankingProperties(), new AnalyticsRedisProperties(), Optional.of(platform.redis));
        try (var ignored = VerifiedKnowledgeContext.open(List.of("business.ranking.rebuild.all", "business.ranking.read.all"), Map.of())) {
            service.rebuildRanking(month);
            for (String scope : SCOPES) {
                var list = service.listRankings(month, scope, 1);
                var first = list.get(0);
                String expected = scope.equals("PERSONAL") ? "fixture-a" : "fixture-" + scope.toLowerCase(java.util.Locale.ROOT);
                check(list.size() == 1 && first.subjectName().equals(expected) && first.rankNo() == 1
                        && first.scoreValue().intValueExact() == (scope.equals("PERSONAL") ? 70 : 100), "incorrect cached ranking");
            }
            platform.observed("DEL", "ZADD", "ZREVRANGE", "PEXPIRE");
        } finally {
            for (String scope : SCOPES) {
                String key = "platform-operations:ranking:" + month + ":" + scope;
                platform.redis.delete(key);
                check(Boolean.FALSE.equals(platform.redis.delete(key)), "ranking fixture remained");
            }
        }
    }

    private static void token(Client auth, Client agent, Client platform, String rate, String rank) throws Exception {
        // 验收令牌使用本轮临时签名密钥；不会撤销真实登录会话或接触生产签名密钥。
        var props = new AuthTokenProperties(); props.setAllowRandomSecret(true); props.setAccessTtlSeconds(6);
        var store = new RedisTokenRevocationStore(auth.redis, TOKEN);
        var tokens = new AuthTokenService(props, store); tokens.initialize();
        var account = new UserAccountEntity(); account.setId(1L);
        String token = tokens.issueAccessToken(account);
        String digest = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        check(tokens.isValidAccessToken(token) && !store.isRevoked(digest), "fresh token rejected");
        tokens.revoke(token);
        try {
            check(store.isRevoked(digest) && !tokens.isValidAccessToken(token) && tokens.verifyForLogout(token) != null,
                    "revocation must reject an otherwise valid token");
            // 两侧各用本用途已允许的命令跨域，不能用另一条本来就禁止的命令代替键边界检查。
            denied(() -> agent.redis.opsForValue().increment(TOKEN + digest));
            denied(() -> platform.redis.opsForZSet().reverseRangeWithScores(TOKEN + digest, 0, 0));
            denied(() -> auth.redis.hasKey(rate));
            denied(() -> auth.redis.hasKey(rank));
            check(store.isRevoked(digest), "token record changed");
            auth.observed("SET", "EXISTS");
        } finally {
            // 保留撤销用户原权限，不授予 DEL；等该真实 TTL 自然过去再确认消失。
            long end = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            while (store.isRevoked(digest) && System.nanoTime() < end) Thread.sleep(150);
            check(!store.isRevoked(digest), "revocation fixture did not expire");
        }
    }

    public static void main(String[] args) throws Exception {
        check(System.getProperty("os.name").startsWith("Windows"), "requires Windows host JVM");
        String id = "r01-acl-" + UUID.randomUUID();
        String rate = "supervisor.tasks:session:" + id, rank = "platform-operations:ranking:" + id + ":PERSONAL";
        try (Client agent = new Client("AGENT", 0); Client platform = new Client("PLATFORM_OPERATIONS", 1);
             Client auth = new Client("AUTH", 0)) {
            rateLimit(agent, rate);
            rankings(platform, id);
            denied(() -> agent.redis.opsForValue().increment(rank));
            denied(() -> platform.redis.opsForZSet().reverseRangeWithScores(rate, 0, 0));
            denied(() -> agent.redis.opsForValue().get(rate));
            denied(() -> platform.redis.opsForValue().get(rank));
            token(auth, agent, platform, rate, rank);
            System.out.println("Windows TLS Lettuce OK: rate [INCR, PEXPIRE], ranking [DEL, ZADD, PEXPIRE, ZREVRANGE WITHSCORES], token [SET, EXISTS]; eight actual NOPERM; fixture keys absent.");
        }
    }
}
