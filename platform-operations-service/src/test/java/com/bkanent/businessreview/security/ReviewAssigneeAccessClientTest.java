package com.bkanent.businessreview.security;

import com.bkanent.common.authz.*;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReviewAssigneeAccessClientTest {
    private static final String WRITE=ReviewAssigneeScopeReceipt.WRITE,CONFIRM=ReviewAssigneeScopeReceipt.CONFIRM;
    @Test void exactCurrentSignedRequestAndIndependentReturnedRosterRequired()throws Exception{
        var generator=KeyPairGenerator.getInstance("Ed25519");var auth=generator.generateKeyPair();var platform=generator.generateKeyPair();
        var calls=new AtomicInteger();var forged=new AtomicBoolean();
        var client=new ReviewAssigneeAccessClient((operation,original,digest,ingress,caller)->{
            calls.incrementAndGet();var now=Instant.now();
            AuthzSignature.verifyCallerProof(caller,ReviewAssigneeScopeReceipt.CALLER,"auth-service",ReviewAssigneeScopeReceipt.RPC,
                    caller.requestId(),ReviewAssigneeScopeReceipt.callerHash(operation,ingress,original),caller.nonce(),
                    Set.of(ReviewAssigneeScopeReceipt.RPC),Map.of("review-platform",platform.getPublic()),now);
            ReviewAssigneeScopeReceipt.requireOriginal(operation,ingress,original,digest,now);
            return ReviewAssigneeScopeReceipt.issue(operation,ingress,original,caller,
                    21,100,101,501,List.of(new ReviewAssigneeScopeReceipt.Member(22,"合成员工")),1,1,
                    now,now.plusSeconds(5).getEpochSecond(),"auth",forged.get()?platform.getPrivate():auth.getPrivate());
        },"review-platform",platform.getPrivate(),Map.of("auth",auth.getPublic()),Clock.systemUTC());
        var scope=new TrustedStoreScopePort.StoreScope(21,501,Set.of(WRITE,CONFIRM),1,100L,101L);
        String root="/platform-operations/reviews",id="07baf138-5643-4d8c-8fdf-67b9b7b74653";
        try(var ingress=open(auth,"GET",root+"/assignees",WRITE)){
            assertEquals(List.of(new ReviewAssigneePort.Member(22,"合成员工")),client.candidates(scope,WRITE));
            assertThrows(AuthzException.class,()->client.candidates(scope,CONFIRM));
            assertEquals(1,calls.get());
            forged.set(true);
            assertThrows(AuthzException.class,()->client.candidates(scope,WRITE));
            forged.set(false);
            assertThrows(AuthzException.class,()->client.candidates(new TrustedStoreScopePort.StoreScope(21,502,Set.of(WRITE),1,100L,101L),WRITE));
            assertThrows(AuthzException.class,()->client.candidates(new TrustedStoreScopePort.StoreScope(21,501,Set.of(WRITE),1,200L,101L),WRITE));
            assertThrows(AuthzException.class,()->client.candidates(new TrustedStoreScopePort.StoreScope(21,501,Set.of(WRITE),1,100L,102L),WRITE));
            assertThrows(AuthzException.class,()->client.candidates(new TrustedStoreScopePort.StoreScope(21,501,Set.of(WRITE),1),WRITE));
            assertEquals(2,calls.get());
        }
        try(var ingress=open(auth,"POST",root+"/"+id+"/plans",WRITE)){
            ReviewAssigneePort.requireLive(client.requireMembersUntil(scope,WRITE,Set.of(22L)));
            assertThrows(AuthzException.class,()->client.requireMembersUntil(scope,WRITE,Set.of(99L)));
            assertThrows(AuthzException.class,()->client.requireMembersUntil(scope,WRITE,Set.of()));
        }
        try(var ingress=open(auth,"POST",root+"/"+id+"/plans/confirm",CONFIRM)){
            ReviewAssigneePort.requireLive(client.requireMembersUntil(scope,CONFIRM,Set.of(22L)));
            assertThrows(AuthzException.class,()->client.requireMembersUntil(scope,WRITE,Set.of(22L)));
        }
        assertThrows(AuthzException.class,()->client.candidates(scope,WRITE));
        assertThrows(AuthzException.class,()->ReviewAssigneePort.requireLive(Instant.now().getEpochSecond()));
        System.out.println("SALES33_PLATFORM_ASSIGNEE_EXACT_AUTH_RECEIPT_AND_MEMBERSHIP_OK");
    }
    private static AuthzRequestScope.Scope open(KeyPair auth,String method,String path,String operation){
        var ids=Map.of(AuthzContract.COMPANY_IDENTITY,100L,AuthzContract.ORG_STORE_IDENTITY,101L,"STORE",501L);
        var permissions=List.of(operation);var now=Instant.now();long second=now.getEpochSecond();
        byte[] random=new byte[32];new java.security.SecureRandom().nextBytes(random);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(random),request=UUID.randomUUID().toString(),token="review-scope-fixture";
        byte[] body="GET".equals(method)?new byte[0]:"fixture-plan".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String bodyHash=AuthzCanonicalHash.bodyHash(body);
        var binding=new RequestBinding("gateway",ReviewAssigneeScopeReceipt.CALLER,method,path,path,List.of(),request,null,null,bodyHash,bodyHash,nonce,second,second+30);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot("21",1,1,false,permissions,null,ids,AuthzContract.ALGORITHM,"auth",null),auth.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snap);
        var context=AuthzSignature.sign(new AuthorizationContext("21",1,1,hash,permissions,ReviewAssigneeScopeReceipt.CALLER,request,null,null,bodyHash,
                AuthzCanonicalHash.resolveRequestHash(token,binding),nonce,second,second+30,second+30,ids,AuthzContract.ALGORITHM,"auth",null),auth.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness("21",1,1,AuthorizationStatus.ACTIVE,hash,second,second+25,nonce,AuthzContract.ALGORITHM,"auth",null),auth.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snap,context,fresh),binding,token,ReviewAssigneeScopeReceipt.CALLER,method,path,
                null,body,Map.of("auth",auth.getPublic()),now);
    }
}
