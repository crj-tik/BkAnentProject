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

public final class ListingHrReturnedSigningFixture {
    public static AtomicBoolean attach(JdbcTemplate jdbc,ListingSigningRegistrationService registration,ListingSigningCurrentVersionService details,UUID signing) throws Exception {
        var gen=KeyPairGenerator.getInstance("Ed25519");var m=gen.generateKeyPair();var l=gen.generateKeyPair();
        var now=Clock.systemUTC();var market=new Pin("hr-market",m.getPublic());var lineage=new Pin("hr-listing",l.getPublic());
        var effective=new AtomicBoolean();var receipt=new AtomicReference<String>();
        HrHandoffEffectiveVisibilityRpc visibility=q->{
            q.verify(lineage,now.instant());
            if(!effective.get()||!Objects.equals(q.receipt(),receipt.get()))throw ListingHrEffectMembership.conflict();
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,now.instant(),market.id(),m.getPrivate());
        };
        var domain=new ListingHrReturnedSigning(jdbc,visibility,market,lineage.id(),l.getPrivate(),now);
        var s=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),101,123,124,"a".repeat(64));
        var t=new Target(s,882,1,"b".repeat(64)); var original=domain.origin(t,11,signing);
        assertNotNull(original,"从真实首提和独立退回取原件");
        assertNull(domain.origin(new Target(s,881,1,"b".repeat(64)),11,signing));
        registration.bindHrReturnedSigning(domain);details.bindHrReturnedSigning(domain);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        var prep=tx.execute(st->domain.persistVerified(t,original,42,null,false));
        assertThrows(AuthzException.class,()->tx.execute(st->domain.persistVerified(t,original,42,"a".repeat(64),true)));
        tx.executeWithoutResult(st->{
            var e=domain.persistVerified(t,original,42,prep,true);
            var member=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.RETURNED_SIGNING,11,signing,e);
            receipt.set(new ListingHrEffectMembership(jdbc).record(t,"c".repeat(64),List.of(member)));
        });
        // 本机独立夹具只提供总案开关；不作为四域完整、正式 Auth 或生产凭据。
        return effective;
    }
}
