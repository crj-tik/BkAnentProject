package com.bkanent.listing.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rpc.ListingSalesFactsRpcService;
import com.bkanent.common.sales.SalesReportFacts;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.service.ListingSalesFactsService;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.*;

/** Auth 短票和独立 Platform 服务证明同时校验，普通业务读/API/Agent 不能成为本接口调用者。 */
@DubboService(group="sales-facts",version="1.0",serialization="fastjson2ctor",preferSerialization="fastjson2ctor")
public class ListingSalesFactsRpcServiceImpl implements ListingSalesFactsRpcService {
    private static final String CALLER="platform-operations-service",AUDIENCE="listing-master-service",CALLER_KEY="platform-sales-report-current";
    private final ListingSalesFactsService service;
    private final java.util.function.Supplier<Map<String,PublicKey>> authorityKeys;
    private final String platformPublicKey;
    private final String keyId;
    private final String keyFile;
    private volatile PrivateKey signingKey;
    @Value("${listing.sales-report.projection-enabled:false}") private boolean projectionEnabled;

    @Autowired
    public ListingSalesFactsRpcServiceImpl(ListingSalesFactsService service,ListingAuthorizationProperties authorization,
            @Value("${listing.sales-report.platform-public-key:}") String platformPublicKey,
            @Value("${service.identity.key-id:}") String keyId,
            @Value("${service.identity.private-key-file:}") String keyFile) {
        this.service=service;this.authorityKeys=authorization::decodedAuthorityPublicKeys;
        this.platformPublicKey=platformPublicKey;this.keyId=keyId;this.keyFile=keyFile;
    }

    @Override public SalesReportFacts.Reply read(SalesReportScopeReceipt scope,CallerProof proof) {
        if(scope==null||proof==null||!CALLER_KEY.equals(proof.keyId()))throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        if(platformPublicKey==null||platformPublicKey.isBlank()||keyId==null||keyId.isBlank()||keyFile==null||keyFile.isBlank())
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        try{
            verify(scope,proof,Instant.now());
        }catch(AuthzException e){throw authError(e);}
        catch(IllegalArgumentException e){throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);}
        try{
            var signing=privateKey();
            var result=projectionEnabled?service.registerRead(scope,()->verify(scope,proof,Instant.now())):service.read(scope);
            verify(scope,proof,Instant.now()); // 查询期限/授权短票已失效则不返旧数据。
            return SalesReportFacts.sign(result,keyId,signing);
        }catch(RagException failure){throw failure;}
        catch(AuthzException failure){throw authError(failure);}
        catch(RuntimeException failure){throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);}
    }
    @Override public SalesReportFacts.Reply refreshRegistered(String ref,CallerProof proof){
        if(!projectionEnabled)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        if(proof==null||!CALLER_KEY.equals(proof.keyId()))throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        try{
            verifyProjection(ref,proof,Instant.now());var signing=privateKey();
            var result=service.refreshRegistered(ref,SalesReportFacts.projectionProofHash(proof),()->verifyProjection(ref,proof,Instant.now()));
            verifyProjection(ref,proof,Instant.now());
            return SalesReportFacts.sign(result,keyId,signing);
        }catch(RagException e){throw e;}catch(AuthzException e){throw authError(e);}
        catch(IllegalArgumentException e){throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);}
        catch(RuntimeException e){throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);}
    }
    private void verifyProjection(String ref,CallerProof proof,Instant now){
        if(!UUID.fromString(proof.requestId()).toString().equals(proof.requestId()))throw new IllegalArgumentException();
        AuthzSignature.verifyCallerProof(proof,CALLER,AUDIENCE,AuthzRpcOperation.READ_LISTING_SALES_REPORT_PROJECTION,
                proof.requestId(),SalesReportFacts.projectionRequestHash(ref),proof.nonce(),Set.of(AuthzRpcOperation.READ_LISTING_SALES_REPORT_PROJECTION),
                Map.of(CALLER_KEY,ServiceIdentityCrypto.decodePublicKey(platformPublicKey)),now);
    }
    private void verify(SalesReportScopeReceipt scope,CallerProof proof,Instant now){
        scope.verifyScope(scope.target(),authorityKeys.get(),now);
        if(proof.expiresAtEpochSecond()>scope.expiresAtEpochSecond()||proof.issuedAtEpochSecond()<scope.issuedAtEpochSecond())
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        try{if(!UUID.fromString(proof.requestId()).toString().equals(proof.requestId()))throw new IllegalArgumentException();}
        catch(IllegalArgumentException e){throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);}
        AuthzSignature.verifyCallerProof(proof,CALLER,AUDIENCE,AuthzRpcOperation.READ_LISTING_SALES_FACTS,
                proof.requestId(),scope.digest(),proof.nonce(),Set.of(AuthzRpcOperation.READ_LISTING_SALES_FACTS),
                Map.of(CALLER_KEY,ServiceIdentityCrypto.decodePublicKey(platformPublicKey)),now);
    }
    private PrivateKey privateKey(){
        var key=signingKey;if(key!=null)return key;
        synchronized(this){if(signingKey==null)signingKey=ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile));return signingKey;}
    }
    private static RagException authError(AuthzException e){
        return new RagException(switch(e.code()){
            case EXPIRED -> RagErrorCode.AUTHENTICATION_EXPIRED;
            case PERMISSION_DENIED,CONTEXT_CONFLICT -> RagErrorCode.FORBIDDEN;
            case AUTHORIZATION_UNAVAILABLE -> RagErrorCode.DEPENDENCY_UNAVAILABLE;
            default -> RagErrorCode.AUTHENTICATION_FAILED;
        });
    }
}
