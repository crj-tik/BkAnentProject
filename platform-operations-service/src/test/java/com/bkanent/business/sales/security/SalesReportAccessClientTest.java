package com.bkanent.business.sales.security;

import com.bkanent.common.authz.*;
import com.bkanent.common.sales.SalesReportFacts;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SalesReportAccessClientTest {
    @Test void verifiedScopeAndIndependentListingReplyBoundToExactOriginalRequest()throws Exception{
        var generator=KeyPairGenerator.getInstance("Ed25519");
        var auth=generator.generateKeyPair();var platform=generator.generateKeyPair();var listing=generator.generateKeyPair();
        var scopes=new AtomicInteger();var facts=new AtomicInteger();var projection=UUID.randomUUID().toString();
        var registeredCalls=new AtomicInteger();var sourceKey=new java.util.concurrent.atomic.AtomicReference<String>();var forged=new java.util.concurrent.atomic.AtomicBoolean();
        var client=new SalesReportAccessClient((target,original,digest,ingress,caller)->{
            scopes.incrementAndGet();
            var now=Instant.now();
            AuthzSignature.verifyCallerProof(caller,SalesReportScopeReceipt.CALLER,"auth-service",SalesReportScopeReceipt.RPC,
                    caller.requestId(),SalesReportScopeReceipt.callerHash(target,ingress,original),caller.nonce(),
                    Set.of(SalesReportScopeReceipt.RPC),Map.of("platform-sales-report-current",platform.getPublic()),now);
            SalesReportScopeReceipt.requireOriginal(target,ingress,original,digest,now);
            return SalesReportScopeReceipt.issue(target,ingress,original,caller,21,100,41L,101L,501L,List.of(),1,1,
                    now,now.plusSeconds(5).getEpochSecond(),"auth",auth.getPrivate());
        },(scope,caller)->{
            facts.incrementAndGet();var now=Instant.now();
            scope.verifyScope(scope.target(),Map.of("auth",auth.getPublic()),now);
            AuthzSignature.verifyCallerProof(caller,SalesReportScopeReceipt.CALLER,SalesReportScopeReceipt.LISTING,
                    AuthzRpcOperation.READ_LISTING_SALES_FACTS,caller.requestId(),scope.digest(),caller.nonce(),
                    Set.of(AuthzRpcOperation.READ_LISTING_SALES_FACTS),Map.of("platform-sales-report-current",platform.getPublic()),now);
            var reply=SalesReportFacts.complete(scope.target().month(),SalesReportFacts.scopeKey(scope),scope.digest(),List.of(),now.toEpochMilli(),List.of());
            sourceKey.set(reply.scopeKey());
            return SalesReportFacts.sign(reply.registered(projection),"listing",forged.get()?platform.getPrivate():listing.getPrivate());
        },(ref,caller)->{
            registeredCalls.incrementAndGet();var now=Instant.now();
            assertEquals(projection,ref);assertFalse(AuthzRequestScope.present());
            AuthzSignature.verifyCallerProof(caller,SalesReportScopeReceipt.CALLER,SalesReportScopeReceipt.LISTING,
                    AuthzRpcOperation.READ_LISTING_SALES_REPORT_PROJECTION,caller.requestId(),SalesReportFacts.projectionRequestHash(ref),caller.nonce(),
                    Set.of(AuthzRpcOperation.READ_LISTING_SALES_REPORT_PROJECTION),Map.of("platform-sales-report-current",platform.getPublic()),now);
            var reply=SalesReportFacts.complete("2026-11",sourceKey.get(),SalesReportFacts.projectionProofHash(caller),
                    List.of(),now.toEpochMilli(),List.of()).registered(ref);
            return SalesReportFacts.sign(reply,"listing",forged.get()?platform.getPrivate():listing.getPrivate());
        },"platform-sales-report-current",platform.getPrivate(),Map.of("auth",auth.getPublic()),Map.of("listing",listing.getPublic()),Clock.systemUTC());
        String path="/platform-operations/analytics/sales-reports/v1/months/2026-11";
        SalesReportScopeReceipt old;
        try(var scope=open(auth,path)){
            old=client.authorize("2026-11",SalesReportScopeReceipt.Scope.PERSONAL);
            var reply=client.read(old);assertTrue(reply.complete());assertEquals(old.digest(),reply.scopeReceiptDigest());
            assertEquals(1,scopes.get());assertEquals(1,facts.get());
            forged.set(true);
            assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->client.read(old)).code());
            forged.set(false);
            assertThrows(AuthzException.class,()->client.authorize("2026-10",SalesReportScopeReceipt.Scope.PERSONAL));
            assertThrows(AuthzException.class,()->client.authorize("2026-11",SalesReportScopeReceipt.Scope.COMPANY));
            assertEquals(1,scopes.get());assertEquals(2,facts.get());
        }
        try(var scope=open(auth,path)){
            assertThrows(AuthzException.class,()->client.read(old)); // 原签入换了，即使同一人/月份也不能借票。
            assertEquals(2,facts.get());
            assertThrows(AuthzException.class,()->client.readRegistered(projection,sourceKey.get(),"2026-11"));
        }
        assertEquals(projection,client.readRegistered(projection,sourceKey.get(),"2026-11").facts().projectionRef());
        assertEquals(1,registeredCalls.get());
        assertThrows(AuthzException.class,()->client.readRegistered(projection,sourceKey.get(),"2026-10"));
        forged.set(true);
        assertThrows(AuthzException.class,()->client.readRegistered(projection,sourceKey.get(),"2026-11"));
        assertEquals(3,registeredCalls.get());
        System.out.println("SALES_PLATFORM_EXACT_AUTH_SCOPE_AND_LISTING_REPLY_SIGNATURE_OK");
    }
    private static AuthzRequestScope.Scope open(KeyPair auth,String path){
        var ids=Map.of(AuthzContract.COMPANY_IDENTITY,100L,AuthzContract.ORG_STORE_IDENTITY,101L,"STORE",501L,"BROKER",41L);
        var permissions=List.of(SalesReportScopeReceipt.OWN);
        var now=Instant.now();long second=now.getEpochSecond();
        byte[] random=new byte[32];new java.security.SecureRandom().nextBytes(random);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(random),request=UUID.randomUUID().toString(),token="sales-scope-fixture";
        String bodyHash=AuthzCanonicalHash.bodyHash(new byte[0]);
        var binding=new RequestBinding("gateway",SalesReportScopeReceipt.CALLER,"GET",path,path,List.of(new RequestBinding.QueryParameter("scope","PERSONAL")),
                request,null,null,bodyHash,bodyHash,nonce,second,second+30);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot("21",1,1,false,permissions,null,ids,AuthzContract.ALGORITHM,"auth",null),auth.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snap);
        var context=AuthzSignature.sign(new AuthorizationContext("21",1,1,hash,permissions,SalesReportScopeReceipt.CALLER,request,null,null,bodyHash,
                AuthzCanonicalHash.resolveRequestHash(token,binding),nonce,second,second+30,second+30,ids,AuthzContract.ALGORITHM,"auth",null),auth.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness("21",1,1,AuthorizationStatus.ACTIVE,hash,second,second+25,nonce,AuthzContract.ALGORITHM,"auth",null),auth.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snap,context,fresh),binding,token,SalesReportScopeReceipt.CALLER,"GET",path,
                "scope=PERSONAL",new byte[0],Map.of("auth",auth.getPublic()),now);
    }
}
