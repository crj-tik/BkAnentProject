package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.UUID;
import org.springframework.core.env.Environment;

/** 技术隔离闸：配置误开到非回环时直接拒绝启动。 */
public final class HandoffIsolatedAdminSupport {
    public static final String PROFILE="handoff-rehearsal";
    private static final String LIVE_PROBE="bkanent:handoff:isolation:customer-live-challenge:v1";
    private HandoffIsolatedAdminSupport() { }
    public static void requireLoopback(Environment env) {
        String http=env.getProperty("server.address","");
        String dubbo=System.getenv("DUBBO_IP_TO_BIND");
        if (!"127.0.0.1".equals(http) || !("::1".equals(dubbo) || "127.0.0.1".equals(dubbo)))
            throw new IllegalStateException("隔离交接登记只能在明确指定的回环 HTTP 与回环 Dubbo 上启动");
    }
    public static String proveCustomerLive(MarketingHandoffFirstView.Permit p,UUID challenge,PrivateKey customer) {
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(LIVE_PROBE,AuthzContract.ALGORITHM,body(p,challenge),customer));
    }
    public static void verifyCustomerLive(MarketingHandoffFirstView.Permit p,UUID challenge,String proof,PublicKey customer) {
        AuthzContract.check(proof!=null && ServiceIdentityCrypto.verify(LIVE_PROBE,AuthzContract.ALGORITHM,body(p,challenge),
                ServiceIdentityCrypto.decodeSignature(proof),customer),AuthzErrorCode.PERMISSION_DENIED);
    }
    private static byte[] body(MarketingHandoffFirstView.Permit p,UUID challenge) {
        AuthzContract.require(p!=null && p.signature()!=null && challenge!=null);
        return (p.offerHash()+"\n"+p.challenge()+"\n"+p.signature()+"\n"+challenge).getBytes(StandardCharsets.US_ASCII);
    }
}
