package com.bkanent.common.listing;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.rag.RagAuthEnvelope;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;

/** V3 对单套房源的管理态引用，只表示一次读取，不授予上架或代办能力。 */
public final class StudioManagedListingRef {
    public static final String CONSUMER="agent-service", PROVIDER="listing-master-service";
    private StudioManagedListingRef(){}
    public record Request(String requestId,long listingId,Long expectedVersion,String authorizationHash) implements Serializable {
        public Request {
            if(requestId==null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    || listingId<=0 || expectedVersion!=null && expectedVersion<0
                    || authorizationHash==null || !authorizationHash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("房源引用请求无效");
        }
        public String digest(){return hash("v3.managed-listing.read.request.1",requestId,Long.toString(listingId),
                expectedVersion==null?"-":expectedVersion.toString(),authorizationHash);}
    }
    public record Fact(long listingId,long rowVersion,String status,String title) implements Serializable {
        public Fact {
            if(listingId<=0 || rowVersion<0 || status==null || !status.matches("[A-Z][A-Z0-9_]{0,63}")
                    || title==null || title.length()>160 || title.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("房源引用结果无效");
        }
    }
    public record Reply(Fact fact, RagAuthEnvelope proof) implements Serializable {}
    public static String responseDigest(Request r,Fact f){return hash("v3.managed-listing.read.response.1",r.digest(),
            Long.toString(f.listingId()),Long.toString(f.rowVersion()),f.status(),f.title());}
    private static String hash(String... parts){
        // 分段长度和用途一同纳入摘要，管理行版本不借用检索索引版本。
        var b=new StringBuilder();for(String part:parts)b.append(part.length()).append(':').append(part);
        return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));
    }
}
