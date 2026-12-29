package com.bkanent.listing.rpc;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ReviewListingSourceRpcService;
import com.bkanent.common.sales.ReviewListingSourceFacts;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.service.ListingSalesFactsService;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;

/** 仅精确只读source核验，独立Config默认关闭。绝不注册刷新投影或返回逐笔事实。 */
@DubboService(group="review-listing-source",version="1.0",serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
public final class ReviewListingSourceRpcProvider implements ReviewListingSourceRpcService {
    private final ListingSalesFactsService sales;
    private final Supplier<Map<String,PublicKey>> authority;
    private final String platformKeyId,platformPublicKey,listingKeyId;
    private final Supplier<PrivateKey> signing;
    private final boolean enabled;
    private final Clock clock;
    @Autowired
    public ReviewListingSourceRpcProvider(ListingSalesFactsService sales,ListingAuthorizationProperties auth,
            @Value("${listing.review-source.enabled:false}")boolean enabled,
            @Value("${listing.review-source.platform-key-id:}")String platformKeyId,
            @Value("${listing.review-source.platform-public-key:}")String platformPublicKey,
            @Value("${service.identity.key-id:}")String listingKeyId,
            @Value("${service.identity.private-key-file:}")String keyFile){
        this(sales,auth::decodedAuthorityPublicKeys,enabled,platformKeyId,platformPublicKey,listingKeyId,
                ()->ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile)),Clock.systemUTC());
    }
    public ReviewListingSourceRpcProvider(ListingSalesFactsService sales,Supplier<Map<String,PublicKey>> authority,boolean enabled,
            String platformKeyId,String platformPublicKey,String listingKeyId,Supplier<PrivateKey> signing,Clock clock){
        this.sales=sales;this.authority=authority;this.enabled=enabled;this.platformKeyId=platformKeyId;this.platformPublicKey=platformPublicKey;
        this.listingKeyId=listingKeyId;this.signing=signing;this.clock=clock;
    }
    @Override public ReviewListingSourceFacts.Summary read(ReviewListingSourceScope.Receipt scope,CallerProof proof){
        if(!enabled||platformKeyId.isBlank()||platformPublicKey.isBlank()||listingKeyId.isBlank())throw unavailable();
        if(scope==null||proof==null)throw denied();
        try{
            var keys=authority.get();var platform=ServiceIdentityCrypto.decodePublicKey(platformPublicKey);
            if(keys.isEmpty()||keys.containsValue(platform)||!platformKeyId.equals(proof.keyId()))throw denied();
            var listingKey=signing.get();var otherKeys=new ArrayList<>(keys.values());otherKeys.add(platform);
            ReviewListingSourceScope.requireSeparateSigningKey(listingKey,otherKeys);
            verify(scope,proof,keys,platform);
            var raw=sales.readReviewSource(scope); // 实际只读快照查询，无 registerRead/refreshRegistered 或写入。
            verify(scope,proof,keys,platform);
            return ReviewListingSourceFacts.issue(scope,proof,raw,listingKeyId,listingKey,clock.instant());
        }catch(AuthzException e){throw e;}
        catch(com.bkanent.common.rag.RagException e){
            throw new AuthzException(e.code()==com.bkanent.common.rag.RagErrorCode.SOURCE_VERSION_CONFLICT
                    ?AuthzErrorCode.CONTEXT_CONFLICT:AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }catch(RuntimeException e){throw unavailable();}
    }
    private void verify(ReviewListingSourceScope.Receipt scope,CallerProof proof,Map<String,PublicKey> keys,PublicKey platform){
        var now=clock.instant();scope.verifyScope(keys,now);
        if(proof.issuedAtEpochSecond()<scope.issuedAtEpochSecond()||proof.expiresAtEpochSecond()>scope.expiresAtEpochSecond())throw denied();
        AuthzSignature.verifyCallerProof(proof,ReviewListingSourceScope.CALLER,ReviewListingSourceScope.LISTING,ReviewListingSourceScope.READ,
                proof.requestId(),scope.digest(),proof.nonce(),Set.of(ReviewListingSourceScope.READ),Map.of(platformKeyId,platform),now);
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
