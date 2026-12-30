package com.bkanent.listing.rpc;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioManagedListingRef.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.*;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.rag.ListingRagIdentity;
import com.bkanent.listing.service.*;
import com.bkanent.listing.service.impl.ListingManagementServiceImpl;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import java.security.*;
import java.time.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.bkanent.common.listing.StudioManagedListingRef.*;

class StudioManagedListingReadTest {
    final KeyPair authority;final byte[] key=new byte[48];
    final ListingDomainService rows=mock(ListingDomainService.class);
    final ListingRagProperties transport=new ListingRagProperties();
    final ListingAuthorizationProperties cfg=new ListingAuthorizationProperties();
    final StudioManagedListingRead source;
    StudioManagedListingReadTest() throws Exception {
        authority=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var peer=new ListingRagProperties.TrustedCaller();peer.setCallerService(CONSUMER);
        // 每次只在本测试进程生成服务间试验密钥，不写入配置或日志。
        var sessionKey=UUID.randomUUID().toString()+UUID.randomUUID();System.arraycopy(sessionKey.getBytes(StandardCharsets.US_ASCII),0,key,0,key.length);
        peer.setSecret(new String(key,StandardCharsets.US_ASCII)); transport.setTrustedCallers(Map.of("k",peer));cfg.setEnabled(true);
        cfg.setAuthorityPublicKeys(Map.of("auth",ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var identity=new ListingRagIdentity(transport,new StaticListableBeanFactory().getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class));
        var business=new ListingManagementServiceImpl(rows,null,null,null,null,identity,null,null,null,null,null,null,null,null);
        source=new StudioManagedListingRead(business,transport,cfg);
        var draft=new ListingEntity();draft.setId(130L);draft.setVersion(9L);draft.setOwnerUserId(7L);draft.setBrokerId(41L);draft.setTitle("珠江新城测试房源");draft.setStatus("PENDING_REVIEW");draft.setDeleted(0);
        when(rows.getById(130L)).thenReturn(draft);
    }
    AuthzResponse auth(String actor,String op){
        var time=Instant.now().getEpochSecond();var rights=List.of(op);String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]),hash="a".repeat(64);
        var ids=Map.of("BROKER",actor.equals("7")?41L:42L);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(actor,9,3,false,rights,null,ids,AuthzContract.ALGORITHM,"auth",null),authority.getPrivate());
        String sh=AuthzCanonicalHash.snapshotHash(snap);
        var ctx=AuthzSignature.sign(new AuthorizationContext(actor,9,0,sh,rights,CONSUMER,"req",null,null,hash,hash,nonce,time-1,time+120,time+180,ids,AuthzContract.ALGORITHM,"auth",null),authority.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(actor,9,0,AuthorizationStatus.ACTIVE,sh,time-1,time+29,nonce,AuthzContract.ALGORITHM,"auth",null),authority.getPrivate());
        return new AuthzResponse(snap,ctx,fresh);
    }
    Request req(AuthzResponse auth,Long v){return new Request("r-first",130L,v,AuthzCanonicalHash.signedResponseHash(auth));}
    RagAuthEnvelope env(Request req,AuthzResponse auth){
        long now=Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1,"k",PROVIDER,CONSUMER,RagOperation.READ,req.requestId(),req.digest(),
            RagActorMode.USER,auth.context().actorId(),now,now+15,null,null),key);
    }
    @Test void exactManagedDraftUsesExistingOwnershipAndNeverLoadsASearchProjection(){
        var auth=auth("7","listing.read");var q=req(auth,9L);var r=source.read(q,env(q,auth),auth);
        assertEquals(new Fact(130L,9L,"PENDING_REVIEW","珠江新城测试房源"),r.fact());
        RagRequestSigner.verify(r.proof(),responseDigest(q,r.fact()),CONSUMER,RagOperation.READ,q.requestId(),null,new RagSigningKey("k",PROVIDER,null,Set.of(RagOperation.READ),key),Instant.now());
        verify(rows).getById(130L);verifyNoMoreInteractions(rows);assertFalse(AuthzRequestScope.present());
    }
    @Test void missingDraftCannotBeReadByAnotherBrokerEvenWithGeneralAllScope(){
        for(var op:List.of("listing.read","listing.read.all")){
            var auth=auth("8",op);var q=req(auth,null);
            assertThrows(AuthzException.class,()->source.read(q,env(q,auth),auth));assertFalse(AuthzRequestScope.present());
        }
    }
    @Test void staleVersionIsNotSuccessAndOnlyCheckedAfterDomainPermission(){
        var auth=auth("7","listing.read");var q=req(auth,8L);
        assertEquals(RagErrorCode.SOURCE_VERSION_CONFLICT,assertThrows(RagException.class,()->source.read(q,env(q,auth),auth)).code());
    }
    @Test void noReadPermissionOrDifferentObjectIsRejectedBeforeDomainLookup(){
        var auth=auth("7","agent.chat.use");var q=req(auth,null);
        assertThrows(AuthzException.class,()->source.read(q,env(q,auth),auth));
        var other=new Request(q.requestId(),99L,null,q.authorizationHash());
        assertThrows(RagException.class,()->source.read(other,env(q,auth),auth));verifyNoInteractions(rows);
    }
}
