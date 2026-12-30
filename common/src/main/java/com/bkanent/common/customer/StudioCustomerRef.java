package com.bkanent.common.customer;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.rag.RagAuthEnvelope;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;

/** 对话只读取经用户明确选择的客户角色来源或原买方项目关系，不提供按人找档、写入或身份核验。 */
public final class StudioCustomerRef {
    public static final String CONSUMER = "agent-service", PROVIDER = "customer-service";
    public static final String BUYER = "BUYER", OWNER = "OWNER", BUYER_PROJECT_RELATION = "BUYER_PROJECT_RELATION";
    public static final String DEFAULT_KEY_ID = "agent-customer-studio-ref-current";
    private StudioCustomerRef() {}

    public static boolean supported(String type) {
        return BUYER.equals(type) || OWNER.equals(type) || BUYER_PROJECT_RELATION.equals(type);
    }

    public record Request(String requestId, String type, long id, Long expectedVersion,
                          String authorizationHash) implements Serializable {
        public Request {
            require(requestId != null && requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    && supported(type) && id > 0 && (expectedVersion == null || expectedVersion > 0)
                    && hashValue(authorizationHash));
        }
        public String digest() {
            return hash("v3.customer-reference.read.request.1",requestId,type,Long.toString(id),
                    text(expectedVersion),authorizationHash);
        }
    }

    /** version 是角色版本或关系版本，不是需求版本；relation 原档编号仅对该关系当前经办人返回。 */
    public record Fact(String type, long id, long version, Long demandVersion, Long sourceProfileId,
                       String projectKey, String bindingRef) implements Serializable {
        public Fact {
            boolean relation = BUYER_PROJECT_RELATION.equals(type);
            require(supported(type) && id > 0 && version > 0
                    && (demandVersion == null || BUYER.equals(type) && demandVersion > 0)
                    && (relation ? (sourceProfileId == null || sourceProfileId > 0)
                        && hashValue(projectKey) && hashValue(bindingRef)
                        : sourceProfileId == null && projectKey == null && bindingRef == null));
        }
        @Override public String toString() { return "StudioCustomerReferenceFact[受限]"; }
    }

    public record Reply(Fact fact, RagAuthEnvelope proof) implements Serializable {
        public Reply { require(fact != null && proof != null); }
    }
    public static String responseDigest(Request r, Fact f) {
        require(r != null && f != null && r.type().equals(f.type()) && r.id() == f.id()
                && (r.expectedVersion() == null || r.expectedVersion() == f.version()));
        return hash("v3.customer-reference.read.response.1",r.digest(),f.type(),Long.toString(f.id()),
                Long.toString(f.version()),text(f.demandVersion()),text(f.sourceProfileId()),
                text(f.projectKey()),text(f.bindingRef()));
    }

    // 长度前缀和空值标记区分实际源及可空独立需求版本，不采用 Person 或其他业务用途摘要。
    private static String text(Object o) { return o == null ? "0" : "1"+o; }
    private static boolean hashValue(String s) { return s != null && s.matches("[0-9a-f]{64}"); }
    private static void require(boolean valid) { if (!valid) throw new IllegalArgumentException("客户引用无效"); }
    private static String hash(String... parts) {
        var b=new StringBuilder();
        for(String p:parts)b.append(p.length()).append(':').append(p);
        return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));
    }
}
