package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.nio.file.*;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

public final class ListingHrInventoryFixture {
    @FunctionalInterface public interface SignedReturn { MockHttpServletRequestBuilder get() throws Exception; }
    @FunctionalInterface public interface SignedGet {MockHttpServletRequestBuilder at(long a,long b,long s,List<String> o,String p);}
    public static void assertRealPendingFollowUp(JdbcTemplate jdbc,ListingSigningCurrentVersionService http,MockMvc mvc,String id,SignedGet get,
            SignedReturn ordinaryIndependentReturn) throws Exception {
        for(String sql:List.of("../sql/migrations/20261215_listing_registration_store_origin.sql","../scripts/verification/fixtures/listing-hr-pending-signing.sql",
                "../scripts/verification/fixtures/listing-hr-effect-membership.sql")){
            var ddl=Files.readString(Path.of(sql)).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin","")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","");
            for(String stmt:ddl.split(";\\s*\\n"))if(!stmt.isBlank())jdbc.execute(stmt);
        }
        var now=Clock.systemUTC();
        jdbc.update("INSERT INTO listing_registration_store_origin VALUES(11,0,101,123,41,882,1882,'hr-pending-source',?,?,?,?)",
                new byte[32],"8".repeat(64),"9".repeat(64),now.instant().getEpochSecond());
        var g=KeyPairGenerator.getInstance("Ed25519");var m=g.generateKeyPair();var l=g.generateKeyPair();var a=g.generateKeyPair();
        var market=new Pin("market-listing-hr",m.getPublic());var listing=new Pin("listing-hr",l.getPublic());
        var visible=new AtomicBoolean();var receipt=new AtomicReference<String>();
        HrHandoffEffectiveVisibilityRpc visibility=q->{q.verify(listing,now.instant());
            if(!visible.get()||!Objects.equals(q.receipt(),receipt.get()))throw ListingHrEffectMembership.conflict();
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,now.instant(),market.id(),m.getPrivate());};
        var signing=new ListingHrPendingSigning(jdbc,visibility,market,listing.id(),l.getPrivate(),now);
        var app=new ListingHrAppointmentResponsibility(jdbc,market,new Pin("auth-hr",a.getPublic()),101,listing.id(),l.getPrivate(),visibility,now);
        var ret=new ListingHrReturnedTransfer(jdbc,visibility,market,listing.id(),l.getPrivate(),now);
        var census=new ListingHrFamilyInventory(jdbc,101,signing,app,ret);
        var s=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),101,123,124,"a".repeat(64));
        var t=new Target(s,882,1,"7".repeat(64));var sign=UUID.fromString(id);
        var rights=List.of(ListingSigningRegistrationService.WRITE);var url="/listings/11/signing/registrations/"+id;
        var source=signing.origin(t,11,sign);assertNotNull(source);
        assertNull(signing.origin(new Target(s,881,1,t.manifestDigest()),11,sign));
        var families=census.inspect(t);assertEquals(6,families.size());assertTrue(families.stream().allMatch(ListingHrFamilyInventory.FamilyView::coverageUnknown));
        var pending=families.stream().filter(x->x.family()==Family.LISTING_PENDING_SIGNING).findFirst().orElseThrow();
        assertEquals(1,pending.observed());assertEquals(0,pending.unresolved());assertEquals(List.of(source.version()),pending.exact().stream().map(Item::versionDigest).toList());
        assertTrue(census.inspect(new Target(s,881,1,t.manifestDigest())).stream().filter(x->x.family()==Family.LISTING_PENDING_SIGNING)
                .anyMatch(x->x.observed()==1&&x.unresolved()==1&&x.exact().isEmpty()));
        mvc.perform(get.at(124,42,882,rights,url)).andExpect(status().isForbidden());
        http.bindHrPendingSigning(signing);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        tx.executeWithoutResult(st->{jdbc.update("UPDATE listing_signing_registration SET declared_evidence='wrong physical version' WHERE signing_id=?",id);
            assertNull(signing.origin(t,11,sign));st.setRollbackOnly();});
        var prep=tx.execute(st->{
            var individual=signing.persistVerified(t,source,42,null,false);
            var member=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.PENDING_SIGNING,11,sign,individual);
            var local=new ListingHrEffectMembership(jdbc);
            String aggregate=local.recordPrepared(t,"d".repeat(64),"e".repeat(64),List.of(member));
            assertEquals(aggregate,local.requirePrepared(s.caseRef(),t.version(),t.binding(),member));
            assertEquals(aggregate,local.recordPrepared(t,"d".repeat(64),"e".repeat(64),List.of(member)));
            assertNotEquals(aggregate,individual);
            assertThrows(AuthzException.class,()->local.recordPrepared(t,"a".repeat(64),"e".repeat(64),List.of(member)));
            return individual;
        });
        mvc.perform(ordinaryIndependentReturn.get()).andExpect(status().isConflict());
        assertEquals("PENDING_REVIEW",jdbc.queryForObject("SELECT status FROM listing_signing_registration WHERE signing_id=?",String.class,id));
        mvc.perform(get.at(124,42,882,rights,url)).andExpect(status().isForbidden());
        mvc.perform(get.at(123,41,882,rights,url)).andExpect(status().isOk());
        assertThrows(AuthzException.class,()->tx.execute(st->signing.persistVerified(t,source,42,"c".repeat(64),true)));
        tx.executeWithoutResult(st->{
            var effect=signing.persistVerified(t,source,42,prep,true);
            var member=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.PENDING_SIGNING,11,sign,effect);
            receipt.set(new ListingHrEffectMembership(jdbc).record(t,"d".repeat(64),List.of(member)));
            assertNotEquals(effect,receipt.get());
            assertThrows(AuthzException.class,()->new ListingHrEffectMembership(jdbc).require(s.caseRef(),t.version(),t.binding(),
                    new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.PENDING_SIGNING,12,sign,effect)));
        });
        mvc.perform(get.at(124,42,882,rights,url)).andExpect(status().isConflict());
        mvc.perform(ordinaryIndependentReturn.get()).andExpect(status().isConflict());
        visible.set(true);
        mvc.perform(get.at(124,42,881,rights,url)).andExpect(status().isForbidden());
        mvc.perform(get.at(125,43,882,rights,url)).andExpect(status().isForbidden());
        mvc.perform(get.at(123,41,882,rights,url)).andExpect(status().isForbidden());
        mvc.perform(get.at(124,42,882,List.of("listing.read"),url)).andExpect(status().isForbidden());
        mvc.perform(get.at(124,42,882,rights,url)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.data.canReturn").value(false)).andExpect(jsonPath("$.data.originalHoldId").doesNotExist())
                .andExpect(jsonPath("$.data.declaredPriceYuan").doesNotExist()).andExpect(jsonPath("$.data.evidenceNote").doesNotExist());
        assertEquals(123L,jdbc.queryForObject("SELECT actor_user_id FROM listing_signing_registration WHERE signing_id=?",Long.class,id));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_primary_hold WHERE signing_id=?",Integer.class,id));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_approval",Integer.class));
        mvc.perform(ordinaryIndependentReturn.get()).andExpect(status().isOk());
        mvc.perform(ordinaryIndependentReturn.get()).andExpect(status().isOk()); // 原签名动作只落一份真实回执。
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_revision WHERE signing_id=? AND action='RETURN'",Integer.class,id));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_primary_hold WHERE signing_id=?",Integer.class,id));
        System.out.println("HR_LISTING_REAL_HTTP_SINGLE_PENDING_REDACTED_DOMAIN_RECEIPT_FAMILY_UNKNOWN_OK");
        System.out.println("HR_LISTING_REAL_RETURN_RESPECTS_PREPARED_AGGREGATE_AND_GLOBAL_VISIBILITY_ORIGINAL_HOLD_OK");
    }
}
