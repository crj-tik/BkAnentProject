package com.bkanent.common.listing;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.rag.RagAuthEnvelope;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;

/** 只按已知工作的真实原申请核对受理事实；不读取业主正文，也不替代独立审核。 */
public final class StudioListingApplicationReceipt {
    private StudioListingApplicationReceipt(){}
    public record Request(String requestId,String workId,String runId,long listingId,String applicationId,long submittedVersion,String authorizationHash) implements Serializable {
        public Request {
            if(!valid(requestId)||!valid(workId)||!valid(runId)||listingId<=0||submittedVersion<0||applicationId==null
               ||!applicationId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
               ||authorizationHash==null||!authorizationHash.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("无效的原申请引用");
        }
        public String digest(){return hash("studio.listing-application.read-receipt.v1",requestId,workId,runId,Long.toString(listingId),applicationId,Long.toString(submittedVersion),authorizationHash);}
    }
    public record Reply(StudioListingApplication.Fact fact,RagAuthEnvelope proof) implements Serializable {
        public Reply{if(fact==null||proof==null)throw new IllegalArgumentException("原申请回执缺失");}
    }
    public static String responseDigest(Request request,StudioListingApplication.Fact fact){
        if(request==null||fact==null||request.listingId()!=fact.listingId()||request.submittedVersion()!=fact.submittedListingVersion()||!request.applicationId().equals(fact.applicationId()))throw new IllegalArgumentException("返回内容不是所选原申请");
        return hash("studio.listing-application.read-receipt-result.v1",request.digest(),fact.applicationId(),Long.toString(fact.listingId()),Long.toString(fact.submittedListingVersion()),fact.status());
    }
    private static boolean valid(String s){return s!=null&&s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static String hash(String... values){var buffer=new StringBuilder();for(String v:values)buffer.append(v.length()).append(':').append(v);return AuthzCanonicalHash.bodyHash(buffer.toString().getBytes(StandardCharsets.UTF_8));}
}
