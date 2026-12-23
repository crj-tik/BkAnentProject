package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

/** 边界回归只验证本地前案链证，不冒充四域正式生效测试。 */
class ListingHrSuccessorHandlerTest {
    private static String hash(char c){return Character.toString(c).repeat(64);}
    @Test void provenHeadAndPendingKeepOriginalUntilNewEffective() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:listing-hr-chain-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY)");
        jdbc.update("INSERT INTO listing_info VALUES(17)");
        String ddl=Files.readString(Path.of("../sql/migrations/20261223_listing_hr_successor_handler.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","")
                .replace(",\n KEY ix_listing_hr_successor_actor(next_actor,member_kind,stable_id)","");
        jdbc.execute(ddl);
        jdbc.execute("CREATE TABLE listing_hr_domain_effect(case_ref VARCHAR(36),version_no BIGINT,target_digest VARCHAR(64),domain_effect VARCHAR(64))");
        jdbc.execute("CREATE TABLE listing_hr_domain_effect_item(domain_effect VARCHAR(64),member_key VARCHAR(180))");
        jdbc.execute("CREATE TABLE listing_hr_domain_prepare(case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,domain_prepared CHAR(64) NOT NULL,PRIMARY KEY(case_ref,version_no),UNIQUE(domain_prepared))");
        jdbc.execute("CREATE TABLE listing_hr_domain_prepare_item(domain_prepared CHAR(64) NOT NULL,member_key VARCHAR(180) NOT NULL,PRIMARY KEY(domain_prepared,member_key),FOREIGN KEY(domain_prepared) REFERENCES listing_hr_domain_prepare(domain_prepared))");
        var gen=KeyPairGenerator.getInstance("Ed25519");var l=gen.generateKeyPair();var m=gen.generateKeyPair();
        var listing=new Pin("listing-test",l.getPublic());var marketing=new Pin("market-test",m.getPublic());var clock=Clock.systemUTC();var admitted=new AtomicBoolean(true);
        var authorityCalls=new java.util.concurrent.atomic.AtomicInteger();
        HrHandoffEffectiveVisibilityRpc remote=q->{
            q.verify(listing,clock.instant());
            authorityCalls.incrementAndGet();
            return admitted.get()?HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),marketing.id(),m.getPrivate()):null;
        };
        var helper=new ListingHrSuccessorHandler(jdbc,remote,listing.id(),marketing,l.getPrivate(),clock);
        var kind=ListingHrEffectMembership.Kind.REGISTERED_PROPERTY;
        var a=UUID.randomUUID();var b=UUID.randomUUID();var itemA=UUID.randomUUID();var itemB=UUID.randomUUID();
        var root=new ListingHrSuccessorHandler.Member(kind,"17",17,a,1,hash('a'),itemA,1,11,881,2,22,hash('b'),hash('c'),hash('d'));
        jdbc.update("INSERT INTO listing_hr_domain_effect VALUES(?,?,?,?)",a.toString(),1,root.target(),hash('e'));
        jdbc.update("INSERT INTO listing_hr_domain_effect_item VALUES(?,?)",hash('e'),root.receipt(root.effect()).row());
        var t=new Target(new HrHandoffCustomerOriginRpc.CaseSource(b,101,2,3,hash('f')),881,1,hash('1'));
        var chain=helper.chain(root,false);
        assertEquals(2,chain.head().current());
        var proof=helper.predecessor(t,chain);assertTrue(ListingHrEffectMembership.hash(proof));
        var reads=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        reads.setReadOnly(true);
        reads.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        int before=authorityCalls.get();
        reads.executeWithoutResult(ignored->ListingHrSuccessorHandler.withinSourceRead(jdbc,()->{
            assertEquals(proof,helper.predecessor(t,chain));assertEquals(proof,helper.predecessor(t,chain));return true;
        }));
        assertEquals(before+1,authorityCalls.get());
        admitted.set(false);assertThrows(AuthzException.class,()->reads.execute(ignored->
            ListingHrSuccessorHandler.withinSourceRead(jdbc,()->helper.predecessor(t,chain))));admitted.set(true);
        var writes=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        writes.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        var nested=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        nested.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        nested.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        int beforeWrites=authorityCalls.get();
        assertThrows(AuthzException.class,()->ListingHrSuccessorHandler.withinCaseApply(jdbc,t,()->helper.predecessor(t,chain)));
        writes.executeWithoutResult(tx->ListingHrSuccessorHandler.withinCaseApply(jdbc,t,()->{
            assertEquals(proof,helper.predecessor(t,chain));
            assertEquals(proof,helper.predecessor(t,chain));
            assertEquals(beforeWrites+1,authorityCalls.get());
            admitted.set(false);
            try {
                // 原连接挂起期间，即使同线程同前案也必须向中央再取证。
                assertThrows(AuthzException.class,()->nested.execute(in->helper.predecessor(t,chain)));
                jdbc.update("DELETE FROM listing_hr_domain_effect_item WHERE member_key=?",root.receipt(root.effect()).row());
                // 旧域短证尚在，本项物理成员缺失也必须拒绝。
                assertThrows(AuthzException.class,()->helper.predecessor(t,chain));
                tx.setRollbackOnly();
            } finally {admitted.set(true);}
            return true;
        }));
        assertEquals(beforeWrites+2,authorityCalls.get());
        writes.executeWithoutResult(tx->ListingHrSuccessorHandler.withinCaseApply(jdbc,t,()->{
            assertEquals(proof,helper.predecessor(t,chain));
            assertEquals(proof,helper.predecessor(t,chain));
            return true;
        }));
        assertEquals(beforeWrites+3,authorityCalls.get());
        admitted.set(false);
        assertThrows(AuthzException.class,()->writes.execute(tx->
            ListingHrSuccessorHandler.withinCaseApply(jdbc,t,()->helper.predecessor(t,chain))));
        admitted.set(true);
        assertEquals(beforeWrites+4,authorityCalls.get());
        jdbc.update("""
            INSERT INTO listing_hr_successor_handler(member_kind,stable_id,case_ref,version_no,target_digest,member_id,listing_id,
              original_actor,original_broker,original_store,previous_effect,previous_actor,previous_broker,next_actor,next_broker,source_digest,prepared_id)
              VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",kind.name(),"17",b.toString(),1,t.binding(),itemB.toString(),17,1,11,881,
                root.effect(),2,22,3,33,hash('2'),hash('3'));
        var pending=helper.chain(root,false);
        assertEquals(root,pending.head());assertEquals(3,pending.pending().member().current());
        assertEquals(proof,helper.predecessor(t,pending));
        assertThrows(AuthzException.class,()->helper.predecessor(new Target(new HrHandoffCustomerOriginRpc.CaseSource(
                UUID.randomUUID(),101,2,4,hash('f')),881,1,hash('1')),pending));
        jdbc.update("UPDATE listing_hr_successor_handler SET effect_id=? WHERE case_ref=?",hash('4'),b.toString());
        var active=helper.chain(root,false);assertEquals(3,active.head().current());assertEquals(root.original(),active.head().original());
        assertThrows(AuthzException.class,()->helper.requireComplete(active.head())); // 无本案域回执，不给 C。
    }
}
