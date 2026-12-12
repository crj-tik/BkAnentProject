package com.bkanent.auth.authorization;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.MarketingHandoffIdentityCommand;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.Map;
import java.util.Set;

/** 合成隔离验收进程，经标准输入输出送定序请求；不注册任何服务入口。 */
public final class MarketingHandoffIdentityRehearsal {
    public static void main(String[] args) throws Exception {
        var wire = System.out;
        System.setOut(System.err);
        var mockAuth = new MarketingHandoffIdentityQueryTest();
        mockAuth.setup();
        boolean trade = args.length == 2 && "trade-receipt".equals(args[1]);
        if (trade) mockAuth.prepareTradeReceiptFixture();
        var issuer = mockAuth.rehearsalIssuer();
        var receiptKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var admission = new MarketingHandoffIdentityAdmission(mockAuth.rehearsalRepository(),
                Map.of("test-handoff-signer", issuer.getPublic()),
                Map.of("marketing-rehearsal", ServiceIdentityCrypto.decodePublicKey(args[0])),
                Set.of(AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY), Clock.systemUTC());
        var json = new ObjectMapper().findAndRegisterModules();
        wire.println(json.writeValueAsString(Map.of("ingressKey", ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()),
                "receiptKey", ServiceIdentityCrypto.encodePublicKey(receiptKey.getPublic()))));
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = input.readLine()) != null;) {
            var request = json.readTree(line);
            Object result;
            try {
                result = switch (request.path("op").asText()) {
                    case "ingress" -> mockAuth.rehearsalIngress(
                            json.treeToValue(request.get("command"), MarketingHandoffIdentityCommand.class));
                    case "check" -> admission.checkAndIssue(
                            json.treeToValue(request.get("command"), MarketingHandoffIdentityCommand.class),
                            json.treeToValue(request.get("binding"), RequestBinding.class),
                            request.get("digest").asText(), json.treeToValue(request.get("ingress"), AuthzResponse.class),
                            json.treeToValue(request.get("proof"), CallerProof.class),
                            "auth-receipt-rehearsal", receiptKey.getPrivate());
                    case "trade-proof" -> {
                        if (!trade) throw new IllegalArgumentException("未启用隔离签收验收");
                        yield mockAuth.rehearsalTradeProof(request.path("user").longValue(),
                                request.path("operation").textValue(), request.path("body").binaryValue(),
                                request.path("path").textValue());
                    }
                    case "grant-trade-receipt" -> {
                        if (!trade) throw new IllegalArgumentException("未启用隔离签收验收");
                        mockAuth.grantTradeReceiptFixture();
                        yield Map.of("granted", true);
                    }
                    case "revoke" -> {
                        mockAuth.rehearsalRepository().mutateUsers(java.util.List.of(3L), "TEST_REVOKED", false,
                                tx -> tx.update("UPDATE auth_user_role SET active=0 WHERE user_id=3"));
                        yield Map.of("revoked", true);
                    }
                    default -> throw new IllegalArgumentException("unknown rehearsal operation");
                };
            } catch (AuthzException rejected) {
                result = Map.of("error", rejected.code().name());
            }
            wire.println(json.writeValueAsString(result));
        }
    }
}
