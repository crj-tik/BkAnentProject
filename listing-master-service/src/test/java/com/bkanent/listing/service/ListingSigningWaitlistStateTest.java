package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HrHandoffCompletionEvidence;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Pin;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.authz.HrHandoffEffectiveVisibilityRpc;
import java.security.KeyPairGenerator;
import com.bkanent.common.authz.SigningWaitlistQualification.Outcome;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 部署脚本同表的 SQL 级回归；不把代理资格或直接夹具写入当实际 API 验收。 */
class ListingSigningWaitlistStateTest {
    @Test void missingEvidenceNeverSkipsAndExactExpiryGivesNextFull72Hours() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:waitlist-state-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);var manager=new DataSourceTransactionManager(ds);
        jdbc.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY,version BIGINT,owner_customer_id BIGINT,owner_user_id BIGINT,broker_id BIGINT,status VARCHAR(18),deleted INT)");
        jdbc.execute("CREATE TABLE listing_signing_registration(signing_id CHAR(36) PRIMARY KEY)");
        jdbc.execute("CREATE TABLE listing_signing_primary_hold(listing_id BIGINT PRIMARY KEY,hold_id CHAR(36),signing_id CHAR(36) NOT NULL)");
        jdbc.execute("CREATE TABLE listing_application(listing_id BIGINT,application_id CHAR(36),owner_customer_id BIGINT)");
        jdbc.execute("CREATE TABLE listing_status_record(id BIGINT,listing_id BIGINT,action VARCHAR(32),to_status VARCHAR(32))");
        jdbc.execute("CREATE TABLE listing_application_review(review_id CHAR(36),listing_id BIGINT,application_id CHAR(36),status_record_id BIGINT,decision VARCHAR(18),listing_status VARCHAR(18),application_status VARCHAR(18),index_event_id VARCHAR(48),resulting_version BIGINT)");
        String ddl=Files.readString(Path.of("../sql/migrations/20261223_listing_signing_waitlist.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","").replace(" STORED","");
        for(String s:ddl.split(";(?=\\n|$)"))if(!s.isBlank())jdbc.execute(s);
        var sale=UUID.randomUUID();var first=UUID.randomUUID();var second=UUID.randomUUID();var third=UUID.randomUUID();
        jdbc.update("INSERT INTO listing_info VALUES(4,9,77,103,203,'ON_SALE',0)");
        jdbc.update("INSERT INTO listing_application VALUES(4,?,77)",sale.toString());
        jdbc.update("INSERT INTO listing_status_record VALUES(99,4,'LISTING_APPROVED','ON_SALE')");
        jdbc.update("INSERT INTO listing_application_review VALUES(?,4,?,99,'APPROVE','ON_SALE','APPROVED','index',9)",sale.toString(),sale.toString());
        var now=new AtomicLong(2_000_000_000_000L);Clock testClock=new Clock(){
            @Override public ZoneId getZone(){return ZoneOffset.UTC;}
            @Override public Clock withZone(ZoneId zone){return this;}
            @Override public Instant instant(){return Instant.ofEpochMilli(now.get());}
        };
        jdbc.update("INSERT INTO listing_signing_waitlist_cycle(listing_id,sale_review_id,opened_ms) VALUES(4,?,?)",sale.toString(),now.get());
        seed(jdbc,sale,first,1,9,now.get());seed(jdbc,sale,second,2,10,now.get());seed(jdbc,sale,third,3,11,now.get());
        var choice=new AtomicReference<>(Outcome.UNKNOWN);
        var elig=mock(ListingSigningWaitlistQualificationClient.class);
        when(elig.verdict(any())).thenAnswer(inv->{
            com.bkanent.common.authz.SigningWaitlistQualification.Target request=inv.getArgument(0);
            return request.order().equals(first)?choice.get():Outcome.ELIGIBLE;
        });
        var provider=new StaticListableBeanFactory();
        var service=new ListingSigningWaitlist(jdbc,manager,elig,provider.getBeanProvider(ListingHrWaitlistResponsibility.class),
                provider.getBeanProvider(ListingHrScopeAdmission.class),testClock);
        var write=new TransactionTemplate(manager);var release=UUID.randomUUID();
        assertThrows(AuthzException.class,()->write.executeWithoutResult(st->service.afterOriginalReleased(4,release)));
        assertEquals("WAITING",state(jdbc,first));assertEquals("WAITING",state(jdbc,second));
        choice.set(Outcome.INELIGIBLE);
        write.executeWithoutResult(st->service.afterOriginalReleased(4,release));
        assertEquals("INELIGIBLE",state(jdbc,first));assertEquals("RESERVED",state(jdbc,second));
        assertEquals("WAITING",state(jdbc,third));
        assertEquals(release.toString(),jdbc.queryForObject("SELECT promotion_trigger_id FROM listing_signing_waitlist_entry WHERE waitlist_id=?",
                String.class,second.toString()));
        long expiry=jdbc.queryForObject("SELECT expires_ms FROM listing_signing_waitlist_entry WHERE waitlist_id=?",Long.class,second.toString());
        assertEquals(now.get()+259_200_000L,expiry);
        now.set(expiry-1);service.expireDue();assertEquals("RESERVED",state(jdbc,second));
        now.set(expiry);service.expireDue();assertEquals("EXPIRED",state(jdbc,second));assertEquals("RESERVED",state(jdbc,third));
        assertEquals(expiry+259_200_000L,jdbc.queryForObject("SELECT expires_ms FROM listing_signing_waitlist_entry WHERE waitlist_id=?",
                Long.class,third.toString()));
        service.expireDue();assertEquals("RESERVED",state(jdbc,third));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_registration",Integer.class));
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_waitlist_notice",Integer.class));
    }
    @Test void signedSourceSketchReadsSamePreparedOriginalOnlyWithoutSwitchingHolder() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:waitlist-prepared-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE listing_signing_registration(signing_id CHAR(36) PRIMARY KEY)");
        String ddl=Files.readString(Path.of("../sql/migrations/20261223_listing_signing_waitlist.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","").replace(" STORED","");
        for(String s:ddl.split(";(?=\\n|$)"))if(!s.isBlank())jdbc.execute(s);
        jdbc.execute("CREATE TABLE listing_hr_domain_prepare (domain_prepared CHAR(64) PRIMARY KEY,case_ref CHAR(36),version_no BIGINT,target_digest CHAR(64))");
        jdbc.execute("CREATE TABLE listing_hr_domain_prepare_item (domain_prepared CHAR(64),member_key VARCHAR(180))");
        jdbc.execute("CREATE TABLE listing_hr_vacant_receipt (case_ref CHAR(36),version_no BIGINT,binding_digest CHAR(64),recipient_broker BIGINT,prepare_digest CHAR(64),effect_digest CHAR(64))");
        UUID cycle=UUID.randomUUID(), order=UUID.randomUUID(), ref=UUID.randomUUID();
        jdbc.update("INSERT INTO listing_info VALUES(4)");
        jdbc.update("INSERT INTO listing_signing_waitlist_cycle(listing_id,sale_review_id,opened_ms) VALUES(4,?,1)",cycle.toString());
        seed(jdbc,cycle,order,1,9,1);
        var market=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var listing=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var visibility=mock(HrHandoffEffectiveVisibilityRpc.class);
        var local=new ListingHrWaitlistResponsibility(jdbc,visibility,new Pin("marketing",market.getPublic()),
                new Pin("listing",listing.getPublic()),listing.getPrivate(),Clock.systemUTC());
        var caseSource=new CaseSource(ref,50,103,105,"a".repeat(64));
        var actual=new Target(caseSource,881,3,"b".repeat(64));
        String sketchDigest=HrHandoffCompletionEvidence.digest("listing-native-vacant-source-only");
        var sketch=new Target(caseSource,881,1,sketchDigest);
        var first=local.bounded(actual,false).get(0);
        String source=first.item().versionDigest();
        String prepared=ListingSigningWaitlist.stamp("候补交接准备",actual.binding(),source,first.predecessor(),205L);
        String aggregate="c".repeat(64);
        jdbc.update("""
                INSERT INTO listing_hr_waitlist_handler(waitlist_id,listing_id,case_ref,version_no,target_digest,previous_actor,
                    previous_broker,next_actor,next_broker,original_store,predecessor,source_digest,prepared_id)
                VALUES(?,4,?,3,?,103,203,105,205,881,?,?,?)
                """,order.toString(),ref.toString(),actual.binding(),first.predecessor(),source,prepared);
        var receipt=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.SIGNING_WAITLIST,4,order,prepared);
        jdbc.update("INSERT INTO listing_hr_domain_prepare VALUES(?,?,3,?)",aggregate,ref.toString(),actual.binding());
        jdbc.update("INSERT INTO listing_hr_vacant_receipt VALUES(?,3,?,205,?,NULL)",ref.toString(),actual.binding(),aggregate);
        assertThrows(AuthzException.class,()->local.bounded(sketch,true)); // 缺精确成员，不得签源。
        jdbc.update("INSERT INTO listing_hr_domain_prepare_item VALUES(?,?)",aggregate,receipt.row());
        assertEquals(first,local.bounded(sketch,true).get(0));
        assertEquals(first,local.bounded(actual,false).get(0));
        assertEquals(103L,local.holder(first.row(),false).actor());
        assertThrows(AuthzException.class,()->local.bounded(sketch,false));
        assertThrows(AuthzException.class,()->local.bounded(new Target(caseSource,881,2,sketchDigest),true));
        assertThrows(AuthzException.class,()->local.bounded(new Target(caseSource,881,2,actual.manifestDigest()),false));
        var different=new CaseSource(UUID.randomUUID(),50,103,105,caseSource.registeredDigest());
        assertThrows(AuthzException.class,()->local.bounded(new Target(different,881,1,sketchDigest),true));
        var changed=new CaseSource(ref,50,103,105,"d".repeat(64));
        assertThrows(AuthzException.class,()->local.bounded(new Target(changed,881,1,sketchDigest),true));
        jdbc.update("UPDATE listing_signing_waitlist_entry SET version_no=2 WHERE waitlist_id=?",order.toString());
        assertThrows(AuthzException.class,()->local.bounded(sketch,true));
        verifyNoInteractions(visibility); // 准备只核本域真实原件，不能冒认为已生效。
    }
    private static void seed(JdbcTemplate jdbc,UUID sale,UUID id,int seq,long buyer,long when){
        jdbc.update("""
            INSERT INTO listing_signing_waitlist_entry(waitlist_id,listing_id,sale_review_id,queue_sequence,company_id,original_store,
             listing_version,buyer_profile,seller_profile,buyer_attestation,buyer_identity_version,seller_attestation,seller_identity_version,
             original_actor,original_broker,seller_actor,seller_broker,intake_origin,intake_mode,intake_digest,enqueued_ms,stage,version_no)
             VALUES (?,4,?,?,50,881,9,?,77,?,1,?,1,103,203,103,203,?,'SINGLE',?,?,'WAITING',1)
            """,id.toString(),sale.toString(),seq,buyer,UUID.randomUUID().toString(),UUID.randomUUID().toString(),UUID.randomUUID().toString(),"a".repeat(64),when);
    }
    private static String state(JdbcTemplate jdbc,UUID key){
        return jdbc.queryForObject("SELECT stage FROM listing_signing_waitlist_entry WHERE waitlist_id=?",String.class,key.toString());
    }
}
