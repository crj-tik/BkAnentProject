package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** 复用真实未签草稿域的原生交接效果、域成员聚合及签名中央回执。 */
public final class ListingCommissionRateHandoffFixture {
    public static AtomicBoolean attach(JdbcTemplate jdbc,ListingCommissionRateService rate,long listing,String id)throws Exception{
        var gen=KeyPairGenerator.getInstance("Ed25519");var m=gen.generateKeyPair();var l=gen.generateKeyPair();
        var clock=Clock.systemUTC();var market=new Pin("rate-hr-market",m.getPublic());var signer=new Pin("rate-hr-listing",l.getPublic());
        var effective=new AtomicBoolean();var digest=new AtomicReference<String>();
        HrHandoffEffectiveVisibilityRpc central=q->{
            q.verify(signer,clock.instant());
            if(!effective.get()||!Objects.equals(digest.get(),q.receipt()))throw ListingHrEffectMembership.conflict();
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),market.id(),m.getPrivate());
        };
        var domain=new ListingHrUnsignedSigning(jdbc,central,market,signer.id(),l.getPrivate(),clock);
        var target=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),101,123,124,"a".repeat(64)),88,1,"b".repeat(64));
        UUID draft=UUID.fromString(id);var origin=domain.origin(target,listing,draft);assertNotNull(origin);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        String prepared=tx.execute(s->domain.persistVerified(target,origin,42,null,false));
        tx.executeWithoutResult(s->{
            String effect=domain.persistVerified(target,origin,42,prepared,true);
            digest.set(new ListingHrEffectMembership(jdbc).record(target,"c".repeat(64),List.of(
                new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.UNSIGNED_SIGNING,listing,draft,effect))));
        });
        org.springframework.test.util.ReflectionTestUtils.setField(rate,"handoff",new ListingCommissionRateHandoff(jdbc,central,market,signer.id(),l.getPrivate(),clock));
        return effective;
    }
}
