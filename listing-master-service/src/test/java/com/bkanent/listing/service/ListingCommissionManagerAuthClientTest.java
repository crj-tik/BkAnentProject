package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;

class ListingCommissionManagerAuthClientTest {
    @Test void requestBoundExactManagerProofIsPreparedOutsideLockAndReverifiedWithoutAnotherRpc() throws Exception {
        var generator=KeyPairGenerator.getInstance("Ed25519");
        var auth=generator.generateKeyPair();var listing=generator.generateKeyPair();
        var base=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var time=new AtomicReference<>(base);
        var clock=new Clock(){@Override public ZoneId getZone(){return ZoneId.of("UTC");}
            @Override public Clock withZone(ZoneId z){return this;}
            @Override public Instant instant(){return time.get();}};
        var calls=new AtomicInteger();
        var client=new ListingCommissionManagerAuthClient((target,original,digest,authorization,caller)->{
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            calls.incrementAndGet();
            AuthzSignature.verifyCallerProof(caller,ListingCommissionReviewStoreReceipt.CALLER,"auth-service",ListingCommissionReviewStoreReceipt.RPC,
                    caller.requestId(),ListingCommissionReviewStoreReceipt.callerHash(target,authorization,original),caller.nonce(),
                    java.util.Set.of(ListingCommissionReviewStoreReceipt.RPC),Map.of("listing-review",listing.getPublic()),time.get());
            ListingCommissionReviewStoreReceipt.requireOriginal(target,authorization,original,digest,time.get());
            return ListingCommissionReviewStoreReceipt.issue(target,authorization,original,caller,2,100,102,502,time.get(),
                    time.get().plusSeconds(5).getEpochSecond(),"auth",auth.getPrivate());
        },"listing-review",listing.getPrivate(),Map.of("auth",auth.getPublic()),clock);
        String id=UUID.randomUUID().toString();
        var item=new ListingCommissionAuthority.Target(id,1,UUID.randomUUID().toString(),UUID.randomUUID().toString(),"SELLER",100,1,901,101,3,"a".repeat(64));
        var handler=new ListingCommissionAuthority.Handler(1,901);
        String path="/listings/commissions/"+id+"/review-issue/v1";
        try(var scope=signed(auth,base,"POST",path,List.of(ListingCommissionReviewStoreReceipt.OPERATION))) {
            var prepared=client.prepare(item,handler);assertNotNull(prepared);assertEquals(1,calls.get());
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                client.requireCurrent(prepared,item,handler);assertEquals(1,calls.get());
                assertThrows(IllegalStateException.class,()->client.prepare(item,handler));
                var drift=new ListingCommissionAuthority.Target(id,1,item.signingId(),item.completionRef(),item.feeSide(),100,1,901,101,4,item.commissionDataHash());
                assertThrows(AuthzException.class,()->client.requireCurrent(prepared,drift,handler));
                assertThrows(AuthzException.class,()->client.requireCurrent(prepared,item,new ListingCommissionAuthority.Handler(3,903)));
                time.set(base.plusSeconds(5));
                assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->client.requireCurrent(prepared,item,handler)).code());
                assertEquals(1,calls.get());
            } finally {TransactionSynchronizationManager.setActualTransactionActive(false);}
        }
        time.set(base);
        try(var scope=signed(auth,base,"POST",path,List.of("listing.commission.read.own"))) {
            assertNull(client.prepare(item,handler));assertEquals(1,calls.get());
        }
        try(var scope=signed(auth,base,"GET","/listings/commissions/issues/store/v1",List.of(ListingCommissionReviewStoreReceipt.OPERATION))) {
            assertTrue(client.canReview(item,handler));assertEquals(2,calls.get());
        }
        try(var scope=signed(auth,base,"GET","/listings/commissions/"+id+"/v1",List.of(ListingCommissionReviewStoreReceipt.OPERATION))) {
            assertTrue(client.canReview(item,handler));assertEquals(3,calls.get());
        }
        try(var scope=signed(auth,base,"GET","/listings/commissions/"+UUID.randomUUID()+"/v1",List.of(ListingCommissionReviewStoreReceipt.OPERATION))) {
            assertNull(client.prepare(item,handler));assertEquals(3,calls.get());
        }
        System.out.println("LISTING_COMMISSION_MANAGER_PREPARED_EXACT_AND_LOCAL_REVERIFY_OK");
    }

    private static AuthzRequestScope.Scope signed(KeyPair auth,Instant instant,String method,String path,List<String> operations) {
        var ids=Map.of(AuthzContract.COMPANY_IDENTITY,100L,AuthzContract.ORG_STORE_IDENTITY,102L,"STORE",502L);
        long now=instant.getEpochSecond();byte[] random=new byte[32];new java.security.SecureRandom().nextBytes(random);
        byte[] body=("POST".equals(method)?"synthetic review":"").getBytes(StandardCharsets.UTF_8);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(random),request=UUID.randomUUID().toString(),token="fixture-commission-review";
        var binding=new RequestBinding("gateway",ListingCommissionReviewStoreReceipt.CALLER,method,path,path,List.of(),request,null,null,
                AuthzCanonicalHash.bodyHash(body),"b".repeat(64),nonce,now,now+30);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot("2",1,1,false,operations,null,ids,AuthzContract.ALGORITHM,"auth",null),auth.getPrivate());
        var hash=AuthzCanonicalHash.snapshotHash(snap);
        var context=AuthzSignature.sign(new AuthorizationContext("2",1,1,hash,operations,ListingCommissionReviewStoreReceipt.CALLER,request,null,null,
                binding.policyDigest(),AuthzCanonicalHash.resolveRequestHash(token,binding),nonce,now,now+30,now+30,ids,
                AuthzContract.ALGORITHM,"auth",null),auth.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness("2",1,1,AuthorizationStatus.ACTIVE,hash,now,now+25,nonce,AuthzContract.ALGORITHM,"auth",null),auth.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snap,context,fresh),binding,token,ListingCommissionReviewStoreReceipt.CALLER,method,path,null,body,
                Map.of("auth",auth.getPublic()),instant);
    }
}
