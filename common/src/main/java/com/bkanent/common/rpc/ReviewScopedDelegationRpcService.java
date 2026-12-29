package com.bkanent.common.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Map;

/** 两个定向复盘方法；不接受任意RPC转发，无通用代理。 */
public interface ReviewScopedDelegationRpcService {
    Reply prepare(ReviewScopedDelegation.Admission admission,byte[] originalBody);
    Reply confirm(ReviewScopedDelegation.Admission admission,byte[] originalBody);
    record Reply(String executionHash,String admissionHash,String requestId,String resultJson,long issuedAt,String keyId,String signature) implements Serializable {
        private static final String DOMAIN="bkanent:scoped-review:actual-domain-reply:v1";
        public static Reply issue(ReviewScopedDelegation.Admission call,String result,String keyId,PrivateKey key,Instant now){
            // 同业务原键恢复仍须当前这一次完整签名请求；旧时间窗口内的应答也不得充当新验权。
            var unsigned=new Reply(call.intent().executionHash(),call.platformHash(),call.intent().requestId(),result,now.getEpochSecond(),keyId,null);
            unsigned.bound(call,now);
            return new Reply(unsigned.executionHash,unsigned.admissionHash,unsigned.requestId,result,unsigned.issuedAt,keyId,
                    ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.bytes(),key)));
        }
        public void verify(ReviewScopedDelegation.Admission call,Map<String,PublicKey> keys,Instant now){
            bound(call,now);var key=keys.get(keyId);
            if(key==null||signature==null||!ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,bytes(),
                    ServiceIdentityCrypto.decodeSignature(signature),key))throw denied();
        }
        private void bound(ReviewScopedDelegation.Admission call,Instant now){
            if(!call.intent().executionHash().equals(executionHash)||!call.platformHash().equals(admissionHash)||!call.intent().requestId().equals(requestId)
                    ||resultJson==null||resultJson.getBytes(StandardCharsets.UTF_8).length>65536
                    ||issuedAt<call.bound().context().issuedAtEpochSecond()||issuedAt>now.getEpochSecond()
                    ||now.getEpochSecond()>=Math.min(call.deadline(),call.agentProof().expiresAtEpochSecond()))throw denied();
        }
        private byte[] bytes(){return String.join("\n",keyId,executionHash,admissionHash,requestId,Long.toString(issuedAt),
                AuthzCanonicalHash.bodyHash(resultJson.getBytes(StandardCharsets.UTF_8))).getBytes(StandardCharsets.UTF_8);}
        private static AuthzException denied(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
        @Override public String toString(){return "ScopedReviewReply[受限]";}
    }
}
