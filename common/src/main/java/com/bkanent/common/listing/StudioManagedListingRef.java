package com.bkanent.common.listing;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.rag.RagAuthEnvelope;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;

/** V3 对单套房源的管理态引用，只表示一次读取，不授予上架或代办能力。 */
public final class StudioManagedListingRef {
    public static final String CONSUMER="agent-service", PROVIDER="listing-master-service";
    private StudioManagedListingRef(){}
    public record Request(String requestId,long listingId,Long expectedVersion,String authorizationHash,boolean ownOnly) implements Serializable {
        // 四参及未带 ownOnly 的旧序列化请求仍走原签名摘要。
        public Request(String requestId,long listingId,Long expectedVersion,String authorizationHash){this(requestId,listingId,expectedVersion,authorizationHash,false);}
        public Request {
            if(requestId==null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    || listingId<=0 || expectedVersion!=null && expectedVersion<0 || ownOnly && expectedVersion==null
                    || authorizationHash==null || !authorizationHash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("房源引用请求无效");
        }
        public String digest(){return hash(ownOnly?"v3.managed-listing.own-generation.read.request.1":"v3.managed-listing.read.request.1",requestId,Long.toString(listingId),
                expectedVersion==null?"-":expectedVersion.toString(),authorizationHash);}
    }
    public record Fact(long listingId,long rowVersion,String status,String title,ListingSourceSnapshot generationSource) implements Serializable {
        public Fact(long listingId,long rowVersion,String status,String title){this(listingId,rowVersion,status,title,null);}
        public Fact {
            if(listingId<=0 || rowVersion<0 || status==null || !status.matches("[A-Z][A-Z0-9_]{0,63}")
                    || title==null || title.length()>160 || title.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("房源引用结果无效");
        }
    }
    public record Reply(Fact fact, RagAuthEnvelope proof) implements Serializable {}
    public static String responseDigest(Request r,Fact f){
        if(!r.ownOnly()){
            if(f.generationSource()!=null)throw new IllegalArgumentException("普通读不返回生成来源");
            return hash("v3.managed-listing.read.response.1",r.digest(),Long.toString(f.listingId()),Long.toString(f.rowVersion()),f.status(),f.title());
        }
        var s=f.generationSource();
        if(s==null||!new ListingRef("legacy-local",Long.toString(f.listingId())).equals(s.listingRef())
                ||!("listing-v"+f.rowVersion()).equals(s.revision())||!"ON_SALE".equals(f.status())
                ||!"ON_SALE".equals(s.facts().attributes().get("status"))
                ||!java.util.Set.of("layout","status").containsAll(s.facts().attributes().keySet())||!s.facts().unknownFields().isEmpty()
                ||!(s.dataMode()==ListingDataMode.UNKNOWN||s.dataMode()==ListingDataMode.REAL)
                ||s.facts().totalPrice()!=null&&(!"CNY".equals(s.facts().totalPrice().currency())||s.facts().totalPrice().unit()!=ListingMoney.Unit.YUAN)
                ||!s.contentHash().equals(ListingSnapshotFactory.contentHash(s.listingRef(),s.dataMode(),s.datasetId(),s.facts())))
            throw new IllegalArgumentException("纯生成事实未绑定原管理行");
        return hash("v3.managed-listing.own-generation.read.response.1",r.digest(),Long.toString(f.listingId()),Long.toString(f.rowVersion()),
                f.status(),f.title(),s.revision(),s.contentHash(),s.observedAt().toString());
    }
    private static String hash(String... parts){
        // 分段长度和用途一同纳入摘要，管理行版本不借用检索索引版本。
        var b=new StringBuilder();for(String part:parts)b.append(part.length()).append(':').append(part);
        return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));
    }
}
