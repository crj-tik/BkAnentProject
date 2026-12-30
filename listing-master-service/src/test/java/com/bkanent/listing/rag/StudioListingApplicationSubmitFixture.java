package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioListingApplication.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.*;
import com.bkanent.listing.customer.CustomerProfileVerifyClient;
import com.bkanent.listing.rpc.ListingBusinessSourceRpcServiceImpl;
import com.bkanent.listing.service.*;
import org.junit.jupiter.api.*;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static com.bkanent.common.listing.StudioListingApplication.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 手工登记走签名 HTTP；对话办理走真正的类型化提供端、原域事务和已签 Customer 回执。 */
abstract class StudioListingApplicationSubmitFixture extends ListingRegistrationHttpFixture {
    static final Map<String,Long> BROKER = Map.of("BROKER",41L,"COMPANY",100L,"ORG_STORE",88L);
    static final List<String> RIGHTS = List.of("customer.read", OPERATION);
    final String agentKey = UUID.randomUUID().toString(), listingKey = UUID.randomUUID().toString();
    final CustomerProfileVerifyRpcService customerPort = mock(CustomerProfileVerifyRpcService.class);
    final AtomicInteger ownerCalls = new AtomicInteger();
    Consumer<OwnerCheck> duringCustomer = check -> {};
    final byte[] agentSecret = agentKey.getBytes(StandardCharsets.US_ASCII), listingSecret = listingKey.getBytes(StandardCharsets.US_ASCII);
    final CustomerProfileVerifyClient client = new CustomerProfileVerifyClient();
    ListingBusinessSourceRpcServiceImpl port;
    long listing;
    boolean ownerVerified = true;
    boolean wrongSignature;
    long revision = 17;

    @BeforeEach void wirePorts() throws Exception {
        var cfg = new ListingAuthorizationProperties();
        cfg.setEnabled(true);
        cfg.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var transport = new ListingRagProperties();
        var peer = new ListingRagProperties.TrustedCaller();peer.setSecret(agentKey);peer.setCallerService(AGENT);
        transport.setTrustedCallers(Map.of("studio",peer));
        port = new ListingBusinessSourceRpcServiceImpl(null,cfg,null,null,json);
        var studioApplications = new ListingApplicationService(jdbc, tx.getTransactionManager(), service, outbox, receipts,
                client, new ListingApplicationReviewAuthorization(reviewScopes), history);
        ReflectionTestUtils.setField(port,"applicationSubmit",new StudioListingApplicationSubmit(studioApplications,cfg,transport));
        ReflectionTestUtils.setField(client,"customerProfileVerify",customerPort);
        ReflectionTestUtils.setField(client,"keyId","owner");
        ReflectionTestUtils.setField(client,"secret",listingKey);
        when(customerPort.verifyStudioListingApplicationOwner(any(),any(),any())).thenAnswer(inv -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            OwnerCheck check=inv.getArgument(0);
            RagAuthEnvelope caller=inv.getArgument(1);
            Delegation delegation=inv.getArgument(2);
            delegation.verify(check.command(),Map.of(KEY_ID,authority.getPublic()), Instant.now());
            RagRequestSigner.verify(caller,check.digest(),CUSTOMER,RagOperation.READ,check.requestId(),null,
                    new RagSigningKey("owner",LISTING,null,Set.of(RagOperation.READ),listingSecret),Instant.now());
            assertEquals(901L,check.ownerCustomerId());
            ownerCalls.incrementAndGet();
            duringCustomer.accept(check);
            Long v=ownerVerified ? revision : null;
            var proof=RagRequestSigner.sign(new RagAuthEnvelope(1,"owner",LISTING,CUSTOMER,RagOperation.READ,
                    check.requestId(),ownerResponseDigest(check,ownerVerified,v),RagActorMode.USER,caller.actorId(),
                    Instant.now().getEpochSecond(),caller.expiresAtEpochSecond(),null,null),wrongSignature ? agentSecret : listingSecret);
            return new OwnerReply(ownerVerified,v,proof);
        });

        var reg = accepted(registrationMvc.perform(signed(request("fixture-manual",null))).andReturn());
        listing=reg.path("id").longValue();
        assertEquals(0,reg.path("version").longValue());
    }

    record Call(Command c, Delegation d) {}
    com.bkanent.common.listing.StudioListingApplication.Reply submit(Call a) { return port.submitStudioListingApplication(a.c(), env(a.c(),a.d().ingress().context().actorId()), a.d()); }
    RagAuthEnvelope env(Command c,String actor) {
        long n=Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1,"studio",LISTING,AGENT,RagOperation.SUBMIT,c.requestId(),c.digest(),
                RagActorMode.USER,actor,n,n+10,null,null),agentSecret);
    }

    Call auth(String req,String work,String run,String actor,Map<String,Long> ids,List<String> rights,long version) {
        long n=Instant.now().getEpochSecond();
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(actor,3,1,false,rights,null,ids,AuthzContract.ALGORITHM,KEY_ID,null),
                authority.getPrivate());
        String policy="a".repeat(64);
        var ingress=issue(snapshot,rights,null,null,"entry",policy,nonce(),n);
        var c=new Command(req,work,run,listing,version,AuthzCanonicalHash.signedResponseHash(ingress));
        var binding=new ExecutionBinding(AGENT,actor,run,"private-session",List.of(OPERATION),ingress.context().requestHash(),c.digest(),
                policy,"bind",nonce(),n,n+29,AuthzContract.ALGORITHM);
        var bound=issue(snapshot,List.of(OPERATION),run,"private-session","bind",AuthzCanonicalHash.executionBindingRequestHash(ingress,binding),binding.nonce(),n);
        var grant=com.bkanent.common.listing.StudioListingApplication.issue(c,ingress,binding,bound,Instant.ofEpochSecond(n),
                n+28,KEY_ID,authority.getPrivate());
        return new Call(c,new Delegation(ingress,binding,bound,grant.issuerProof()));
    }
    AuthzResponse readAuth(String actor,List<String> permissions) {
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(actor,3,1,false,permissions,null,BROKER,AuthzContract.ALGORITHM,KEY_ID,null),authority.getPrivate());
        return issue(snapshot,permissions,null,null,"read","f".repeat(64),nonce(),Instant.now().getEpochSecond());
    }
    private AuthzResponse issue(AuthorizationSnapshot s,List<String> rights,String run,String session,String key,String hash,String nonce,long n) {
        var sh=AuthzCanonicalHash.snapshotHash(s);
        var c=AuthzSignature.sign(new AuthorizationContext(s.actorId(),3,1,sh,rights,AGENT,key,run,session,
                "a".repeat(64),hash,nonce,n,n+60,n+300,s.businessIdentities(),AuthzContract.ALGORITHM,KEY_ID,null),authority.getPrivate());
        var f=AuthzSignature.sign(new AuthzFreshness(s.actorId(),3,1,AuthorizationStatus.ACTIVE,sh,n,n+30,nonce,
                AuthzContract.ALGORITHM,KEY_ID,null),authority.getPrivate());
        return new AuthzResponse(s,c,f);
    }
    private static String nonce(){
        return Base64.getUrlEncoder().withoutPadding().encodeToString(UUID.randomUUID().toString().replace("-","").getBytes(StandardCharsets.US_ASCII));
    }
}
