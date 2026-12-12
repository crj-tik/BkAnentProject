package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.marketing.handoff.MarketingHandoffItemReceipt.Action;
import com.bkanent.marketing.handoff.MarketingHandoffItemReceipt.Intent;
import com.bkanent.marketing.handoff.MarketingHandoffItemReceipt.Kind;
import com.bkanent.marketing.handoff.MarketingHandoffItemReceipt.Receipt;
import com.bkanent.marketing.handoff.MarketingHandoffItemReceipt.Target;
import com.bkanent.marketing.handoff.MarketingHandoffJointArchive.Ref;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Clock;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 接收未结稿定序原请求的内部验签入口。未注册到 Web 或 RPC，不接收私图或办结命令。 */
final class MarketingHandoffTradeReceiptAdmission {
    private static final String AUDIENCE = "marketing-content-service";
    private static final int MAX_BODY = 640;
    private final MarketingHandoffItemReceipt receipts;
    private final Map<String, PublicKey> authorityKeys;
    private final Clock clock;

    MarketingHandoffTradeReceiptAdmission(JdbcTemplate jdbc, Map<String, PublicKey> authorityKeys, Clock clock) {
        this.receipts = new MarketingHandoffItemReceipt(jdbc, clock);
        this.authorityKeys = Map.copyOf(authorityKeys);
        this.clock = Objects.requireNonNull(clock);
    }

    Optional<Receipt> receive(byte[] original, RequestBinding binding, String token, AuthzResponse signed) {
        if (original == null || original.length < 1 || original.length > MAX_BODY || token == null || token.isBlank()
                || binding == null || signed == null) throw invalid();
        // 验证收到的原字节和原路径，禁止转交已经打开的他人上下文。
        try (var ignored = AuthzRequestScope.verifyAndOpen(signed, binding, token, AUDIENCE, "POST",
                MarketingHandoffItemReceipt.WORK_PATH, null, original, authorityKeys, clock.instant())) {
            var command = tradeIntent(original);
            var digest = AuthzCanonicalHash.credentialDigest(token);
            return switch (command.action()) {
                case AUTHORIZE -> {
                    receipts.authorize(command, binding, digest);
                    yield Optional.empty();
                }
                case ACCEPT -> Optional.of(receipts.accept(command, binding, digest));
                case REVOKE -> throw invalid();
            };
        }
    }

    private static Intent tradeIntent(byte[] original) {
        String[] p = new String(original, StandardCharsets.US_ASCII).split("\n", -1);
        if (p.length != 13 || !"work-handoff-receipt-v1:TRADE_DRAFT".equals(p[0])) throw invalid();
        try {
            var action = Action.valueOf(p[1]);
            var target = new Target(new Ref(UUID.fromString(p[3]), Long.parseLong(p[4]), Long.parseLong(p[5])),
                    Long.parseLong(p[6]), Long.parseLong(p[7]), Long.parseLong(p[8]), Kind.TRADE_DRAFT, p[9], p[10]);
            var command = new Intent(action, UUID.fromString(p[2]), target, Long.parseLong(p[11]),
                    p[12].isEmpty() ? null : p[12]);
            // 不接受数字补零、非 ASCII 或 UUID 的宽松等价写法；内部只接确切原命令。
            if (action == Action.REVOKE || !Arrays.equals(original, command.body())) throw invalid();
            return command;
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
}
