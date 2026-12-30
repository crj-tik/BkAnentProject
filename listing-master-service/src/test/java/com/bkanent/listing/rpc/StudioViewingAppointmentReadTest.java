package com.bkanent.listing.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.*;
import com.bkanent.listing.service.ListingAppointmentLifecycleService;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import static com.bkanent.common.viewing.StudioViewingAppointment.*;
import static org.junit.jupiter.api.Assertions.*;

class StudioViewingAppointmentReadTest {
    private JdbcTemplate jdbc;private KeyPair authority;private byte[] key;
    private ListingAppointmentLifecycleService actual;private StudioViewingAppointmentRead source;
    private final Ref ref=new Ref(Source.FORMAL,11,UUID.randomUUID().toString());
    private final Ref other=new Ref(Source.FORMAL,11,UUID.randomUUID().toString());
    private final String cancelKey="v3-viewing-"+"6".repeat(64);
    @BeforeEach void init()throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:viewing-confirm-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        jdbc=new JdbcTemplate(ds);jdbc.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,version BIGINT,deleted INT)");
        jdbc.execute("INSERT INTO listing_info VALUES(11,123,41,9,0)");
        for(var file:List.of("20261209_listing_viewing_appointment.sql","20261209_listing_appointment_cancellation.sql")){
            String ddl=Files.readString(Path.of("../sql/migrations/"+file)).replaceAll("(?m)^--[^\\r\\n]*","").replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replaceAll("(?m)^\\s*UNIQUE KEY \\w+","    UNIQUE");
            for(var sql:ddl.split(";"))if(!sql.isBlank())jdbc.execute(sql);
        }
        jdbc.execute("CREATE TABLE listing_signing_appointment_cancellation(source_type VARCHAR(16),appointment_id VARCHAR(36),listing_id BIGINT,appointment_actor_user_id BIGINT,broker_id BIGINT,cancelled_ms BIGINT)");
        long now=Instant.now().toEpochMilli();int i=0;
        for(var r:List.of(ref,other))jdbc.update("INSERT INTO listing_viewing_appointment VALUES(?,?,?,?,?,?,?,?,?,?,?,'SCHEDULED')",
            r.appointmentId(),11L,5L,18L,19L,123L,41L,"seed"+i++,new byte[32],now+900000,now-1000);
        authority=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        key=(UUID.randomUUID().toString()+UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        var trusted=new ListingRagProperties.TrustedCaller();trusted.setCallerService(AGENT);trusted.setSecret(new String(key,StandardCharsets.UTF_8));
        var transport=new ListingRagProperties();transport.setTrustedCallers(Map.of("fixture",trusted));
        var p=new ListingAuthorizationProperties();p.setEnabled(true);p.setAuthorityPublicKeys(Map.of("authority",ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        actual=new ListingAppointmentLifecycleService(jdbc,new DataSourceTransactionManager(ds));source=new StudioViewingAppointmentRead(actual,transport,p);
    }
    private AuthzResponse auth(String user,List<String> permissions){
        long now=Instant.now().getEpochSecond();var ids=Map.of("BROKER",user.equals("123")?41L:42L,"COMPANY",100L,"ORG_STORE",900L,"STORE",1900L);
        var s=AuthzSignature.sign(new AuthorizationSnapshot(user,1,1,false,permissions,null,ids,AuthzContract.ALGORITHM,"authority",null),authority.getPrivate());
        String h=AuthzCanonicalHash.snapshotHash(s),nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var c=AuthzSignature.sign(new AuthorizationContext(user,1,1,h,permissions,AGENT,"request",null,null,"a".repeat(64),"b".repeat(64),nonce,now,now+55,now+55,ids,AuthzContract.ALGORITHM,"authority",null),authority.getPrivate());
        var f=AuthzSignature.sign(new AuthzFreshness(user,1,1,AuthorizationStatus.ACTIVE,h,now,now+30,nonce,AuthzContract.ALGORITHM,"authority",null),authority.getPrivate());return new AuthzResponse(s,c,f);
    }
    private Request req(AuthzResponse a,Ref target,Long version,String cancellation){
        return new Request(UUID.randomUUID().toString(),target,version,cancellation,AuthzCanonicalHash.signedResponseHash(a));
    }
    private RagAuthEnvelope proof(AuthzResponse a,Request r){
        long now=Instant.now().getEpochSecond();return RagRequestSigner.sign(new RagAuthEnvelope(1,"fixture",LISTING,AGENT,RagOperation.READ,r.requestId(),r.digest(),
            RagActorMode.USER,a.context().actorId(),now,now+18,null,null),key);
    }
    private Fact read(AuthzResponse a,Ref target,Long version,String cancellation){
        var r=req(a,target,version,cancellation);var result=source.read(r,proof(a,r),a);
        RagRequestSigner.verify(result.proof(),responseDigest(r,result.fact()),AGENT,RagOperation.READ,r.requestId(),null,
                new RagSigningKey("fixture",LISTING,null,Set.of(RagOperation.READ),key),Instant.now());return result.fact();
    }
    @Test void originalBookingVersionAndExactOwnCancellationAreNotCurrentListingVersionOrOtherKey(){
        var a=auth("123",List.of(READ,CANCEL,"listing.read"));var f=read(a,ref,null,cancelKey);
        assertEquals(5L,f.bookedListingVersion());assertEquals("SCHEDULED",f.status());assertNull(f.cancellationId());
        assertThrows(RagException.class,()->read(a,ref,9L,cancelKey));
        final ListingAppointmentLifecycleService.Cancellation receipt;
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(a,AGENT,Map.of("authority",authority.getPublic()),Instant.now())){
            receipt=actual.cancel(ListingAppointmentLifecycleService.Source.FORMAL,11,UUID.fromString(ref.appointmentId()),new ListingAppointmentLifecycleService.CancelInput(cancelKey,"本人确认取消"));
        }
        assertEquals(receipt.cancellationId(),read(a,ref,5L,cancelKey).cancellationId());
        assertNull(read(a,ref,5L,"v3-viewing-"+"7".repeat(64)).cancellationId());
        assertThrows(AuthzException.class,()->read(a,other,5L,cancelKey));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_viewing_appointment_cancellation",Integer.class));
        assertFalse(AuthzRequestScope.present());
    }
    @Test void automaticSigningCancellationIsNotManualWorkReceipt(){
        var a=auth("123",List.of(READ,"listing.read"));long at=Instant.now().toEpochMilli();
        jdbc.update("UPDATE listing_viewing_appointment SET status='CANCELLED' WHERE appointment_id=?",ref.appointmentId());
        jdbc.update("INSERT INTO listing_signing_appointment_cancellation VALUES('FORMAL',?,11,123,41,?)",ref.appointmentId(),at);
        var f=read(a,ref,5L,cancelKey);
        assertEquals("CANCELLED",f.status());assertEquals(at,f.cancelledAtMs());assertNull(f.cancellationId());
    }
    @Test void currentRoleBrokerAndTypedCallerProofRequiredEvenWithWideListingRead(){
        var wide=auth("124",List.of(READ,"listing.read.all"));
        assertThrows(AuthzException.class,()->read(wide,ref,5L,null));
        var denied=auth("123",List.of("listing.read",CANCEL));
        assertThrows(AuthzException.class,()->read(denied,ref,5L,null));
        var a=auth("123",List.of(READ,"listing.read"));var q=req(a,ref,5L,null);
        var changed=new Request(q.requestId(),other,5L,null,q.authHash());
        assertThrows(RagException.class,()->source.read(changed,proof(a,q),a));
        assertNull(read(a,ref,5L,cancelKey).cancellationId());
        assertFalse(AuthzRequestScope.present());
    }
}
