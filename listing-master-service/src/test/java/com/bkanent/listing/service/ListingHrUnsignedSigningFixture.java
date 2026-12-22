package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

public final class ListingHrUnsignedSigningFixture {
    public static AtomicBoolean attach(JdbcTemplate jdbc,ListingSigningRegistrationService r,ListingSigningCurrentVersionService v,
            ListingTransferEvidenceService trans,ListingTransferReviewQueueService queue,ListingOwnSigningHistoryService history,UUID draft)throws Exception{
        var gen=KeyPairGenerator.getInstance("Ed25519");var m=gen.generateKeyPair();var l=gen.generateKeyPair();
        var clock=Clock.systemUTC();var market=new Pin("market-fixture",m.getPublic());var listing=new Pin("listing-fixture",l.getPublic());
        var effective=new AtomicBoolean();var digest=new AtomicReference<String>();
        HrHandoffEffectiveVisibilityRpc visibility=q->{
            q.verify(listing,clock.instant());
            if(!effective.get()||!Objects.equals(digest.get(),q.receipt()))throw ListingHrEffectMembership.conflict();
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),market.id(),m.getPrivate());
        };
        var domain=new ListingHrUnsignedSigning(jdbc,visibility,market,listing.id(),l.getPrivate(),clock);
        var s=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),101,123,124,"a".repeat(64));
        var t=new Target(s,882,1,"b".repeat(64));var origin=domain.origin(t,11,draft);
        assertNotNull(origin);assertNull(domain.origin(new Target(s,881,1,t.manifestDigest()),11,draft));
        r.bindHrUnsignedSigning(domain);v.bindHrUnsignedSigning(domain);trans.bindHrUnsignedSigning(domain);queue.bindHrUnsignedSigning(domain);history.bindHrUnsignedSigning(domain);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        var prepared=tx.execute(st->domain.persistVerified(t,origin,42,null,false));
        assertThrows(AuthzException.class,()->tx.execute(st->domain.persistVerified(t,origin,42,"c".repeat(64),true)));
        tx.executeWithoutResult(st->{
            var e=domain.persistVerified(t,origin,42,prepared,true);
            var member=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.UNSIGNED_SIGNING,11,draft,e);
            digest.set(new ListingHrEffectMembership(jdbc).record(t,"c".repeat(64),List.of(member)));
        });
        return effective;
    }
}
