package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.listing.StudioTradeCurrentRef;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import static com.bkanent.common.listing.StudioTradeCurrentRef.*;
import static org.junit.jupiter.api.Assertions.*;

/** 真实原签约、独立专项审批、过户材料与原退回；只读 RPC 完全复用原 current。 */
public class StudioTradeCurrentReadTest {
    public static final String AUTH="studio-trade-test-authority",AGENT_KEY="studio-trade-agent";
    public static final String SECRET="synthetic-studio-trade-transport-0123456789";
    public KeyPair authority;public StudioTradeCurrentRehearsal real;
    public static final Map<String,Long> OWNER=Map.of("BROKER",41L,"COMPANY",101L);
    public static final Map<String,Long> COMPANY=Map.of("COMPANY",101L);
    @BeforeEach public void setup()throws Exception{
        authority=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory",".")).toAbsolutePath();
        if(!java.nio.file.Files.isDirectory(root.resolve("sql/migrations")))root=Path.of("..").toAbsolutePath();
        real=StudioTradeCurrentRehearsal.open(root,AUTH,authority.getPublic(),AGENT_KEY,SECRET);
    }
    @AfterEach public void close(){if(real!=null)real.close();}
    public AuthzResponse authorization(String actor,List<String> ops,Map<String,Long> identities){
        long now=Instant.now().getEpochSecond();String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(actor,1,1,false,ops,null,identities,AuthzContract.ALGORITHM,AUTH,null),authority.getPrivate());
        String ph=AuthzCanonicalHash.snapshotHash(snapshot),hash="a".repeat(64);
        var c=AuthzSignature.sign(new AuthorizationContext(actor,1,1,ph,ops,AGENT,UUID.randomUUID().toString(),null,null,hash,hash,nonce,
            now,now+60,now+300,identities,AuthzContract.ALGORITHM,AUTH,null),authority.getPrivate());
        var f=AuthzSignature.sign(new AuthzFreshness(actor,1,1,AuthorizationStatus.ACTIVE,ph,now,now+30,nonce,AuthzContract.ALGORITHM,AUTH,null),authority.getPrivate());
        return new AuthzResponse(snapshot,c,f);
    }
    public Fact read(Ref ref,long version,String actor,List<String> ops,Map<String,Long> identities){
        var auth=authorization(actor,ops,identities);var req=new Request(UUID.randomUUID().toString(),ref,version,AuthzCanonicalHash.signedResponseHash(auth));
        long now=Instant.now().getEpochSecond();byte[] key=SECRET.getBytes(StandardCharsets.UTF_8);
        var p=RagRequestSigner.sign(new RagAuthEnvelope(1,AGENT_KEY,LISTING,AGENT,RagOperation.READ,req.requestId(),req.digest(),RagActorMode.USER,actor,
            now,now+20,null,null),key);
        var reply=real.rpc().readStudioTradeCurrent(req,p,auth);
        RagRequestSigner.verify(reply.proof(),responseDigest(req,reply.fact()),AGENT,RagOperation.READ,req.requestId(),null,
            new RagSigningKey(AGENT_KEY,LISTING,null,Set.of(RagOperation.READ),key),Instant.now());
        assertEquals(actor,reply.proof().actorId());assertEquals(ref,reply.fact().ref());assertEquals(version,reply.fact().sourceVersion());
        return reply.fact();
    }
    Ref signing(){return new Ref(SIGNING,real.listingId(),real.signingId(),null);}
    Ref transfer(String id){return new Ref(TRANSFER,real.listingId(),real.signingId(),id);}
    @Test void signingOwnerAndExactSpecialistReadCurrentAndVersionWithoutPrivateProjection()throws Exception{
        Ref ref=signing();long v=real.registrationRevision();var before=real.witness();
        Fact owner=read(ref,v,"123",List.of(SIGNING_OWN),OWNER),reviewer=read(ref,v,"775",List.of(SIGNING_REVIEW),COMPANY);
        assertEquals(real.originalSigning().path("status").asText(),owner.status());assertEquals("PENDING_REVIEW",owner.status());
        assertEquals(owner,reviewer);assertEquals(before,real.witness());
        assertThrows(AuthzException.class,()->read(ref,v,"124",List.of(SIGNING_OWN),OWNER));
        assertThrows(AuthzException.class,()->read(ref,v,"123",List.of(SIGNING_OWN),Map.of("BROKER",42L,"COMPANY",101L)));
        assertThrows(AuthzException.class,()->read(ref,v,"775",List.of(SIGNING_REVIEW),Map.of("COMPANY",102L)));
        assertThrows(AuthzException.class,()->read(ref,v,"123",List.of("listing.read"),OWNER));
        assertThrows(AuthzException.class,()->read(new Ref(SIGNING,12,real.signingId(),null),v,"123",List.of(SIGNING_OWN),OWNER));
        assertEquals(RagErrorCode.SOURCE_VERSION_CONFLICT,assertThrows(RagException.class,()->read(ref,v+1,"123",List.of(SIGNING_OWN),OWNER)).code());
        String encoded=com.alibaba.fastjson2.JSON.toJSONString(owner);
        assertFalse(encoded.contains("price"));assertFalse(encoded.contains("evidence"));assertFalse(encoded.contains("reason"));assertFalse(encoded.contains("holdId"));
        assertEquals(before,real.witness());
        real.approve();assertEquals(RagErrorCode.SOURCE_VERSION_CONFLICT,assertThrows(RagException.class,()->read(ref,v,"123",List.of(SIGNING_OWN),OWNER)).code());
        assertEquals("APPROVED",read(ref,real.registrationRevision(),"123",List.of(SIGNING_OWN),OWNER).status());
    }
    @Test void noneRequiresActualApprovedCurrentAndMaterialReadRequiresExactSubmission()throws Exception{
        var none=transfer(NO_SUBMISSION);
        // 尚未获得原批准，不可把 current 不可核实推断为未提交。
        assertThrows(AuthzException.class,()->read(none,0,"123",List.of(TRANSFER_OWN),OWNER));
        real.approve();var before=real.witness();
        Fact absent=read(none,0,"123",List.of(TRANSFER_OWN),OWNER);assertEquals("NOT_SUBMITTED",absent.status());
        assertEquals(real.originalTransfer().path("status").asText(),absent.status());assertEquals(0,absent.sourceVersion());
        assertThrows(AuthzException.class,()->read(none,0,"774",List.of(TRANSFER_REVIEW),COMPANY));
        assertEquals("NOT_SUBMITTED",read(none,0,"774",List.of(TRANSFER_REVIEW, "listing.transfer.terminate"),COMPANY).status());
        assertThrows(AuthzException.class,()->read(none,0,"124",List.of(TRANSFER_OWN),OWNER));assertEquals(before,real.witness());
        real.submitMaterial();var submitted=transfer(real.submissionId());before=real.witness();
        Fact owner=read(submitted,1,"123",List.of(TRANSFER_OWN),OWNER),reviewer=read(submitted,1,"774",List.of(TRANSFER_REVIEW),COMPANY);
        assertEquals("SUBMITTED",owner.status());assertEquals(owner.status(),reviewer.status());
        assertEquals(OriginalView.TRANSFER_OWN_CURRENT,owner.originalView());assertEquals(OriginalView.TRANSFER_REVIEW_CURRENT,reviewer.originalView());
        assertEquals(RagErrorCode.SOURCE_VERSION_CONFLICT,assertThrows(RagException.class,()->read(transfer(UUID.randomUUID().toString()),1,"123",List.of(TRANSFER_OWN),OWNER)).code());
        assertEquals(RagErrorCode.SOURCE_VERSION_CONFLICT,assertThrows(RagException.class,()->read(none,0,"123",List.of(TRANSFER_OWN),OWNER)).code());
        assertThrows(AuthzException.class,()->read(submitted,1,"774",List.of(TRANSFER_REVIEW),Map.of("COMPANY",102L)));
        assertThrows(AuthzException.class,()->read(submitted,1,"123",List.of(TRANSFER_REVIEW),COMPANY));
        assertThrows(AuthzException.class,()->read(submitted,1,"123",List.of("listing.read"),OWNER));
        String encoded=com.alibaba.fastjson2.JSON.toJSONString(owner);
        for(String hidden:List.of("SYNTHETIC_PRIVATE_TRANSFER_TEXT","attachments","reason","contentDigest","approvalId","holdId","reportedTransferredAt"))assertFalse(encoded.contains(hidden));
        assertEquals(before,real.witness());
        real.returnMaterial();
        Fact returned=read(submitted,1,"123",List.of(TRANSFER_OWN),OWNER);
        assertEquals("RETURNED",returned.status());assertNotEquals(owner.digest(),returned.digest());assertEquals("RETURNED",real.originalTransfer().path("status").asText());
    }
    @Test void terminatedCurrentDoesNotFallBackToHistoryOrPretendNone()throws Exception{
        real.approve();assertEquals("NOT_SUBMITTED",read(transfer(NO_SUBMISSION),0,"123",List.of(TRANSFER_OWN),OWNER).status());
        real.terminate();var before=real.witness();assertEquals(1L,before.get("termination").longValue());
        assertThrows(AuthzException.class,()->read(transfer(NO_SUBMISSION),0,"123",List.of(TRANSFER_OWN),OWNER));
        assertThrows(AuthzException.class,()->read(transfer(NO_SUBMISSION),0,"774",List.of(TRANSFER_REVIEW),COMPANY));
        assertEquals(before,real.witness());
    }
}
